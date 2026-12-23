package com.agent.io.middleware;

import com.agent.io.diagnostics.AgentDiagnostics;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.HarnessAgent;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.apache.commons.lang3.ObjectUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/**
 * Observes discovered capabilities and allowed tool execution. Full argument/result values are
 * available only through the opt-in payload logger.
 */
public final class ToolLoggingMiddleware implements MiddlewareBase {
  private static final Logger log = LoggerFactory.getLogger(ToolLoggingMiddleware.class);
  private final MiddlewarePayloadLogger payloads;

  /** Shares the same payload toggle as instruction middleware and the acting reviewer. */
  public ToolLoggingMiddleware(MiddlewarePayloadLogger payloads) {
    this.payloads = payloads;
  }

  /** Places dispatch logging after instruction collection and the tool-free batch review. */
  @Override
  public int order() {
    // Log dispatch only after instruction reviews allow the batch.
    return -1000;
  }

  /**
   * Logs startup discovery metadata for every registered tool, including its description and input
   * schema. Keep this dynamic: MCP prefixes, operations, and domains are deployment configuration.
   */
  public void logTools(HarnessAgent agent) {
    var toolkit = agent.getToolkit();
    toolkit.getToolNames().stream()
        .sorted()
        .forEach(name -> {
          var tool = toolkit.getTool(name);
          log.info(
              "Tool available: name={}, description={}, parameters={}",
              name,
              tool.getDescription().replaceAll("\\s+", " "),
              JsonUtils.getJsonCodec().toJson(tool.getParameters()));
        });
  }

  /**
   * Wraps an allowed batch with invocation, result-state, completion, failure, and cancellation
   * logs. Request counters/timers are created on subscription so concurrent sessions do not share
   * them.
   */
  @Override
  public Flux<AgentEvent> onActing(
      Agent agent,
      RuntimeContext context,
      ActingInput input,
      Function<ActingInput, Flux<AgentEvent>> next) {
    return Flux.defer(
            () -> {
              payloads.write(
                  "ToolLoggingMiddleware", "tools", "onActing", "input", context, () -> input);
              long started = System.nanoTime();
              var results = new AtomicInteger();
              var resultText = new ConcurrentHashMap<String, StringBuilder>();
              log.info(
                  "Middleware invoked: middleware=ToolLoggingMiddleware hook=onActing sessionId={} "
                      + "inputDescription=dispatching {} tool calls",
                  context.getSessionId(),
                  input.toolCalls().size());
              // Log field names only: argument values can contain personal data or credentials.
              input
                  .toolCalls()
                  .forEach(tool -> {
                    AgentDiagnostics.turn(context).dispatchAttempts.add(tool.getId());
                    log.info(
                        "Tool invocation: phase=dispatch_attempt name={}, callId={}, sessionId={}, inputDescription=arguments with fields {}; execution is being delegated, not yet confirmed",
                        tool.getName(),
                        tool.getId(),
                        context.getSessionId(),
                        ObjectUtils.getIfNull(tool.getInput(), Map::of).keySet());
                  });
              return next.apply(input)
                  .doOnNext(event -> {
                    if (event instanceof ToolResultTextDeltaEvent delta
                        && delta.getDelta() != null) {
                      resultText.compute(
                          delta.getToolCallId(),
                          (id, existing) -> {
                            var buffer = existing == null ? new StringBuilder() : existing;
                            int remaining = 2000 - buffer.length();
                            if (remaining > 0) {
                              buffer.append(
                                  delta.getDelta(),
                                  0,
                                  Math.min(remaining, delta.getDelta().length()));
                            }
                            return buffer;
                          });
                    }
                    if (event instanceof ToolResultEndEvent result) {
                      var text = resultText.remove(result.getToolCallId());
                      if (result.getState() != ToolResultState.SUCCESS) {
                        String report =
                            text == null || text.isEmpty()
                                ? "The tool supplied no textual failure description."
                                : AgentDiagnostics.text(text.toString())
                                    + (text.length() == 2000
                                        ? " [result text limited to 2000 characters]"
                                        : "");
                        AgentDiagnostics.warning(
                            context,
                            "execution",
                            "TOOL_RESULT_" + result.getState().name(),
                            "Tool "
                                + result.getToolCallName()
                                + " returned "
                                + result.getState()
                                + ": "
                                + report,
                            Map.of(
                                "callId",
                                result.getToolCallId(),
                                "toolName",
                                result.getToolCallName(),
                                "state",
                                result.getState().name(),
                                "reasonSource",
                                "tool_result"));
                      }
                      results.incrementAndGet();
                      log.info(
                          "Tool result: middleware=ToolLoggingMiddleware name={} callId={} sessionId={} "
                              + "outputDescription=tool execution ended with state {}",
                          result.getToolCallName(),
                          result.getToolCallId(),
                          context.getSessionId(),
                          result.getState());
                    }
                  })
                  .doOnComplete(() ->
                      log.info(
                          "Middleware completed: middleware=ToolLoggingMiddleware hook=onActing "
                              + "sessionId={} elapsedMs={} outputDescription=tool batch completed; {} results emitted",
                          context.getSessionId(),
                          (System.nanoTime() - started) / 1_000_000,
                          results.get()))
                  .doOnError(error -> {
                    AgentDiagnostics.failure(context, "tool_execution", error);
                    log.warn(
                        "Middleware failed: middleware=ToolLoggingMiddleware hook=onActing "
                            + "sessionId={} elapsedMs={} outputDescription=tool batch failed; errorType={}",
                        context.getSessionId(),
                        (System.nanoTime() - started) / 1_000_000,
                        error.getClass().getSimpleName());
                  })
                  .doOnCancel(() ->
                      log.info(
                          "Middleware cancelled: middleware=ToolLoggingMiddleware hook=onActing "
                              + "sessionId={} elapsedMs={} outputDescription=tool batch cancelled",
                          context.getSessionId(),
                          (System.nanoTime() - started) / 1_000_000));
            })
        .transform(events ->
            payloads.observe("ToolLoggingMiddleware", "tools", "onActing", context, events));
  }
}
