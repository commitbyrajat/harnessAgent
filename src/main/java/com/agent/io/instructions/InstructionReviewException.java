package com.agent.io.instructions;

/** A rejected tool batch or a failed instruction review; never contains model output. */
public final class InstructionReviewException extends RuntimeException {
  private final boolean rejected;

  /**
   * Distinguishes a valid rejection (HTTP 422) from an unavailable/invalid decision (HTTP 502). The
   * public message is fixed text so model output and tool arguments are not returned to clients.
   */
  public InstructionReviewException(boolean rejected, Throwable cause) {
    super(
        rejected
            ? "Proposed tools conflict with retrieved tool instructions, business rules, or security policies."
            : "Could not evaluate proposed tools against retrieved tool instructions, business rules, and security policies.",
        cause);
    this.rejected = rejected;
  }

  /**
   * Returns true only for an explicit boolean rejection, not for review infrastructure failures.
   */
  public boolean rejected() {
    return rejected;
  }
}
