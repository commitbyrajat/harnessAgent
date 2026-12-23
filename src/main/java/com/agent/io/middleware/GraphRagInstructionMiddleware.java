package com.agent.io.middleware;

import com.agent.io.diagnostics.AgentDiagnostics;
import com.agent.io.diagnostics.DiagnosticFailure;
import com.agent.io.instructions.GraphRagInstructionClient;
import com.agent.io.instructions.GraphRagInstructionClient.Instructions;
import com.agent.io.instructions.InstructionCategory;
import com.agent.io.instructions.InstructionRequest;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import java.util.ArrayList;
import java.util.Map;
import java.util.function.Function;
import org.apache.commons.lang3.ObjectUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Applies one indexed instruction role at its intended lifecycle stages: system at prompt
 * construction; domain/tool/business/skills at reasoning; tool/business/security at acting. The
 * shared instance is stateless across users: snapshots and review inputs live in RuntimeContext.
 */
public final class GraphRagInstructionMiddleware implements MiddlewareBase {
  private static final Logger log = LoggerFactory.getLogger(GraphRagInstructionMiddleware.class);
  private static final String CACHE_PREFIX = GraphRagInstructionMiddleware.class.getName() + ".";
  private final InstructionCategory category;
  private final GraphRagInstructionClient client;
  private final ToolInstructionReviewer reviewer;
  private final MiddlewarePayloadLogger payloads;

  /**
   * Binds one role to shared retrieval/review services without loading any instructions at startup.
   */
  public GraphRagInstructionMiddleware(
      InstructionCategory category,
      GraphRagInstructionClient client,
      ToolInstructionReviewer reviewer,
      MiddlewarePayloadLogger payloads) {
    this.category = category;
    this.client = client;
    this.reviewer = reviewer;
    this.payloads = payloads;
  }

  /**
   * Orders roles by declaration order, before the reviewer (-900) and dispatch logger (-1000).
   * AgentScope runs larger priorities first; do not invert these values when adding a hook.
   */
  @Override
  public int order() {
    return -600 - category.ordinal();
  }

  /** Appends only the system-prompt document; every other role leaves this hook unchanged. */
  @Override
  public Mono<String> onSystemPrompt(Agent agent, RuntimeContext context, String prompt) {
    if (category != InstructionCategory.SYSTEM_PROMPT) {
      return Mono.just(prompt);
    }
    return Mono.defer(() -> {
      payloads.write(
          "GraphRagInstructionMiddleware",
          category.key(),
          "onSystemPrompt",
          "input",
          context,
          () -> prompt);
      // load reads ChatRequest.message from context for the system-prompt LightRAG query.
      return load(context, "onSystemPrompt", "system prompt (" + prompt.length() + " chars)")
          .map(instructions -> prompt + section(instructions))
          .doOnNext(output ->
              payloads.write(
                  "GraphRagInstructionMiddleware",
                  category.key(),
                  "onSystemPrompt",
                  "output",
                  context,
                  () -> output))
          .doOnError(error ->
              payloads.error(
                  "GraphRagInstructionMiddleware",
                  category.key(),
                  "onSystemPrompt",
                  context,
                  error));
    });
  }

  /**
   * Adds domain, tool, business, or skills guidance to each reasoning input without modifying
   * history. Also captures the latest enriched reasoning context for the subsequent tool-batch
   * review.
   */
  @Override
  public Flux<AgentEvent> onReasoning(
      Agent agent,
      RuntimeContext context,
      ReasoningInput input,
      Function<ReasoningInput, Flux<AgentEvent>> next) {
    if (category != InstructionCategory.DOMAIN_INSTRUCTIONS
        && category != InstructionCategory.TOOL_INSTRUCTIONS
        && category != InstructionCategory.BUSINESS_RULES
        && category != InstructionCategory.SKILLS) {
      return next.apply(input);
    }
    return Flux.defer(
            () -> {
              payloads.write(
                  "GraphRagInstructionMiddleware",
                  category.key(),
                  "onReasoning",
                  "input",
                  context,
                  // Schemas are already discovered by the SDK; do not dump the registry each hook.
                  () -> Map.of("messages", input.messages(), "toolCount", input.tools().size()));
              // Domain/tool/business/skills queries each receive the same current
              // ChatRequest.message.
              return load(
                      context,
                      "onReasoning",
                      input.messages().size() + " messages; " + input.tools().size() + " tools")
                  .flatMapMany(instructions -> {
                    // Copy the input: guidance must not accumulate in persistent conversation
                    // history.
                    var messages = new ArrayList<>(input.messages());
                    // Keep guidance with leading system messages, ahead of the user/tool
                    // conversation.
                    int index = 0;
                    while (index < messages.size()
                        && messages.get(index).getRole() == MsgRole.SYSTEM) {
                      index++;
                    }
                    messages.add(
                        index,
                        Msg.builder()
                            .role(MsgRole.SYSTEM)
                            .textContent(section(instructions))
                            .build());
                    var enriched = new ReasoningInput(messages, input.tools(), input.options());
                    // Later category hooks replace this snapshot, so the reviewer sees all
                    // reasoning
                    // guidance.
                    context.put(ReasoningInput.class, enriched);
                    payloads.write(
                        "GraphRagInstructionMiddleware",
                        category.key(),
                        "onReasoning",
                        "forwardedInput",
                        context,
                        () ->
                            Map.of(
                                "messages",
                                enriched.messages(),
                                "toolCount",
                                enriched.tools().size()));
                    return Flux.defer(() -> next.apply(enriched));
                  });
            })
        .transform(events ->
            payloads.observe(
                "GraphRagInstructionMiddleware", category.key(), "onReasoning", context, events));
  }

  /**
   * Collects tool, business, or security guidance for the proposed batch, then delegates. The
   * lower-priority reviewer checks all three documents together before any tool is dispatched.
   */
  @Override
  public Flux<AgentEvent> onActing(
      Agent agent,
      RuntimeContext context,
      ActingInput input,
      Function<ActingInput, Flux<AgentEvent>> next) {
    if (input.toolCalls().isEmpty()
        || (category != InstructionCategory.TOOL_INSTRUCTIONS
            && category != InstructionCategory.BUSINESS_RULES
            && category != InstructionCategory.SECURITY_POLICIES)) {
      return next.apply(input);
    }
    return Flux.defer(
            () -> {
              payloads.write(
                  "GraphRagInstructionMiddleware",
                  category.key(),
                  "onActing",
                  "input",
                  context,
                  () -> input);
              // Security queries include ChatRequest.message here; tool/business normally reuse
              // chunks retrieved with that message during reasoning in this same turn.
              return load(context, "onActing", input.toolCalls().size() + " proposed tool calls")
                  // Only retrieval errors reach this handler; downstream tools have not run yet.
                  .doOnError(error ->
                      BlockedToolResults.record(
                          agent,
                          context,
                          input,
                          ToolResultState.ERROR,
                          "Tool execution was blocked because required instructions could not be retrieved; no tool was dispatched."))
                  .flatMapMany(instructions -> {
                    reviewer.addInstructions(context, category, instructions);
                    payloads.write(
                        "GraphRagInstructionMiddleware",
                        category.key(),
                        "onActing",
                        "forwardedInput",
                        context,
                        () -> Map.of("toolCalls", input.toolCalls(), "instructions", instructions));
                    return Flux.defer(() -> next.apply(input));
                  });
            })
        .transform(events ->
            payloads.observe(
                "GraphRagInstructionMiddleware", category.key(), "onActing", context, events));
  }

  /**
   * Retrieves a role at its first relevant hook and reuses its validated snapshot within this turn.
   * The controller creates a fresh RuntimeContext next turn, so indexed changes can then take
   * effect. Brief logs contain descriptions and sizes; full source text is emitted only through the
   * opt-in payload logger.
   */
  private Mono<Instructions> load(RuntimeContext context, String hook, String inputDescription) {
    return Mono.defer(() -> {
      long started = System.nanoTime();
      Instructions cached = context.get(CACHE_PREFIX + category.key());
      log.info(
          "Middleware invoked: middleware=GraphRagInstructionMiddleware category={} hook={} sessionId={} inputDescription={} cached={}",
          category.key(),
          hook,
          context.getSessionId(),
          inputDescription,
          ObjectUtils.allNotNull(cached));
      // Outer agent middleware resolves replies against conversation memory before these hooks run.
      InstructionRequest request = context.get(InstructionRequest.class);
      return (ObjectUtils.anyNull(cached)
              // The client appends this message to the category query before sending it to
              // LightRAG.
              ? client.retrieve(
                  category,
                  ObjectUtils.anyNull(request) ? null : request.message(),
                  (direction, body) ->
                      payloads.write(
                          "GraphRagInstructionMiddleware",
                          category.key(),
                          hook,
                          direction,
                          context,
                          body))
              // This snapshot already came from a query containing this turn's ChatRequest.message.
              : Mono.just(cached))
          .doOnNext(instructions -> {
            context.put(CACHE_PREFIX + category.key(), instructions);
            payloads.write(
                "GraphRagInstructionMiddleware",
                category.key(),
                hook,
                "instructions",
                context,
                () -> instructions);
            log.info(
                "Middleware instructions ready: category={} hook={} sessionId={} elapsedMs={} outputDescription={} chunks from {} ({} chars)",
                category.key(),
                hook,
                context.getSessionId(),
                (System.nanoTime() - started) / 1_000_000,
                instructions.chunks(),
                instructions.source(),
                instructions.content().length());
          })
          .doOnError(error -> {
            if (error instanceof DiagnosticFailure failure) {
              var evidence = new java.util.LinkedHashMap<String, Object>();
              evidence.putAll(failure.evidence());
              evidence.put("category", category.key());
              AgentDiagnostics.blocked(
                  context,
                  "instruction_retrieval",
                  failure.code(),
                  failure.description(),
                  evidence);
            } else {
              AgentDiagnostics.failure(context, "instruction_retrieval", error);
            }
            log.warn(
                "Middleware failed: category={} hook={} sessionId={} errorType={}",
                category.key(),
                hook,
                context.getSessionId(),
                error.getClass().getSimpleName());
          });
    });
  }

  /** Formats trusted indexed text with its role and source label for model context. */
  private String section(Instructions instructions) {
    return "\n\n## Retrieved "
        + category.title()
        + "\nSource: "
        + instructions.source()
        + "\n\n"
        + instructions.content();
  }
}
