package com.agent.io.diagnostics;

import java.util.Map;

/** Operational evidence kept separate from the fixed public HTTP error message. */
public interface DiagnosticFailure {
  String code();

  String description();

  Map<String, ?> evidence();
}
