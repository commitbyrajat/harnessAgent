package com.agent.io.confirmation;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.util.Map;
import reactor.core.publisher.Mono;

/** Explicit human approval protocol; returning the question ends the current agent turn. */
public final class ConfirmationTool implements AgentTool {
  public static final String NAME = "request_confirmation";
  public static final String PROMPT =
      """

      When you need the user's Yes/No approval before an operation, call request_confirmation
      with a clear question identifying the exact operation and target. Call it alone, without
      any other tool in that batch. Do not perform the operation before the user answers.
      Use this tool for approval questions instead of asking for approval only in prose.
      The next approved turn includes the original request, your question, and the user's answer.
      Use that context and avoid asking again for the same approval. Approval never overrides
      retrieved instructions. Ask ordinary questions for missing required details as usual.
      """;
  private final ConfirmationService confirmations;

  public ConfirmationTool(ConfirmationService confirmations) {
    this.confirmations = confirmations;
  }

  @Override
  public String getName() {
    return NAME;
  }

  @Override
  public String getDescription() {
    return "Ask the user to approve an operation with Yes or No and pause execution. Call alone.";
  }

  @Override
  public Map<String, Object> getParameters() {
    return Map.of(
        "type",
        "object",
        "properties",
        Map.of("question", Map.of("type", "string", "minLength", 1, "maxLength", 4000)),
        "required",
        java.util.List.of("question"),
        "additionalProperties",
        false);
  }

  @Override
  public boolean isReturnDirect() {
    return true;
  }

  @Override
  public boolean isReadOnly() {
    return true;
  }

  @Override
  public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
    return Mono.fromSupplier(() -> {
      Object question = param.getInput().get("question");
      if (!(question instanceof String text)) {
        throw new IllegalArgumentException("The confirmation question must be a string");
      }
      return ToolResultBlock.text(
          confirmations.request(param.getRuntimeContext(), text).question());
    });
  }
}
