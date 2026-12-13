package com.agent.io.middleware;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.util.JsonUtils;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/** Shares one opt-in logging policy across middleware without retaining request payloads. */
public final class MiddlewarePayloadLogger {
  private static final Logger log = LoggerFactory.getLogger(MiddlewarePayloadLogger.class);
  private final MiddlewareLoggingProperties properties;

  /**
   * Receives Spring-bound startup settings; no payload serialization occurs while the flag is off.
   */
  public MiddlewarePayloadLogger(MiddlewareLoggingProperties properties) {
    this.properties = properties;
  }

  /**
   * Logs an untruncated payload as JSON, preserving full text with JSON escaping. Suppliers avoid
   * building payload snapshots while disabled. Diagnostic failures never interrupt the agent, and
   * model/configuration beans are not passed to this logger.
   */
  public void write(
      String middleware,
      String category,
      String hook,
      String direction,
      RuntimeContext context,
      Supplier<?> payload) {
    if (!properties.logPayloads() || !log.isInfoEnabled()) {
      return;
    }
    try {
      log.info(
          "Middleware payload: middleware={} category={} hook={} direction={} sessionId={} payload={}",
          middleware,
          category,
          hook,
          direction,
          context.getSessionId(),
          JsonUtils.getJsonCodec().toJson(payload.get()));
    } catch (RuntimeException error) {
      log.warn(
          "Middleware payload unavailable: middleware={} category={} hook={} direction={} sessionId={} errorType={}",
          middleware,
          category,
          hook,
          direction,
          context.getSessionId(),
          error.getClass().getSimpleName());
    }
  }

  /**
   * Observes exact downstream events, including streamed tool data/text and model text, without
   * buffering, subscribing separately, or altering results. Completion and errors cover empty
   * streams.
   */
  public Flux<AgentEvent> observe(
      String middleware,
      String category,
      String hook,
      RuntimeContext context,
      Flux<AgentEvent> events) {
    if (!properties.logPayloads()) {
      return events;
    }
    return events
        .doOnNext(event -> write(middleware, category, hook, "output", context, () -> event))
        .doOnComplete(() ->
            write(
                middleware,
                category,
                hook,
                "complete",
                context,
                () -> Map.of("status", "completed")))
        .doOnError(error -> error(middleware, category, hook, context, error));
  }

  /** Emits failure details under the same flag without changing the original exception. */
  public void error(
      String middleware, String category, String hook, RuntimeContext context, Throwable error) {
    write(
        middleware,
        category,
        hook,
        "error",
        context,
        () ->
            Map.of(
                "type", error.getClass().getName(), "message", String.valueOf(error.getMessage())));
  }
}
