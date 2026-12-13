package com.agent.io.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/** Verifies full-payload diagnostics remain opt-in and cannot alter the observed stream. */
class MiddlewarePayloadLoggerTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final RuntimeContext context = RuntimeContext.builder().sessionId("payload-test").build();
  private final Logger logger = (Logger) LoggerFactory.getLogger(MiddlewarePayloadLogger.class);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

  /** Captures only this diagnostic logger, leaving the application's normal summary logs alone. */
  @BeforeEach
  void captureLogs() {
    logs.start();
    logger.addAppender(logs);
  }

  /** Releases the appender even when an assertion fails, preventing cross-test log retention. */
  @AfterEach
  void stopCapture() {
    logger.detachAppender(logs);
    logs.stop();
  }

  /** Disabled mode performs no payload construction and returns the original event publisher. */
  @Test
  void disabledLoggingDoesNotEvaluatePayloadsOrAddObservers() {
    var payloads = new MiddlewarePayloadLogger(new MiddlewareLoggingProperties(false));
    var evaluated = new AtomicBoolean();
    payloads.write(
        "Example",
        "tools",
        "onActing",
        "input",
        context,
        () -> {
          evaluated.set(true);
          throw new IllegalStateException("Payload must not be built");
        });
    Flux<AgentEvent> events =
        Flux.just(new ToolResultTextDeltaEvent("agent", "call", "tool", "private result"));
    assertSame(events, payloads.observe("Example", "tools", "onActing", context, events));
    events.blockLast();
    payloads.error(
        "Example", "tools", "onActing", context, new IllegalStateException("private error"));
    assertFalse(evaluated.get());
    assertTrue(logs.list.isEmpty());
  }

  /**
   * JSON escaping round-trips multiline/quoted instructions and complete streamed result content.
   */
  @Test
  void enabledLoggingPreservesExactPayloadsAndResultEvents() throws Exception {
    var payloads = new MiddlewarePayloadLogger(new MiddlewareLoggingProperties(true));
    String instructions = "Exact instructions\nwith a \"quoted\" value and unicode: नमस्ते";
    payloads.write(
        "Example",
        "skills",
        "onReasoning",
        "instructions",
        context,
        () -> Map.of("content", instructions));
    var event =
        new ToolResultTextDeltaEvent("agent", "call", "tool", "full result\nwith record values");
    assertSame(
        event,
        payloads.observe("Example", "tools", "onActing", context, Flux.just(event)).blockLast());
    assertEquals(instructions, payload(0).path("content").asText());
    assertEquals(event.getDelta(), payload(1).path("delta").asText());
    assertEquals("completed", payload(2).path("status").asText());
    assertTrue(
        logs.list.stream()
            .allMatch(entry -> entry.getFormattedMessage().contains("sessionId=payload-test")));
  }

  /**
   * A broken diagnostic supplier cannot break dispatch, and failures preserve the original
   * exception.
   */
  @Test
  void loggingFailuresDoNotChangeExecutionAndStreamErrorsRemainVisible() throws Exception {
    var payloads = new MiddlewarePayloadLogger(new MiddlewareLoggingProperties(true));
    payloads.write(
        "Example",
        "tools",
        "onActing",
        "input",
        context,
        () -> {
          throw new IllegalArgumentException("Cannot serialize this payload");
        });
    assertTrue(
        logs.list.getFirst().getFormattedMessage().contains("Middleware payload unavailable"));
    var failure = new IllegalStateException("exact failure description");
    var actual =
        assertThrows(
            IllegalStateException.class,
            () ->
                payloads
                    .observe("Example", "tools", "onActing", context, Flux.error(failure))
                    .blockLast());
    assertSame(failure, actual);
    assertEquals(failure.getMessage(), payload(1).path("message").asText());
  }

  /**
   * Decodes the structured payload suffix so assertions compare actual values, not escaped log
   * text.
   */
  private JsonNode payload(int index) throws Exception {
    String message = logs.list.get(index).getFormattedMessage();
    return JSON.readTree(message.substring(message.indexOf(" payload=") + " payload=".length()));
  }
}
