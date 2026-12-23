package com.agent.io.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.agent.io.diagnostics.AgentDiagnostics;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class AgentDiagnosticsMiddlewareTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final Logger logger = (Logger) org.slf4j.LoggerFactory.getLogger(AgentDiagnostics.class);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private final AgentDiagnosticsMiddleware middleware = new AgentDiagnosticsMiddleware();
  private final RuntimeContext context =
      RuntimeContext.builder().userId("user").sessionId("session").build();

  @BeforeEach
  void capture() {
    logs.start();
    logger.addAppender(logs);
  }

  @AfterEach
  void release() {
    logger.detachAppender(logs);
    logs.stop();
  }

  @Test
  void textOnlyTurnHasOneSummaryWithAnObservableDescription() {
    middleware
        .onAgent(
            null,
            context,
            new AgentInput(List.of()),
            input -> {
              AgentDiagnostics.turn(context).advertisedTools.set(3);
              return Flux.just(
                  new AgentResultEvent(
                      Msg.builder()
                          .role(MsgRole.ASSISTANT)
                          .textContent("A text answer")
                          .generateReason(GenerateReason.MODEL_STOP)
                          .build()));
            })
        .blockLast();
    var summaries =
        entries().stream()
            .filter(value -> value.path("event").asText().equals("agent_turn_finished"))
            .toList();
    assertEquals(1, summaries.size());
    assertEquals("MODEL_RETURNED_NO_TOOL_CALLS", summaries.getFirst().path("code").asText());
    assertTrue(summaries.getFirst().path("description").asText().contains("3 tool schemas"));
    assertFalse(summaries.getFirst().path("description").asText().contains("A text answer"));
  }

  @Test
  void originalBlockingDescriptionSurvivesWrapperExceptionAndSummary() {
    var failure = new IllegalStateException("Generic wrapper");
    assertSame(
        failure,
        assertThrows(
            IllegalStateException.class,
            () ->
                middleware
                    .onAgent(
                        null,
                        context,
                        new AgentInput(List.of()),
                        input -> {
                          AgentDiagnostics.blocked(
                              context,
                              "acting_review",
                              "REVIEW_MODEL_REJECTED",
                              "The required reason field is missing.",
                              Map.of("callId", "c1"));
                          return Flux.error(failure);
                        })
                    .blockLast()));
    assertTrue(
        entries().stream()
            .anyMatch(value ->
                value.path("event").asText().equals("agent_turn_finished")
                    && value
                        .path("description")
                        .asText()
                        .equals("The required reason field is missing.")));
  }

  @Test
  void cancellationAndTimeoutHaveDescriptionsInsteadOfSilentTermination() {
    middleware
        .onAgent(null, context, new AgentInput(List.of()), input -> Flux.never())
        .take(java.time.Duration.ofMillis(10))
        .blockLast();
    assertTrue(
        entries().stream()
            .anyMatch(value ->
                value.path("code").asText().equals("TURN_CANCELLED")
                    && value.path("description").asText().contains("cancelled before completion")));
    AgentDiagnostics.failure(
        context, "tool_execution", new RuntimeException(new TimeoutException()));
    assertTrue(
        entries().stream().anyMatch(value -> value.path("code").asText().equals("STAGE_TIMEOUT")));
  }

  @Test
  void toolErrorResultReportsItsTextWithoutLoggingSuccessfulResultContent() {
    var logging =
        new ToolLoggingMiddleware(
            new MiddlewarePayloadLogger(new MiddlewareLoggingProperties(false)));
    var input =
        new ActingInput(
            List.of(ToolUseBlock.builder().id("c1").name("remote_tool").input(Map.of()).build()));
    logging
        .onActing(
            null,
            context,
            input,
            ignored ->
                Flux.<AgentEvent>just(
                    new ToolResultTextDeltaEvent(
                        "agent", "c1", "remote_tool", "Connection refused by the MCP server"),
                    new ToolResultEndEvent("agent", "c1", "remote_tool", ToolResultState.ERROR)))
        .blockLast();
    assertTrue(
        entries().stream()
            .anyMatch(value ->
                value.path("code").asText().equals("TOOL_RESULT_ERROR")
                    && value.path("description").asText().contains("Connection refused")));
    logs.list.clear();
    logging
        .onActing(
            null,
            context,
            input,
            ignored ->
                Flux.<AgentEvent>just(
                    new ToolResultTextDeltaEvent(
                        "agent", "c1", "remote_tool", "PRIVATE_SUCCESS_VALUE"),
                    new ToolResultEndEvent("agent", "c1", "remote_tool", ToolResultState.SUCCESS)))
        .blockLast();
    assertFalse(
        logs.list.stream()
            .anyMatch(entry -> entry.getFormattedMessage().contains("PRIVATE_SUCCESS_VALUE")));
  }

  private List<JsonNode> entries() {
    return logs.list.stream()
        .map(ILoggingEvent::getFormattedMessage)
        .filter(line -> line.startsWith("Agent diagnostic: "))
        .map(line -> {
          try {
            return JSON.readTree(line.substring("Agent diagnostic: ".length()));
          } catch (Exception error) {
            throw new AssertionError(error);
          }
        })
        .toList();
  }

  @Test
  void diagnosticTextRedactsCredentialAssignmentsAndMarksTruncation() {
    String text =
        AgentDiagnostics.text(
            "Authorization: Bearer SECRET_TOKEN password=SECRET_PASS {\"api_key\":\"SECRET_KEY\"}");
    assertFalse(text.contains("SECRET_TOKEN"));
    assertFalse(text.contains("SECRET_PASS"));
    assertFalse(text.contains("SECRET_KEY"));
    assertTrue(text.contains("[REDACTED]"));
    assertTrue(AgentDiagnostics.text("x".repeat(2100)).endsWith(" [truncated]"));
  }
}
