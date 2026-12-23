package com.agent.io.response;

import com.agent.io.diagnostics.DiagnosticFailure;
import java.util.Map;

/** Safe public failure with field-level diagnostics; never contains raw model or contract text. */
public final class ResponseStructureException extends RuntimeException
    implements DiagnosticFailure {
  private final String code;
  private final boolean postExecution;
  private final Map<String, ?> evidence;

  public ResponseStructureException(
      String code,
      String description,
      boolean postExecution,
      Map<String, ?> evidence,
      Throwable cause) {
    super(description, cause);
    this.code = code;
    this.postExecution = postExecution;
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

  public boolean postExecution() {
    return postExecution;
  }
}
