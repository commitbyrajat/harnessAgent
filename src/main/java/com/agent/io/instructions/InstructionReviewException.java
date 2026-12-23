package com.agent.io.instructions;

import com.agent.io.diagnostics.DiagnosticFailure;
import java.util.Map;

/** A rejected tool batch or a failed instruction review; never contains model output. */
public final class InstructionReviewException extends RuntimeException
    implements DiagnosticFailure {
  private final boolean rejected;
  private final String code;
  private final String description;
  private final Map<String, ?> evidence;

  /**
   * Distinguishes a valid rejection (HTTP 422) from an unavailable/invalid decision (HTTP 502). The
   * public message is fixed text so model output and tool arguments are not returned to clients.
   */
  public InstructionReviewException(boolean rejected, Throwable cause) {
    this(
        rejected,
        cause,
        rejected ? "REVIEW_MODEL_REJECTED" : "REVIEW_FAILED",
        rejected
            ? "The acting-review model rejected the proposed tool batch."
            : "The acting review could not produce a valid decision.",
        Map.of());
  }

  public InstructionReviewException(
      boolean rejected, Throwable cause, String code, String description, Map<String, ?> evidence) {
    super(
        rejected
            ? "Proposed tools conflict with retrieved tool instructions, business rules, or security policies."
            : "Could not evaluate proposed tools against retrieved tool instructions, business rules, and security policies.",
        cause);
    this.rejected = rejected;
    this.code = code;
    this.description = description;
    this.evidence = Map.copyOf(evidence);
  }

  public String code() {
    return code;
  }

  public String description() {
    return description;
  }

  public Map<String, ?> evidence() {
    return evidence;
  }

  /**
   * Returns true only for an explicit boolean rejection, not for review infrastructure failures.
   */
  public boolean rejected() {
    return rejected;
  }
}
