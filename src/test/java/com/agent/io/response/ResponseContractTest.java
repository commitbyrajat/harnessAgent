package com.agent.io.response;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ResponseContractTest {
  private final ResponseStructureProperties properties = ResponseStructureProperties.defaults();

  @Test
  void sampleIsCompleteAndRequiresTeamHeadingsForEveryOutcome() throws Exception {
    var sample =
        ResponseContract.parse(
            "response-structure.md",
            Files.readString(Path.of("data/instructions/response-structure.md")),
            properties);
    for (String outcome : ResponseContract.OUTCOMES) {
      assertFalse(sample.violations("Unstructured answer", outcome).isEmpty());
      assertTrue(
          sample
              .violations(
                  "## Summary\n\nPending.\n\n## Details\n\nCanonical question?\n\n## Next action\n\nReply Yes or No.",
                  outcome)
              .isEmpty());
    }
    assertFalse(
        sample.violations("## Details\n\n## Summary\n\n## Next action", "completed").isEmpty());
  }

  @Test
  void rejectsPartialMixedWrongProfileAndInvalidManifest() {
    String doc = ResponseFixtures.passThrough();
    assertCode("RESPONSE_CONTRACT_INCOMPLETE", doc.replace(ResponseContract.END, ""));
    assertCode("RESPONSE_CONTRACT_INCOMPLETE", doc + doc);
    assertCode(
        "RESPONSE_CONTRACT_INVALID",
        doc.replace("\"profile\":\"default\"", "\"profile\":\"other-team\""));
    assertCode("RESPONSE_CONTRACT_INVALID", doc.replace("\"complete\":true", "\"complete\":false"));
    assertCode("RESPONSE_CONTRACT_INVALID", doc.replace("\"no_action\"", "\"unknown_outcome\""));
  }

  @Test
  void usesLatestValidatorWithJsonStringBoundaryAndSafePathEvidence() {
    var contract =
        ResponseContract.parse(
            "json.md",
            ResponseFixtures.document("default", "1", "json", List.of(), ResponseFixtures.schema()),
            properties);
    assertTrue(
        contract
            .violations("{\"status\":\"completed\",\"details\":\"Done\"}", "completed")
            .isEmpty());
    assertFalse(contract.violations("{\"status\":42}", "completed").isEmpty());
    assertTrue(
        contract
            .violations("{\"status\":\"completed\"}", "completed")
            .toString()
            .contains("details"));
    assertFalse(
        contract
            .violations(
                "{\"status\":\"ok\",\"details\":\"private-record-value\",\"extra\":1}", "completed")
            .toString()
            .contains("private-record-value"));
    assertFalse(contract.violations("{} {}", "completed").isEmpty());
  }

  @Test
  void validatesSchemasBeforeToolsAndRejectsExternalReferences() {
    assertCode(
        "RESPONSE_CONTRACT_INVALID",
        ResponseFixtures.document(
            "default", "1", "json", List.of(), Map.of("type", "object", "required", "invalid")));
    assertCode(
        "RESPONSE_CONTRACT_INVALID",
        ResponseFixtures.document(
            "default",
            "1",
            "json",
            List.of(),
            Map.of("type", "object", "$ref", "https://example.invalid/schema")));
    assertCode(
        "RESPONSE_CONTRACT_INVALID",
        ResponseFixtures.document(
            "default", "1", "json", List.of(), Map.of("type", "object", "$ref", "#/missing")));
  }

  @Test
  void honorsVersionAndDigestPins() {
    var pinned =
        new ResponseStructureProperties("default", "2", "", Duration.ofSeconds(2), 2000, false);
    assertThrows(
        ResponseStructureException.class,
        () -> ResponseContract.parse("contract.md", ResponseFixtures.passThrough(), pinned));
    var digest =
        new ResponseStructureProperties(
            "default", "1", "0".repeat(64), Duration.ofSeconds(2), 2000, false);
    assertThrows(
        ResponseStructureException.class,
        () -> ResponseContract.parse("contract.md", ResponseFixtures.passThrough(), digest));
  }

  private void assertCode(String code, String document) {
    assertEquals(
        code,
        assertThrows(
                ResponseStructureException.class,
                () -> ResponseContract.parse("response-structure.md", document, properties))
            .code());
  }
}
