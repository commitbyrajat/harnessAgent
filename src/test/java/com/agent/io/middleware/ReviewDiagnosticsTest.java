package com.agent.io.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.agent.io.diagnostics.AgentDiagnostics;
import com.agent.io.instructions.GraphRagInstructionClient.Instructions;
import com.agent.io.instructions.InstructionCategory;
import com.agent.io.instructions.InstructionReviewException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/** Exercises cited evidence and normal warning logs with payload logging disabled. */
class ReviewDiagnosticsTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String RULE = "A status update requires a non-empty reason.";
  private static final ActingInput INPUT =
      new ActingInput(
          List.of(
              ToolUseBlock.builder()
                  .id("call-1")
                  .name("change_status")
                  .input(Map.of("status", "INACTIVE"))
                  .build()));
  private static final Map<InstructionCategory, Instructions> POLICIES =
      Map.of(
          InstructionCategory.BUSINESS_RULES, new Instructions("business-rules.md", RULE, 1),
          InstructionCategory.TOOL_INSTRUCTIONS,
              new Instructions("tool-instructions.md", "Status changes may omit a reason.", 1),
          InstructionCategory.SECURITY_POLICIES,
              new Instructions("security-policies.md", "Stay within scope.", 1));

  @Test
  void normalWarningsContainDescriptionAndVerifiedRuleWithoutPayloadLogging() throws Exception {
    var logger = (Logger) org.slf4j.LoggerFactory.getLogger(AgentDiagnostics.class);
    var logs = new ListAppender<ILoggingEvent>();
    logs.start();
    logger.addAppender(logs);
    try {
      String response = response("business-rules.md", RULE, "call-1");
      var reviewer =
          new ToolInstructionReviewer(
              model(response),
              "Review supplied rules.",
              new MiddlewarePayloadLogger(new MiddlewareLoggingProperties(false)));
      var context = RuntimeContext.builder().userId("u").sessionId("s").build();
      context.put(
          ReasoningInput.class,
          new ReasoningInput(
              List.of(Msg.builder().role(MsgRole.USER).textContent("Change status").build()),
              List.of(
                  ToolSchema.builder()
                      .name("change_status")
                      .description("Change status")
                      .parameters(Map.of("type", "object"))
                      .build()),
              GenerateOptions.builder().build()));
      POLICIES.forEach(
          (category, instructions) -> reviewer.addInstructions(context, category, instructions));
      var error =
          assertThrows(
              InstructionReviewException.class,
              () ->
                  reviewer
                      .onActing(
                          null, context, INPUT, input -> fail("Rejected tools must not dispatch"))
                      .blockLast());
      assertTrue(error.rejected());
      assertFalse(error.getMessage().contains("omitted"), "Public HTTP errors remain generic");
      JsonNode diagnostic =
          logs.list.stream()
              .map(ILoggingEvent::getFormattedMessage)
              .filter(line -> line.contains("Agent diagnostic: "))
              .map(line -> {
                try {
                  return JSON.readTree(
                      line.substring(
                          line.indexOf("{ ") >= 0 ? line.indexOf("{ ") : line.indexOf('{')));
                } catch (Exception failure) {
                  throw new AssertionError(failure);
                }
              })
              .filter(value -> value.path("code").asText().equals("REVIEW_MODEL_REJECTED"))
              .findFirst()
              .orElseThrow();
      assertEquals(
          "The proposed status update omitted its required reason.",
          diagnostic.path("description").asText());
      assertTrue(diagnostic.path("evidence").path("evidenceVerified").asBoolean());
      assertEquals(
          RULE,
          diagnostic
              .path("evidence")
              .path("violations")
              .get(0)
              .path("policies")
              .get(0)
              .path("rule")
              .asText());
      assertEquals(
          "call-1", diagnostic.path("evidence").path("violations").get(0).path("callId").asText());
    } finally {
      logger.detachAppender(logs);
      logs.stop();
    }
  }

  @Test
  void fabricatedSourceRuleAndCallAreMarkedUnverifiedButRemainRejections() throws Exception {
    for (String response :
        List.of(
            response("not-indexed.md", RULE, "call-1"),
            response("business-rules.md", "Invented restriction", "call-1"),
            response("business-rules.md", RULE, "unknown-call"))) {
      var diagnostic = ReviewDiagnostics.rejected(JSON.readTree(response), POLICIES, INPUT);
      assertTrue(diagnostic.rejected());
      assertEquals(false, diagnostic.evidence().get("evidenceVerified"));
      assertFalse(((List<?>) diagnostic.evidence().get("evidenceErrors")).isEmpty());
    }
  }

  @Test
  void contradictoryPoliciesIncludeBothVerifiedSourceRules() throws Exception {
    var first = policy("business-rules", "business-rules.md", RULE);
    var second =
        policy("tool-instructions", "tool-instructions.md", "Status changes may omit a reason.");
    var decision =
        JSON.valueToTree(
            Map.of(
                "allowed",
                false,
                "reason",
                "Two supplied policies disagree about requiring a reason.",
                "violations",
                List.of(
                    Map.of(
                        "type",
                        "POLICY_CONTRADICTION",
                        "callId",
                        "call-1",
                        "description",
                        "Reason requirements disagree.",
                        "policies",
                        List.of(first, second)))));
    var diagnostic = ReviewDiagnostics.rejected(decision, POLICIES, INPUT);
    assertEquals(true, diagnostic.evidence().get("evidenceVerified"));
    var evidence = JSON.valueToTree(diagnostic.evidence());
    assertEquals(2, evidence.path("violations").get(0).path("policies").size());
  }

  @Test
  void booleanOnlyRejectionsExplicitlyReportMissingExplanation() throws Exception {
    var diagnostic =
        ReviewDiagnostics.rejected(JSON.readTree("{\"allowed\":false}"), POLICIES, INPUT);
    assertTrue(diagnostic.description().contains("supplied no explanation"));
    assertEquals(false, diagnostic.evidence().get("evidenceVerified"));
  }

  private static Map<String, String> policy(String category, String source, String rule) {
    return Map.of("category", category, "source", source, "rule", rule);
  }

  @Test
  void repeatedQuoteWithDifferentWhitespaceDoesNotProveTwoConflictingRules() {
    var decision =
        JSON.valueToTree(
            Map.of(
                "allowed",
                false,
                "violations",
                List.of(
                    Map.of(
                        "type",
                        "POLICY_CONTRADICTION",
                        "callId",
                        "call-1",
                        "policies",
                        List.of(
                            policy("business-rules", "business-rules.md", RULE),
                            policy(
                                "business-rules",
                                "business-rules.md",
                                RULE.replace(" ", "  ")))))));
    var diagnostic = ReviewDiagnostics.rejected(decision, POLICIES, INPUT);
    assertEquals(false, diagnostic.evidence().get("evidenceVerified"));
    assertTrue(
        diagnostic
            .evidence()
            .get("evidenceValidationDescription")
            .toString()
            .contains("two distinct verified rules"));
  }

  private static String response(String source, String rule, String callId) throws Exception {
    return JSON.writeValueAsString(
        Map.of(
            "allowed",
            false,
            "reason",
            "The proposed status update omitted its required reason.",
            "violations",
            List.of(
                Map.of(
                    "type",
                    "ACTION_POLICY_CONFLICT",
                    "callId",
                    callId,
                    "description",
                    "The required reason field is missing.",
                    "expected",
                    "A non-empty reason field",
                    "observed",
                    "reason field missing",
                    "policies",
                    List.of(policy("business-rules", source, rule))))));
  }

  private static Model model(String text) {
    return new Model() {
      public String getModelName() {
        return "diagnostic-review";
      }

      public Flux<ChatResponse> stream(
          List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        return Flux.just(
            ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(text).build()))
                .build());
      }
    };
  }
}
