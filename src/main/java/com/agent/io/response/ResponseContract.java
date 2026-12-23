package com.agent.io.response;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;

/**
 * Complete bounded contract, independent of semantic retrieval rank and the latest user message.
 */
public final class ResponseContract {
  public static final String START = "<!-- response-structure:start -->";
  public static final String END = "<!-- response-structure:end -->";
  public static final Set<String> OUTCOMES =
      Set.of(
          "completed",
          "partial",
          "needs_confirmation",
          "needs_clarification",
          "cancelled",
          "no_action");
  private static final ObjectMapper JSON =
      new ObjectMapper()
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  private static final SchemaRegistry SCHEMAS =
      SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
  private final String source;
  private final String document;
  private final JsonNode definition;
  private final Schema schema;
  private final int chunks;

  private ResponseContract(String source, String document, JsonNode definition, Schema schema) {
    this(source, document, definition, schema, 1);
  }

  private ResponseContract(
      String source, String document, JsonNode definition, Schema schema, int chunks) {
    this.source = source;
    this.document = document;
    this.definition = definition;
    this.schema = schema;
    this.chunks = chunks;
  }

  ResponseContract withChunks(int chunks) {
    return new ResponseContract(source, document, definition, schema, chunks);
  }

  public static ResponseContract parse(
      String source, String document, ResponseStructureProperties properties) {
    int start = document.indexOf(START);
    int end = document.indexOf(END);
    if (start < 0
        || end < start
        || document.indexOf(START, start + START.length()) >= 0
        || document.indexOf(END, end + END.length()) >= 0) {
      throw failure(
          "RESPONSE_CONTRACT_INCOMPLETE",
          "The retrieved response contract must contain exactly one complete start/end block.",
          source,
          "contractBlock",
          null);
    }
    String payload = document.substring(start + START.length(), end).strip();
    try {
      JsonNode root = JSON.readTree(payload);
      require(root != null && root.isObject(), "contract must be an object");
      require(
          text(root, "profile").equals(properties.profile()),
          "profile does not match the configured deployment profile");
      String version = text(root, "version");
      require(
          StringUtils.isBlank(properties.version()) || version.equals(properties.version()),
          "version does not match the configured version");
      String format = text(root, "format");
      require(
          Set.of("json", "markdown", "text").contains(format),
          "format must be json, markdown, or text");
      text(root, "guidance");
      JsonNode manifest = root.path("manifest");
      require(
          manifest.isObject()
              && manifest.path("complete").isBoolean()
              && manifest.path("complete").booleanValue(),
          "manifest.complete must be true");
      require(
          text(manifest, "profile").equals(properties.profile())
              && text(manifest, "version").equals(version),
          "manifest identity differs from the contract");
      require(
          manifest.path("parts").equals(JSON.valueToTree(List.of("contract"))),
          "only a self-contained contract part is supported");
      JsonNode outcomes = root.path("outcomes");
      require(
          outcomes.isObject() && outcomes.size() == OUTCOMES.size(),
          "all six outcome variants are required");
      for (String outcome : OUTCOMES) {
        JsonNode rules = outcomes.path(outcome);
        require(
            rules.isObject() && rules.path("sections").isArray(),
            "each outcome must define sections");
        var unique = new java.util.HashSet<String>();
        for (JsonNode section : rules.path("sections")) {
          require(
              section.isTextual()
                  && !section.asText().isBlank()
                  && !section.asText().contains("\n")
                  && unique.add(section.asText()),
              "section headings must be distinct nonblank single lines");
        }
      }
      if (StringUtils.isNotBlank(properties.sha256())) {
        String digest =
            HexFormat.of()
                .formatHex(
                    MessageDigest.getInstance("SHA-256")
                        .digest(payload.getBytes(StandardCharsets.UTF_8)));
        require(
            digest.equalsIgnoreCase(properties.sha256()),
            "contract SHA-256 differs from the configured digest");
      }
      Schema schema = null;
      if (format.equals("json")) {
        JsonNode schemaNode = root.path("schema");
        require(
            schemaNode.isObject() && schemaNode.path("type").asText().equals("object"),
            "JSON profiles require an object JSON Schema");
        checkReferences(schemaNode);
        var meta =
            SCHEMAS.getSchema(
                com.networknt.schema.SchemaLocation.of(
                    SpecificationVersion.DRAFT_2020_12.getDialectId()));
        var schemaIssues = meta.validate(schemaNode.toString(), InputFormat.JSON);
        if (!schemaIssues.isEmpty()) {
          var issue = schemaIssues.getFirst();
          throw new ResponseStructureException(
              "RESPONSE_CONTRACT_INVALID",
              "The response contract JSON Schema violates draft 2020-12 at "
                  + issue.getInstanceLocation()
                  + " (keyword "
                  + issue.getKeyword()
                  + ").",
              false,
              Map.of(
                  "source",
                  source,
                  "schemaPath",
                  issue.getInstanceLocation().toString(),
                  "expected",
                  "schema keyword " + issue.getKeyword(),
                  "observed",
                  issue.getInstanceNode().getNodeType().name()),
              null);
        }
        schema = SCHEMAS.getSchema(schemaNode.toString(), InputFormat.JSON);
        schema.initializeValidators();
      }
      return new ResponseContract(source, document, root, schema);
    } catch (ResponseStructureException error) {
      throw error;
    } catch (Exception error) {
      String reason =
          error instanceof InvalidContract
              ? error.getMessage()
              : "contract JSON or schema could not be parsed";
      throw failure(
          "RESPONSE_CONTRACT_INVALID",
          "Invalid response contract: " + reason + ".",
          source,
          "contract",
          error);
    }
  }

  private static String text(JsonNode node, String field) {
    require(
        node.path(field).isTextual() && !node.path(field).asText().isBlank(),
        field + " must be a nonblank string");
    return node.path(field).asText();
  }

  private static void require(boolean valid, String reason) {
    if (!valid) {
      throw new InvalidContract(reason);
    }
  }

  private static final class InvalidContract extends IllegalArgumentException {
    InvalidContract(String reason) {
      super(reason);
    }
  }

  /** Never resolve network/file references from indexed content during validation. */
  private static void checkReferences(JsonNode node) {
    if (node.isObject()) {
      for (var entry : node.properties()) {
        String name = entry.getKey();
        require(
            !name.equals("$id") && !name.equals("$dynamicRef"),
            "$id and $dynamicRef are unsupported");
        if (name.equals("$ref")) {
          require(
              entry.getValue().isTextual() && entry.getValue().asText().startsWith("#/"),
              "only local JSON Pointer schema references are supported");
        }
        if (name.equals("$schema")) {
          require(
              entry.getValue().asText().equals(SpecificationVersion.DRAFT_2020_12.getDialectId()),
              "only draft 2020-12 schemas are supported");
        }
        checkReferences(entry.getValue());
      }
    } else if (node.isArray()) {
      node.forEach(ResponseContract::checkReferences);
    }
  }

  public String source() {
    return source;
  }

  public String profile() {
    return definition.path("profile").asText();
  }

  public String version() {
    return definition.path("version").asText();
  }

  public String format() {
    return definition.path("format").asText();
  }

  public String document() {
    return document;
  }

  public Map<String, Object> schemaDefinition() {
    return JSON.convertValue(definition.path("schema"), Map.class);
  }

  public Map<String, ?> identity() {
    return Map.of(
        "profile", profile(), "version", version(), "source", source, "format", format(), "chunks",
        chunks);
  }

  public String guidance() {
    return "Response structure (presentation only; security, business rules, tool schemas and factual outcomes take precedence):\n"
        + definition
        + "\nPreserve the exact canonical answer and confirmation question in the presentation. Never invent action results. Do not change any tool arguments or internal review JSON protocols.";
  }

  /** Diagnostics contain paths and types, never actual personal values or complete responses. */
  public List<Map<String, String>> violations(String answer, String outcome) {
    var issues = new ArrayList<Map<String, String>>();
    if (answer.isBlank()) {
      return List.of(Map.of("path", "$", "expected", "nonblank response", "observed", "empty"));
    }
    if (schema != null) {
      try {
        JsonNode value = JSON.readTree(answer);
        for (var issue : schema.validate(value.toString(), InputFormat.JSON)) {
          if (issues.size() == 10) {
            break;
          }
          issues.add(
              Map.of(
                  "path",
                  issue.getInstanceLocation().toString(),
                  "schemaPath",
                  issue.getSchemaLocation().toString(),
                  "field",
                  StringUtils.defaultString(issue.getProperty()),
                  "expected",
                  "schema keyword " + issue.getKeyword(),
                  "observed",
                  issue.getInstanceNode() == null
                      ? "missing"
                      : issue.getInstanceNode().getNodeType().name()));
        }
      } catch (Exception ignored) {
        issues.add(
            Map.of("path", "$", "expected", "valid JSON object", "observed", "unparseable JSON"));
      }
    } else {
      List<String> lines = answer.lines().map(String::strip).toList();
      int previous = -1;
      for (JsonNode section : definition.path("outcomes").path(outcome).path("sections")) {
        String heading = section.asText();
        String line = format().equals("markdown") ? "## " + heading : heading;
        int index = lines.indexOf(line);
        if (index < 0 || index <= previous) {
          issues.add(
              Map.of(
                  "path",
                  "sections." + heading,
                  "expected",
                  "required heading in order",
                  "observed",
                  index < 0 ? "missing" : "out of order"));
        }
        previous = index;
      }
    }
    return List.copyOf(issues);
  }

  public static ResponseStructureException failure(
      String code, String description, String source, String path, Throwable cause) {
    return new ResponseStructureException(
        code, description, false, Map.of("source", source, "path", path), cause);
  }
}
