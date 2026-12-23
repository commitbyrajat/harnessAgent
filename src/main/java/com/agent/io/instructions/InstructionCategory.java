package com.agent.io.instructions;

/**
 * Stable instruction roles shared by configuration, retrieval, and lifecycle hooks. Declaration
 * order also controls category middleware priority; update hook tests if it changes.
 */
public enum InstructionCategory {
  SYSTEM_PROMPT("system-prompt", "System prompt"),
  DOMAIN_INSTRUCTIONS("domain-instructions", "Domain instructions"),
  TOOL_INSTRUCTIONS("tool-instructions", "Tool instructions"),
  BUSINESS_RULES("business-rules", "Business rules"),
  SECURITY_POLICIES("security-policies", "Security policies"),
  SKILLS("skills", "Skills"),
  RESPONSE_STRUCTURE("response-structure", "Response structure");

  private final String key;
  private final String title;

  /** Associates the Spring configuration key with the heading shown in retrieved guidance. */
  InstructionCategory(String key, String title) {
    this.key = key;
    this.title = title;
  }

  /** Returns the key used in graphrag.sources, query overrides, and structured log fields. */
  public String key() {
    return key;
  }

  /** Returns the readable heading used in model guidance and query-template expansion. */
  public String title() {
    return title;
  }

  /**
   * Returns the sample indexing convention; runtime retrieval uses the configured source mapping.
   */
  public String defaultSource() {
    return key + ".md";
  }
}
