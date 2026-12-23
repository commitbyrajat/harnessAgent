package com.agent.io.response;

import io.agentscope.core.util.JsonUtils;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Complete contracts for lifecycle tests that need no domain-specific presentation. */
public final class ResponseFixtures {
  private ResponseFixtures() {}

  public static String passThrough() {
    return document("default", "1", "text", List.of(), null);
  }

  public static String document(
      String profile,
      String version,
      String format,
      List<String> sections,
      Map<String, Object> schema) {
    var outcomes = new LinkedHashMap<String, Object>();
    ResponseContract.OUTCOMES.stream()
        .sorted()
        .forEach(outcome -> outcomes.put(outcome, Map.of("sections", sections)));
    var contract = new LinkedHashMap<String, Object>();
    contract.put("profile", profile);
    contract.put("version", version);
    contract.put("format", format);
    contract.put("guidance", "Keep canonical facts and confirmation questions unchanged.");
    contract.put(
        "manifest",
        Map.of(
            "profile",
            profile,
            "version",
            version,
            "parts",
            List.of("contract"),
            "complete",
            true));
    contract.put("outcomes", outcomes);
    if (schema != null) {
      contract.put("schema", schema);
    }
    return ResponseContract.START
        + "\n"
        + JsonUtils.getJsonCodec().toJson(contract)
        + "\n"
        + ResponseContract.END;
  }

  public static Map<String, Object> schema() {
    return Map.of(
        "type",
        "object",
        "properties",
        Map.of("status", Map.of("type", "string"), "details", Map.of("type", "string")),
        "required",
        List.of("status", "details"),
        "additionalProperties",
        false);
  }
}
