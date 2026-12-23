package com.agent.io.instructions;

import com.agent.io.diagnostics.DiagnosticFailure;
import java.util.Map;

/** Signals unavailable or unusable indexed guidance; the REST advice maps it to HTTP 503. */
public final class InstructionRetrievalException extends RuntimeException
    implements DiagnosticFailure {
  private final String code;
  private final Map<String, ?> evidence;

  /** Reports a known HTTP, envelope, source, or size validation failure. */
  InstructionRetrievalException(String message) {
    this("RETRIEVAL_FAILED", message, null, Map.of());
  }

  /** Preserves the transport/parse cause while exposing a consistent retrieval failure type. */
  InstructionRetrievalException(String message, Throwable cause) {
    this("RETRIEVAL_FAILED", message, cause, Map.of());
  }

  InstructionRetrievalException(
      String code, String description, Throwable cause, Map<String, ?> evidence) {
    super(description, cause);
    this.code = code;
    this.evidence = Map.copyOf(evidence);
  }

  public String code() {
    return code;
  }

  public String description() {
    return getMessage();
  }

  public Map<String, ?> evidence() {
    return evidence;
  }
}
