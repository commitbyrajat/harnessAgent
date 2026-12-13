package com.agent.io.instructions;

/** Signals unavailable or unusable indexed guidance; the REST advice maps it to HTTP 503. */
public final class InstructionRetrievalException extends RuntimeException {
  /** Reports a known HTTP, envelope, source, or size validation failure. */
  InstructionRetrievalException(String message) {
    super(message);
  }

  /** Preserves the transport/parse cause while exposing a consistent retrieval failure type. */
  InstructionRetrievalException(String message, Throwable cause) {
    super(message, cause);
  }
}
