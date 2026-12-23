package com.agent.io.middleware;

import com.agent.io.diagnostics.AgentDiagnostics;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import java.util.Map;
import java.util.function.Function;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

/** Observes every terminal path, including confirmation exits before instruction retrieval. */
public final class AgentDiagnosticsMiddleware implements MiddlewareBase {
  @Override
  public int order() {
    return -500;
  }

  @Override
  public Flux<AgentEvent> onAgent(
      Agent agent,
      RuntimeContext context,
      AgentInput input,
      Function<AgentInput, Flux<AgentEvent>> next) {
    return Flux.defer(() -> {
      context.put(AgentDiagnostics.Turn.class, new AgentDiagnostics.Turn());
      var turn = AgentDiagnostics.turn(context);
      return Flux.defer(() -> next.apply(input))
          .doOnNext(event -> {
            if (event instanceof ToolCallEndEvent call) {
              turn.proposed.add(call.getToolCallId());
            }
            if (event instanceof ToolResultEndEvent result) {
              turn.results.put(result.getToolCallId(), result.getState().name());
            }
            if (event instanceof AgentResultEvent result
                && result.getResult().getGenerateReason() != null) {
              turn.generateReason = result.getResult().getGenerateReason().name();
            }
          })
          .doOnError(error -> AgentDiagnostics.failure(context, turn.stage, error))
          .doFinally(signal -> AgentDiagnostics.summary(context, signal == SignalType.CANCEL));
    });
  }

  @Override
  public Flux<AgentEvent> onModelCall(
      Agent agent,
      RuntimeContext context,
      ModelCallInput input,
      Function<ModelCallInput, Flux<AgentEvent>> next) {
    return Flux.defer(() -> {
      var turn = AgentDiagnostics.turn(context);
      turn.modelCalls.incrementAndGet();
      turn.advertisedTools.set(input.tools().size());
      AgentDiagnostics.info(
          context,
          "reasoning",
          "MODEL_REQUEST",
          "Sending a reasoning request with " + input.tools().size() + " advertised tool schemas.",
          Map.of(
              "model",
              input.model().getModelName(),
              "advertisedTools",
              input.tools().stream().map(tool -> tool.getName()).toList()));
      return next.apply(input)
          .doOnError(error -> AgentDiagnostics.failure(context, "reasoning", error));
    });
  }

  @Override
  public Flux<AgentEvent> onActing(
      Agent agent,
      RuntimeContext context,
      ActingInput input,
      Function<ActingInput, Flux<AgentEvent>> next) {
    input.toolCalls().forEach(call -> AgentDiagnostics.turn(context).proposed.add(call.getId()));
    return next.apply(input);
  }
}
