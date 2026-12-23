package com.agent.io.middleware;

import com.agent.io.diagnostics.AgentDiagnostics;
import com.agent.io.instructions.GraphRagInstructionClient.Instructions;
import com.agent.io.instructions.InstructionCategory;
import com.agent.io.instructions.InstructionRequest;
import com.agent.io.instructions.InstructionReviewException;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.util.JsonUtils;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Applies the guidance collected by acting hooks in one tool-free model call per batch. */
public final class ToolInstructionReviewer implements MiddlewareBase {
  private static final Logger log = LoggerFactory.getLogger(ToolInstructionReviewer.class);
  private static final String INSTRUCTIONS_KEY =
      ToolInstructionReviewer.class.getName() + ".instructions";
  private static final Set<InstructionCategory> ACTING_CATEGORIES =
      Set.of(
          InstructionCategory.TOOL_INSTRUCTIONS,
          InstructionCategory.BUSINESS_RULES,
          InstructionCategory.SECURITY_POLICIES);
  private final Model model;
  private final String prompt;
  private final MiddlewarePayloadLogger payloads;

  /**
   * Shares the configured model and review protocol; request-specific state stays in
   * RuntimeContext.
   */
  public ToolInstructionReviewer(Model model, String prompt, MiddlewarePayloadLogger payloads) {
    this.model = model;
    this.prompt = prompt;
    this.payloads = payloads;
  }

  /** Runs after instruction collection (-600 range) and before dispatch logging (-1000). */
  @Override
  public int order() {
    // Collect all category guidance first; validate before tool dispatch logging.
    return -900;
  }

  /**
   * Adds a category snapshot to this turn's pending batch; EnumMap keeps prompt ordering stable.
   * Acting hooks collect sequentially, and the reviewer consumes the map before starting its model
   * call.
   */
  void addInstructions(
      RuntimeContext context, InstructionCategory category, Instructions instructions) {
    Map<InstructionCategory, Instructions> pending =
        ObjectUtils.getIfNull(
            context.get(INSTRUCTIONS_KEY), () -> new EnumMap<>(InstructionCategory.class));
    context.put(INSTRUCTIONS_KEY, pending);
    pending.put(category, instructions);
  }

  /**
   * Reviews a nonempty batch once; next is invoked only after an explicit allow decision. This
   * model-based check applies indexed prose and does not authenticate callers or replace backend
   * authorization.
   */
  @Override
  public Flux<AgentEvent> onActing(
      Agent agent,
      RuntimeContext context,
      ActingInput input,
      Function<ActingInput, Flux<AgentEvent>> next) {
    if (input.toolCalls().isEmpty()) {
      return next.apply(input);
    }
    return Flux.defer(
            () -> {
              Map<InstructionCategory, Instructions> pending = context.get(INSTRUCTIONS_KEY);
              // Consume, rather than retain, the batch so the next tool round must collect all
              // three roles
              // again.
              context.put(INSTRUCTIONS_KEY, null);
              payloads.write(
                  "ToolInstructionReviewer",
                  "tool-business-security",
                  "onActing",
                  "input",
                  context,
                  () ->
                      Map.of(
                          "toolCalls",
                          input.toolCalls(),
                          "instructions",
                          ObjectUtils.getIfNull(pending, Map::of)));
              long started = System.nanoTime();
              log.info(
                  "Middleware invoked: middleware=ToolInstructionReviewer hook=onActing sessionId={} inputDescription={} proposed calls; tool, business, and security guidance",
                  context.getSessionId(),
                  input.toolCalls().size());
              return review(pending, context, input)
                  // Resolve the whole blocked batch before the SDK persists this failed turn.
                  // Keep this before thenMany: errors from actual execution are not pre-dispatch
                  // failures.
                  .doOnError(error -> {
                    AgentDiagnostics.failure(context, "acting_review", error);
                    boolean rejected =
                        error instanceof InstructionReviewException review && review.rejected();
                    BlockedToolResults.record(
                        agent,
                        context,
                        input,
                        rejected ? ToolResultState.DENIED : ToolResultState.ERROR,
                        rejected
                            ? "Tool execution was denied by instruction review; no tool was dispatched."
                            : "Tool execution was blocked because instruction review failed; no tool was dispatched.");
                  })
                  .doOnSuccess(ignored ->
                      log.info(
                          "Middleware decision: middleware=ToolInstructionReviewer hook=onActing sessionId={} elapsedMs={} outputDescription=tool batch allowed",
                          context.getSessionId(),
                          (System.nanoTime() - started) / 1_000_000))
                  .doOnError(error ->
                      log.warn(
                          "Middleware decision: middleware=ToolInstructionReviewer hook=onActing sessionId={} elapsedMs={} outputDescription=tool batch {} errorType={}",
                          context.getSessionId(),
                          (System.nanoTime() - started) / 1_000_000,
                          error instanceof InstructionReviewException review && review.rejected()
                              ? "rejected"
                              : "review failed",
                          error.getClass().getSimpleName()))
                  .thenMany(Flux.defer(() -> next.apply(input)));
            })
        .transform(events ->
            payloads.observe(
                "ToolInstructionReviewer", "tool-business-security", "onActing", context, events));
  }

  /**
   * Sends all acting guidance plus conversation/call/schema context to a tool-free model request.
   * Missing context, malformed output, and model failures all stop dispatch; only boolean true
   * allows it.
   */
  private Mono<Void> review(
      Map<InstructionCategory, Instructions> instructions,
      RuntimeContext context,
      ActingInput input) {
    return Mono.defer(
            () -> {
              ReasoningInput reasoning = context.get(ReasoningInput.class);
              if (reasoning == null) {
                return Mono.<Void>error(
                    new InstructionReviewException(
                        false,
                        null,
                        "REVIEW_CONTEXT_MISSING",
                        "The acting review cannot run because no reasoning conversation or tool schemas were saved for this turn.",
                        Map.of()));
              }
              if (instructions == null || !instructions.keySet().equals(ACTING_CATEGORIES)) {
                var received =
                    instructions == null ? Set.<InstructionCategory>of() : instructions.keySet();
                var missing =
                    ACTING_CATEGORIES.stream()
                        .filter(category -> !received.contains(category))
                        .map(InstructionCategory::key)
                        .sorted()
                        .toList();
                return Mono.<Void>error(
                    new InstructionReviewException(
                        false,
                        null,
                        "ACTING_INSTRUCTIONS_MISSING",
                        "The acting review is missing required instruction categories: "
                            + missing
                            + ".",
                        Map.of(
                            "missingCategories",
                            missing,
                            "receivedCategories",
                            received.stream().map(InstructionCategory::key).sorted().toList())));
              }
              String guidance =
                  instructions.entrySet().stream()
                      .map(entry ->
                          "\n\n## "
                              + entry.getKey().title()
                              + "\nCategory: "
                              + entry.getKey().key()
                              + "\nSource: "
                              + entry.getValue().source()
                              + "\n"
                              + entry.getValue().content())
                      .collect(Collectors.joining());
              var names = input.toolCalls().stream().map(tool -> tool.getName()).toList();
              var advertised =
                  reasoning.tools().stream()
                      .map(tool -> tool.getName())
                      .collect(Collectors.toSet());
              var missingSchemas =
                  names.stream().filter(name -> !advertised.contains(name)).distinct().toList();
              if (!missingSchemas.isEmpty()) {
                AgentDiagnostics.info(
                    context,
                    "acting_review",
                    "PROPOSED_TOOL_NOT_ADVERTISED",
                    "Proposed tool names have no matching schema in this reasoning turn: "
                        + missingSchemas
                        + ".",
                    Map.of("unmatchedTools", missingSchemas, "advertisedTools", advertised));
              }
              InstructionRequest task = context.get(InstructionRequest.class);
              // Only schemas for proposed names are included; this selects review context, not an
              // allowlist.
              String payload =
                  JsonUtils.getJsonCodec()
                      .toJson(
                          Map.of(
                              "userId", StringUtils.defaultString(context.getUserId()),
                              "sessionId", StringUtils.defaultString(context.getSessionId()),
                              "taskContext", task == null ? "" : task.message(),
                              "conversation", reasoning.messages(),
                              "proposedToolCalls", input.toolCalls(),
                              "toolSchemas",
                                  reasoning.tools().stream()
                                      .filter(tool -> names.contains(tool.getName()))
                                      .toList()));
              var messages =
                  List.of(
                      Msg.builder().role(MsgRole.SYSTEM).textContent(prompt + guidance).build(),
                      Msg.builder().role(MsgRole.USER).textContent(payload).build());
              payloads.write(
                  "ToolInstructionReviewer",
                  "tool-business-security",
                  "onActing",
                  "reviewRequest",
                  context,
                  () ->
                      Map.of(
                          "messages",
                          messages,
                          "tools",
                          List.of(),
                          "stream",
                          false,
                          "responseFormat",
                          "json_object"));
              // Calling Model directly avoids recursively entering the agent and exposes no
              // executable tools.
              AgentDiagnostics.turn(context).reviewModelCalls.incrementAndGet();
              return model.stream(
                      messages,
                      List.of(),
                      GenerateOptions.builder().stream(false)
                          .responseFormat(ResponseFormat.jsonObject())
                          .build())
                  .doOnNext(response ->
                      payloads.write(
                          "ToolInstructionReviewer",
                          "tool-business-security",
                          "onActing",
                          "reviewResponse",
                          context,
                          () -> response))
                  .flatMapIterable(response -> response.getContent())
                  .ofType(TextBlock.class)
                  .map(TextBlock::getText)
                  .collectList()
                  .map(parts -> String.join("", parts))
                  .doOnNext(text ->
                      payloads.write(
                          "ToolInstructionReviewer",
                          "tool-business-security",
                          "onActing",
                          "rawReviewOutput",
                          context,
                          () -> text))
                  .map(text -> {
                    JsonNode parsed;
                    try {
                      parsed = JsonUtils.getJsonCodec().fromJson(text, JsonNode.class);
                    } catch (RuntimeException error) {
                      throw new InstructionReviewException(
                          false,
                          error,
                          "REVIEW_INVALID_JSON",
                          text.isBlank()
                              ? "The review model returned no JSON decision."
                              : "The review model returned text that could not be parsed as JSON; no tool was dispatched.",
                          Map.of("responseCharacters", text.length()));
                    }
                    if (parsed == null || !parsed.isObject()) {
                      throw new InstructionReviewException(
                          false,
                          null,
                          "REVIEW_INVALID_DECISION",
                          "The review model returned "
                              + (parsed == null ? "NULL" : parsed.getNodeType())
                              + " instead of a JSON object containing boolean allowed.",
                          Map.of("expected", "OBJECT"));
                    }
                    return parsed;
                  })
                  .doOnNext(decision ->
                      payloads.write(
                          "ToolInstructionReviewer",
                          "tool-business-security",
                          "onActing",
                          "decision",
                          context,
                          () -> decision))
                  .doOnNext(decision -> {
                    if (decision.path("allowed").isBoolean()
                        && !decision.path("allowed").asBoolean()) {
                      payloads.write(
                          "ToolInstructionReviewer",
                          "tool-business-security",
                          "onActing",
                          "rejectionReason",
                          context,
                          () ->
                              Map.of(
                                  "reason",
                                  decision
                                      .path("reason")
                                      .asText("No reason supplied by the review model."),
                                  "proposedTools",
                                  names));
                    }
                  })
                  .flatMap(decision -> {
                    // Do not coerce strings such as "true" into authorization to execute a batch.
                    if (!decision.path("allowed").isBoolean()) {
                      return Mono.<Void>error(
                          new InstructionReviewException(
                              false,
                              null,
                              "REVIEW_INVALID_DECISION",
                              "The review response must contain a JSON boolean named allowed; observed "
                                  + decision.path("allowed").getNodeType()
                                  + ".",
                              Map.of(
                                  "expected",
                                  "BOOLEAN",
                                  "observed",
                                  decision.path("allowed").getNodeType().name())));
                    }
                    return decision.path("allowed").asBoolean()
                        ? Mono.<Void>empty()
                        : Mono.<Void>error(
                            ReviewDiagnostics.rejected(decision, instructions, input));
                  });
            })
        .onErrorMap(error ->
            error instanceof InstructionReviewException
                ? error
                : new InstructionReviewException(
                    false,
                    error,
                    "REVIEW_MODEL_FAILED",
                    "The acting-review request failed before a valid allow/deny decision was obtained ("
                        + AgentDiagnostics.rootCause(error).getClass().getSimpleName()
                        + ").",
                    Map.of(
                        "rootCauseType",
                        AgentDiagnostics.rootCause(error).getClass().getSimpleName())));
  }
}
