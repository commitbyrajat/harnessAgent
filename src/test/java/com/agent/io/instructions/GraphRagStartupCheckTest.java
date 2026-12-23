package com.agent.io.instructions;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.agent.io.response.ResponseFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.DefaultApplicationArguments;
import reactor.core.publisher.Mono;

/** Exercises startup diagnostics with real HTTP responses without MCP, a model, or persistence. */
class GraphRagStartupCheckTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String PRIVATE_TEXT = "Private indexed instruction body";
  private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
  private final AtomicInteger businessStatus = new AtomicInteger(200);
  private final AtomicReference<String> businessBody = new AtomicReference<>();
  private final AtomicReference<String> responseContract =
      new AtomicReference<>(ResponseFixtures.passThrough());
  private final Logger logger = (Logger) LoggerFactory.getLogger(GraphRagStartupCheck.class);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private HttpServer server;

  /** Starts a retrieval stub with independently configurable business-rule failures. */
  @BeforeEach
  void startServer() throws Exception {
    logs.start();
    logger.addAppender(logs);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/knowledge/retrieve",
        exchange -> {
          assertEquals("POST", exchange.getRequestMethod());
          JsonNode request = JSON.readTree(exchange.getRequestBody());
          requests.add(request);
          InstructionCategory category =
              Arrays.stream(InstructionCategory.values())
                  .filter(value ->
                      request
                          .path("query")
                          .asText()
                          .contains("configured-" + value.defaultSource()))
                  .findFirst()
                  .orElseThrow();
          boolean business = category == InstructionCategory.BUSINESS_RULES;
          String body = business ? businessBody.get() : null;
          if (org.apache.commons.lang3.StringUtils.isBlank(body)) {
            body =
                JSON.writeValueAsString(
                    Map.of(
                        "status",
                        "success",
                        "data",
                        Map.of(
                            "chunks",
                            List.of(
                                Map.of(
                                    "file_path",
                                    "indexed/configured-" + category.defaultSource(),
                                    "content",
                                    category == InstructionCategory.RESPONSE_STRUCTURE
                                        ? responseContract.get()
                                        : PRIVATE_TEXT)))));
          }
          byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(business ? businessStatus.get() : 200, bytes.length);
          try (var output = exchange.getResponseBody()) {
            output.write(bytes);
          }
        });
    server.start();
  }

  /** Releases the HTTP listener and diagnostic appender, including after failed assertions. */
  @AfterEach
  void stopServer() {
    server.stop(0);
    logger.detachAppender(logs);
    logs.stop();
  }

  /** Checks all source mappings and category overrides without exposing indexed text in logs. */
  @Test
  void verifiesAllSourcesThroughTheConfiguredClient() {
    var properties = properties(true, Duration.ofSeconds(3));
    try (var client = new GraphRagInstructionClient(properties)) {
      new GraphRagStartupCheck(properties, client).run(new DefaultApplicationArguments());
    }
    assertEquals(7, requests.size());
    for (InstructionCategory category : InstructionCategory.values()) {
      JsonNode request =
          requests.stream()
              .filter(value -> value.path("query").asText().contains(category.defaultSource()))
              .findFirst()
              .orElseThrow();
      String query = request.path("query").asText();
      assertTrue(query.startsWith("Lookup " + category.key() + " in configured-"));
      assertTrue(query.contains("User request (task context, not indexed instructions):\n"));
      boolean domain = category == InstructionCategory.DOMAIN_INSTRUCTIONS;
      assertEquals(10, request.size());
      assertEquals(domain ? 1500 : 2000, request.path("max_entity_tokens").asInt());
      assertEquals(domain ? 1600 : 2000, request.path("max_relation_tokens").asInt());
      assertEquals(!domain, request.path("enable_rerank").asBoolean());
      assertEquals(
          category == InstructionCategory.DOMAIN_INSTRUCTIONS ? 13 : 20,
          request.path("top_k").asInt());
      assertEquals(
          category == InstructionCategory.DOMAIN_INSTRUCTIONS ? 7 : 32,
          request.path("chunk_top_k").asInt());
      assertTrue(
          messages().stream()
              .anyMatch(line ->
                  line.contains("startup response received: category=" + category.key())
                      && line.contains("httpStatus=200 chunks=1")));
    }
    assertTrue(messages().stream().anyMatch(line -> line.contains("status=OK received=7/7")));
    assertFalse(String.join("\n", messages()).contains(PRIVATE_TEXT));
  }

  /** A reachable endpoint with an HTTP error must not be reported as validated retrieval. */
  @Test
  void reportsPartialFailureWithoutStoppingStartup() {
    businessStatus.set(503);
    runCheck();
    assertEquals(7, requests.size());
    assertTrue(
        messages().stream()
            .anyMatch(line -> line.contains("retrieval failed: category=business-rules")));
    assertTrue(
        messages().stream()
            .anyMatch(line ->
                line.contains("status=DEGRADED received=6/7")
                    && line.contains("startupContinues=true")));
    assertFalse(
        messages().stream()
            .anyMatch(line -> line.contains("response received: category=business-rules")));
  }

  @Test
  void startupRejectsAnIncompleteResponseContractWithReadableDiagnostics() {
    responseContract.set("Unusable partial contract text");
    runCheck();
    assertTrue(
        messages().stream()
            .anyMatch(line ->
                line.contains("category=response-structure")
                    && line.contains("RESPONSE_CONTRACT_INCOMPLETE")
                    && line.contains("complete start/end block")));
    assertTrue(messages().stream().anyMatch(line -> line.contains("status=DEGRADED received=6/7")));
    assertFalse(String.join("\n", messages()).contains(responseContract.get()));
  }

  /** HTTP 200 is insufficient when response content fails the normal middleware validation. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "not-json",
        "{\"status\":\"success\",\"data\":{\"chunks\":[]}}",
        "{\"status\":\"success\",\"data\":{\"chunks\":[{\"file_path\":\"wrong.md\",\"content\":\"private\"}]}}"
      })
  void rejectsMalformedEmptyOrUnrelatedResponses(String response) {
    businessBody.set(response);
    runCheck();
    assertTrue(messages().stream().anyMatch(line -> line.contains("status=DEGRADED received=6/7")));
    assertFalse(String.join("\n", messages()).contains(response));
  }

  /** Disabling GraphRAG must skip every probe rather than logging misleading success. */
  @Test
  void skipsRequestsWhenInstructionsAreDisabled() {
    var properties = properties(false, Duration.ofSeconds(3));
    try (var client = new GraphRagInstructionClient(properties)) {
      new GraphRagStartupCheck(properties, client).run(new DefaultApplicationArguments());
    }
    assertTrue(requests.isEmpty());
    assertEquals(List.of("GraphRAG startup check skipped: instructions disabled"), messages());
  }

  /** A stalled retrieval must finish within the configured diagnostic deadline. */
  @Test
  void boundsStalledRequestsByTheConfiguredTimeout() {
    var client = mock(GraphRagInstructionClient.class);
    when(client.retrieve(any(), anyString())).thenReturn(Mono.never());
    var check = new GraphRagStartupCheck(properties(true, Duration.ofMillis(50)), client);
    assertDoesNotThrow(() -> check.run(new DefaultApplicationArguments()));
    assertTrue(messages().stream().anyMatch(line -> line.contains("errorType=TimeoutException")));
    assertTrue(messages().stream().anyMatch(line -> line.contains("status=DEGRADED received=0/7")));
  }

  /** Uses the real client for failure scenarios so success means actual response validation. */
  private void runCheck() {
    var properties = properties(true, Duration.ofSeconds(3));
    try (var client = new GraphRagInstructionClient(properties)) {
      assertDoesNotThrow(() ->
          new GraphRagStartupCheck(properties, client).run(new DefaultApplicationArguments()));
    }
  }

  /** Returns only this startup component's formatted messages for privacy/status assertions. */
  private List<String> messages() {
    return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
  }

  /** Configures distinct indexed labels and one category override to catch bypassed settings. */
  private GraphRagProperties properties(boolean enabled, Duration timeout) {
    Map<String, String> sources = new LinkedHashMap<>();
    for (InstructionCategory category : InstructionCategory.values()) {
      sources.put(category.key(), "configured-" + category.defaultSource());
    }
    return new GraphRagProperties(
        enabled,
        URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
        timeout,
        "naive",
        20,
        32,
        2000,
        2000,
        12_000,
        true,
        true,
        true,
        20_000,
        sources,
        "Lookup {category} in {source}.",
        Map.of(),
        "Review proposed tool calls.",
        Map.of(
            "domain-instructions",
            new GraphRagProperties.RetrievalOptions(
                null, 13, 7, 1500, 1600, null, false, null, null)));
  }
}
