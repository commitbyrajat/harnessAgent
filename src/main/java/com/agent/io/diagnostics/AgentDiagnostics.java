package com.agent.io.diagnostics;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.util.JsonUtils;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.server.ResponseStatusException;

/** Always-on descriptions and evidence; diagnostic output must never change agent behavior. */
public final class AgentDiagnostics {
  private static final Logger log = LoggerFactory.getLogger(AgentDiagnostics.class);

  private AgentDiagnostics() {}

  public record Finding(String stage, String code, String description, Map<String, ?> evidence) {}

  public static final class Turn {
    public final String id = UUID.randomUUID().toString();
    public final long started = System.nanoTime();
    public final Set<String> proposed = ConcurrentHashMap.newKeySet();
    public final Set<String> dispatchAttempts = ConcurrentHashMap.newKeySet();
    public final Map<String, String> results = new ConcurrentHashMap<>();
    public final AtomicInteger modelCalls = new AtomicInteger();
    public final AtomicInteger confirmationModelCalls = new AtomicInteger();
    public final AtomicInteger reviewModelCalls = new AtomicInteger();
    public final AtomicInteger responseFormattingModelCalls = new AtomicInteger();
    public final AtomicInteger advertisedTools = new AtomicInteger();
    public final AtomicReference<Finding> failure = new AtomicReference<>();
    public final AtomicReference<Finding> stopped = new AtomicReference<>();
    public volatile String stage = "agent";
    public volatile String generateReason = "UNKNOWN";
  }

  public static Turn turn(RuntimeContext context) {
    Turn turn = context.get(Turn.class);
    if (turn == null) {
      turn = new Turn();
      context.put(Turn.class, turn);
    }
    return turn;
  }

  public static void info(
      RuntimeContext context,
      String stage,
      String code,
      String description,
      Map<String, ?> evidence) {
    emit(context, "agent_diagnostic", new Finding(stage, code, description, evidence), false);
  }

  public static void warning(
      RuntimeContext context,
      String stage,
      String code,
      String description,
      Map<String, ?> evidence) {
    emit(context, "agent_diagnostic", new Finding(stage, code, description, evidence), true);
  }

  public static void blocked(
      RuntimeContext context,
      String stage,
      String code,
      String description,
      Map<String, ?> evidence) {
    var finding = new Finding(stage, code, description, evidence);
    turn(context).failure.compareAndSet(null, finding);
    emit(context, "agent_diagnostic", finding, true);
  }

  public static void stopped(
      RuntimeContext context,
      String stage,
      String code,
      String description,
      Map<String, ?> evidence) {
    var finding = new Finding(stage, code, description, evidence);
    turn(context).stopped.set(finding);
    emit(context, "agent_diagnostic", finding, false);
  }

  public static void failure(RuntimeContext context, String stage, Throwable error) {
    if (turn(context).failure.get() != null) {
      return;
    }
    if (error instanceof DiagnosticFailure failure) {
      blocked(context, stage, failure.code(), failure.description(), failure.evidence());
      return;
    }
    Throwable root = rootCause(error);
    String code = "STAGE_FAILED";
    String description =
        "The " + stage + " stage failed with " + root.getClass().getSimpleName() + ".";
    if (root instanceof HttpTimeoutException || root instanceof TimeoutException) {
      code = "STAGE_TIMEOUT";
      description = "The " + stage + " stage timed out before it completed.";
    } else if (root instanceof ConnectException) {
      code = "CONNECTION_FAILED";
      description = "The " + stage + " stage could not connect to its remote service.";
    } else if (error instanceof ResponseStatusException status) {
      description = status.getReason() == null ? description : status.getReason();
      code = "STAGE_HTTP_" + status.getStatusCode().value();
    }
    blocked(
        context,
        stage,
        code,
        description,
        Map.of(
            "errorType",
            error.getClass().getSimpleName(),
            "rootCauseType",
            root.getClass().getSimpleName()));
  }

  public static Throwable rootCause(Throwable error) {
    var visited =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
    while (error.getCause() != null && visited.add(error) && !visited.contains(error.getCause())) {
      error = error.getCause();
    }
    return error;
  }

  public static void summary(RuntimeContext context, boolean cancelled) {
    Turn turn = turn(context);
    Finding finding = turn.failure.get();
    boolean warning = finding != null;
    if (finding == null) {
      finding = turn.stopped.get();
    }
    if (finding == null && cancelled) {
      finding =
          new Finding(
              turn.stage,
              "TURN_CANCELLED",
              "The turn was cancelled before completion. The caller deadline or a client interruption may have caused cancellation; no cause was supplied.",
              Map.of());
    }
    if (finding == null
        && !Set.of("MODEL_STOP", "TOOL_CALLS", "TOOL_RETURN_DIRECT", "UNKNOWN", "STRUCTURED_OUTPUT")
            .contains(turn.generateReason)) {
      finding =
          new Finding(
              turn.stage,
              turn.generateReason,
              "The SDK stopped the turn with reason " + turn.generateReason + ".",
              Map.of());
    }
    if (finding == null && turn.proposed.isEmpty()) {
      finding =
          new Finding(
              "reasoning",
              turn.advertisedTools.get() == 0
                  ? "NO_TOOLS_ADVERTISED"
                  : "MODEL_RETURNED_NO_TOOL_CALLS",
              "The model returned without proposing a tool call; "
                  + turn.advertisedTools.get()
                  + " tool schemas were advertised. This is an observed outcome, not evidence of a policy conflict.",
              Map.of());
    }
    if (finding == null) {
      long errors =
          turn.results.values().stream().filter(state -> !state.equals("SUCCESS")).count();
      finding =
          new Finding(
              "execution",
              errors == 0 ? "TURN_COMPLETED" : "TURN_COMPLETED_WITH_TOOL_ERRORS",
              "The turn completed after "
                  + turn.dispatchAttempts.size()
                  + " tool dispatch attempts and "
                  + turn.results.size()
                  + " result events, including "
                  + errors
                  + " non-success results. Inspect per-call descriptions for reported failures. Dispatch attempts do not prove backend execution.",
              Map.of());
    }
    var evidence = new LinkedHashMap<String, Object>();
    evidence.putAll(finding.evidence());
    evidence.put("proposedCount", turn.proposed.size());
    evidence.put("dispatchAttemptCount", turn.dispatchAttempts.size());
    evidence.put("resultCount", turn.results.size());
    evidence.put("reasoningModelCalls", turn.modelCalls.get());
    evidence.put("confirmationModelCalls", turn.confirmationModelCalls.get());
    evidence.put("reviewModelCalls", turn.reviewModelCalls.get());
    evidence.put("responseFormattingModelCalls", turn.responseFormattingModelCalls.get());
    evidence.put(
        "modelCalls",
        turn.modelCalls.get()
            + turn.confirmationModelCalls.get()
            + turn.reviewModelCalls.get()
            + turn.responseFormattingModelCalls.get());
    evidence.put("generateReason", turn.generateReason);
    evidence.put("elapsedMs", (System.nanoTime() - turn.started) / 1_000_000);
    evidence.put(
        "outcome",
        warning
            ? "blocked_or_failed"
            : turn.stopped.get() != null ? "stopped" : cancelled ? "cancelled" : "completed");
    emit(
        context,
        "agent_turn_finished",
        new Finding(finding.stage(), finding.code(), finding.description(), evidence),
        warning);
  }

  private static void emit(RuntimeContext context, String event, Finding finding, boolean warning) {
    try {
      turn(context).stage = finding.stage();
      var entry = new LinkedHashMap<String, Object>();
      entry.put("event", event);
      entry.put("turnId", turn(context).id);
      entry.put("userId", context.getUserId());
      entry.put("sessionId", context.getSessionId());
      entry.put("stage", finding.stage());
      entry.put("code", finding.code());
      entry.put("description", text(finding.description()));
      entry.put("evidence", finding.evidence());
      String json = JsonUtils.getJsonCodec().toJson(entry);
      if (warning) {
        log.warn("Agent diagnostic: {}", json);
      } else {
        log.info("Agent diagnostic: {}", json);
      }
    } catch (RuntimeException ignored) {
      log.warn("Agent diagnostic unavailable: stage={} code={}", finding.stage(), finding.code());
    }
  }

  /** Bound model/transport text and escape it through JSON; do not log arbitrary raw responses. */
  public static String text(String value) {
    if (value == null) {
      return "";
    }
    String sanitized =
        value.replaceAll(
            "(?i)((?:[\"']?)(?:api[_-]?key|password|access[_-]?token|authorization)(?:[\"']?)\\s*[:=]\\s*)(?:\"[^\"]*\"|'[^']*'|(?:Bearer\\s+)?[^\\s,;}]+)",
            "$1[REDACTED]");
    return sanitized.length() <= 2000 ? sanitized : sanitized.substring(0, 2000) + " [truncated]";
  }
}
