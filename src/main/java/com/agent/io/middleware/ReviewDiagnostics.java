package com.agent.io.middleware;

import com.agent.io.diagnostics.AgentDiagnostics;
import com.agent.io.instructions.GraphRagInstructionClient.Instructions;
import com.agent.io.instructions.InstructionCategory;
import com.agent.io.instructions.InstructionReviewException;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.middleware.ActingInput;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Validates diagnostic citations without changing the review model's allow/deny decision. */
final class ReviewDiagnostics {
  private ReviewDiagnostics() {}

  static InstructionReviewException rejected(
      JsonNode decision, Map<InstructionCategory, Instructions> supplied, ActingInput input) {
    var violations = new ArrayList<Map<String, Object>>();
    var errors = new ArrayList<String>();
    JsonNode reported = decision.path("violations");
    if (!reported.isArray() || reported.isEmpty()) {
      errors.add("NO_STRUCTURED_POLICY_EVIDENCE");
    }
    if (reported.isArray()) {
      for (int index = 0; index < Math.min(reported.size(), 20); index++) {
        var violation = reported.get(index);
        var detail = new LinkedHashMap<String, Object>();
        String callId = violation.path("callId").asText("");
        var call =
            input.toolCalls().stream().filter(value -> callId.equals(value.getId())).findFirst();
        detail.put("callId", AgentDiagnostics.text(callId));
        detail.put("toolName", call.map(value -> value.getName()).orElse("unverified"));
        if (call.isEmpty()) {
          errors.add("CALL_ID_NOT_PROPOSED");
        }
        String type = violation.path("type").asText("ACTION_POLICY_CONFLICT");
        detail.put("type", AgentDiagnostics.text(type));
        for (String field : List.of("description", "expected", "observed")) {
          detail.put(field, AgentDiagnostics.text(violation.path(field).asText("")));
        }
        var policies = new ArrayList<Map<String, Object>>();
        JsonNode citations = violation.path("policies");
        if (!citations.isArray() || citations.isEmpty()) {
          errors.add("NO_POLICY_CITATIONS");
        }
        if (citations.isArray()) {
          for (int policyIndex = 0; policyIndex < Math.min(citations.size(), 8); policyIndex++) {
            var citation = citations.get(policyIndex);
            String category = citation.path("category").asText("");
            String source = citation.path("source").asText("");
            String rule = citation.path("rule").asText("");
            Instructions instructions =
                supplied.entrySet().stream()
                    .filter(entry -> entry.getKey().key().equals(category))
                    .map(Map.Entry::getValue)
                    .findFirst()
                    .orElse(null);
            boolean sourceMatches = instructions != null && instructions.source().equals(source);
            boolean ruleMatches =
                sourceMatches
                    && !rule.isBlank()
                    && normalize(instructions.content()).contains(normalize(rule));
            if (!sourceMatches) {
              errors.add("SOURCE_NOT_SUPPLIED_FOR_CATEGORY");
            } else if (!ruleMatches) {
              errors.add("QUOTED_RULE_NOT_FOUND");
            }
            policies.add(
                Map.of(
                    "category",
                    AgentDiagnostics.text(category),
                    "source",
                    AgentDiagnostics.text(source),
                    "rule",
                    AgentDiagnostics.text(rule),
                    "verified",
                    ruleMatches));
          }
          if (citations.size() > 8) {
            errors.add("POLICY_EVIDENCE_TRUNCATED");
          }
        }
        if (type.equals("POLICY_CONTRADICTION")
            && policies.stream()
                    .filter(policy -> Boolean.TRUE.equals(policy.get("verified")))
                    .map(policy ->
                        policy.get("category")
                            + "\n"
                            + policy.get("source")
                            + "\n"
                            + normalize(policy.get("rule").toString()))
                    .distinct()
                    .count()
                < 2) {
          errors.add("CONTRADICTION_REQUIRES_TWO_VERIFIED_RULES");
        }
        detail.put("policies", policies);
        violations.add(detail);
      }
      if (reported.size() > 20) {
        errors.add("VIOLATIONS_TRUNCATED");
      }
    }
    String reason =
        decision.path("reason").isTextual() ? decision.path("reason").asText().strip() : "";
    if (reason.isEmpty()) {
      reason =
          violations.stream()
              .map(value -> value.get("description").toString())
              .filter(value -> !value.isBlank())
              .collect(java.util.stream.Collectors.joining("; "));
    }
    if (reason.isEmpty()) {
      reason =
          "The acting-review model rejected the batch but supplied no explanation or conflicting rule.";
    }
    var evidence = new LinkedHashMap<String, Object>();
    evidence.put("reasonSource", "review_model");
    evidence.put("evidenceVerified", errors.isEmpty());
    evidence.put("evidenceErrors", errors.stream().distinct().toList());
    evidence.put(
        "verificationScope",
        "Only the supplied source, quoted rule, and proposed call references are checked; the conflict itself is the review model's assessment.");
    evidence.put(
        "evidenceValidationDescription",
        errors.isEmpty()
            ? "All cited sources, quoted rules, and call IDs were found in the supplied review context."
            : errors.stream()
                .distinct()
                .map(error ->
                    switch (error) {
                      case "NO_STRUCTURED_POLICY_EVIDENCE" ->
                          "The model supplied no structured violations from which to verify policy evidence.";
                      case "CALL_ID_NOT_PROPOSED" ->
                          "A cited call ID was missing or was not in the proposed batch.";
                      case "NO_POLICY_CITATIONS" ->
                          "A reported violation supplied no policy citations.";
                      case "SOURCE_NOT_SUPPLIED_FOR_CATEGORY" ->
                          "A cited source/category pair was not supplied to the review model.";
                      case "QUOTED_RULE_NOT_FOUND" ->
                          "A quoted rule was empty or could not be found in the supplied source.";
                      case "CONTRADICTION_REQUIRES_TWO_VERIFIED_RULES" ->
                          "The reported policy contradiction did not cite two distinct verified rules.";
                      case "POLICY_EVIDENCE_TRUNCATED" ->
                          "More than eight policy citations were returned; only the first eight were checked and logged.";
                      default ->
                          "More than twenty violations were returned; only the first twenty were checked and logged.";
                    })
                .collect(java.util.stream.Collectors.joining(" ")));
    evidence.put("violations", violations);
    evidence.put(
        "proposedCalls",
        input.toolCalls().stream()
            .map(call ->
                Map.of(
                    "callId",
                    call.getId(),
                    "toolName",
                    call.getName(),
                    "argumentFields",
                    call.getInput() == null ? java.util.Set.of() : call.getInput().keySet()))
            .toList());
    return new InstructionReviewException(
        true, null, "REVIEW_MODEL_REJECTED", AgentDiagnostics.text(reason), evidence);
  }

  private static String normalize(String text) {
    return text.replaceAll("\\s+", " ").strip();
  }
}
