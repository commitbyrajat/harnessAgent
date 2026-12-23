package com.agent.io.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.agent.io.App;
import com.agent.io.instructions.InstructionCategory;
import com.agent.io.middleware.MiddlewareLoggingProperties;
import com.agent.io.middleware.MiddlewarePayloadLogger;
import com.agent.io.response.ResponseFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.util.MessageUtils;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.tool.MemorySaveTool;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Uses real Compose PostgreSQL/MCP with local model and GraphRAG stubs; no external model calls.
 * Employee operations below are assertions about the bundled mock fixture, not agent domain
 * restrictions. Change these fixture assertions if the Compose sample spec changes; generic runtime
 * code discovers tools.
 */
@EnabledIfSystemProperty(named = "mcp.integration", matches = "true")
class HarnessMcpIntegrationTest {
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path temporaryDirectory;

  /**
   * Covers Swagger, instruction hooks, real MCP dispatch, failure responses, history, and durable
   * memory. Unique agent/user namespaces isolate persisted data from other runs and interactive
   * sessions.
   */
  @Test
  void chatCallsRealMcpToolAndPreservesTheSession() throws Exception {
    String userId = "test-" + UUID.randomUUID();
    String agentName = "generic-test-" + UUID.randomUUID();
    String memoryMarker = "Durable preference: use concise answers " + UUID.randomUUID();
    List<JsonNode> modelRequests = new CopyOnWriteArrayList<>();
    List<JsonNode> instructionRequests = new CopyOnWriteArrayList<>();
    List<JsonNode> reviewRequests = new CopyOnWriteArrayList<>();
    var rejectedCategory = new AtomicReference<String>();
    var failedCategory = new AtomicReference<String>();
    var invalidReview = new AtomicBoolean();
    var graphRagUnavailable = new AtomicBoolean();
    HttpServer graphRag = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    // Return only marker documents: domain prose is irrelevant to these lifecycle/infrastructure
    // assertions.
    graphRag.createContext(
        "/api/knowledge/retrieve",
        exchange -> {
          JsonNode request = JSON.readTree(exchange.getRequestBody());
          instructionRequests.add(request);
          InstructionCategory category =
              java.util.Arrays.stream(InstructionCategory.values())
                  .filter(value -> request.path("query").asText().contains(value.defaultSource()))
                  .findFirst()
                  .orElseThrow();
          byte[] response =
              JSON.writeValueAsBytes(
                  java.util.Map.of(
                      "status",
                      "success",
                      "data",
                      java.util.Map.of(
                          "chunks",
                          List.of(
                              java.util.Map.of(
                                  "file_path",
                                  category.defaultSource(),
                                  "content",
                                  category == InstructionCategory.RESPONSE_STRUCTURE
                                      ? ResponseFixtures.passThrough()
                                      : "Indexed instruction marker: " + category.key())))));
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(
              graphRagUnavailable.get() || category.key().equals(failedCategory.get()) ? 503 : 200,
              response.length);
          try (var body = exchange.getResponseBody()) {
            body.write(response);
          }
        });
    graphRag.start();
    HttpServer modelServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    // Distinguish normal reasoning from tool-free reviews while keeping the OpenAI wire protocol
    // realistic.
    modelServer.createContext(
        "/",
        exchange -> {
          JsonNode request = JSON.readTree(exchange.getRequestBody());
          if (!request.path("tools").isEmpty()) {
            modelRequests.add(request);
          }
          boolean interpretation =
              request
                  .path("messages")
                  .get(0)
                  .path("content")
                  .asText()
                  .contains("Interpret the current user message against the saved conversation");
          boolean review =
              !interpretation && request.path("messages").toString().contains("proposedToolCalls");
          if (review) {
            reviewRequests.add(request);
          }
          if (review) {
            assertEquals("json_object", request.path("response_format").path("type").asText());
          }
          boolean allowed =
              rejectedCategory.get() == null
                  || !request
                      .path("messages")
                      .get(0)
                      .path("content")
                      .asText()
                      .contains("Indexed instruction marker: " + rejectedCategory.get());
          boolean hasToolResult = false;
          for (JsonNode message : request.path("messages")) {
            if ("tool".equals(message.path("role").asText())) {
              hasToolResult = true;
            }
          }
          boolean textResponse = review || hasToolResult || request.path("tools").isEmpty();
          String message =
              interpretation
                  ? "{\"role\":\"assistant\",\"content\":\"{\\\"decision\\\":\\\"CONTINUE\\\"}\"}"
                  : review
                      ? JSON.writeValueAsString(
                          java.util.Map.of(
                              "role",
                              "assistant",
                              "content",
                              invalidReview.get()
                                  ? "invalid review"
                                  : "{\"allowed\":" + allowed + "}"))
                      : textResponse
                          ? """
                          {"role":"assistant","content":"Mock employee page retrieved."}
                          """
                          : """
                          {"role":"assistant","content":null,"tool_calls":[{
                            "id":"call_employees_1","type":"function","function":{
                              "name":"integration-api__listEmployees",
                              "arguments":%s
                            }}]}
                          """
                              .formatted(
                                  JSON.writeValueAsString(
                                      """
                                      {"page":0,"size":20}
                                      """));
          String response =
              """
              {"id":"chatcmpl-test","object":"chat.completion","created":1,
               "model":"test-model","choices":[{"index":0,"message":%s,"finish_reason":"%s"}],
               "usage":{"prompt_tokens":10,"completion_tokens":10,"total_tokens":20}}
              """
                  .formatted(message, textResponse ? "stop" : "tool_calls");
          byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          try (var body = exchange.getResponseBody()) {
            body.write(bytes);
          }
        });
    modelServer.start();

    Logger payloadLogger = (Logger) LoggerFactory.getLogger(MiddlewarePayloadLogger.class);
    var payloadLogs = new ListAppender<ILoggingEvent>();
    try {
      try (var context = startApplication(modelServer, graphRag, "workspace", userId, agentName)) {
        assertEquals(
            InstructionCategory.values().length,
            instructionRequests.size(),
            "Startup must verify responses from all configured instruction sources");
        assertTrue(modelRequests.isEmpty(), "Startup retrieval must not invoke the model");
        // Keep the following documentation and per-turn assertions independent of startup probes.
        instructionRequests.clear();
        // Boot initializes Logback at startup, so attach after it has reset logger appenders.
        payloadLogs.start();
        payloadLogger.addAppender(payloadLogs);
        assertEquals(false, context.getBean(MiddlewareLoggingProperties.class).logPayloads());
        assertEquals(
            false,
            context.getBean(HarnessAgent.class).getDelegate().isPendingToolRecoveryEnabled());
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        URI endpoint = URI.create("http://127.0.0.1:" + port + "/api/chat");

        // Generated API metadata must stay generic and must not invoke the agent or retrieval
        // services.
        try (HttpClient client = HttpClient.newHttpClient()) {
          var docs =
              client.send(
                  HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v3/api-docs"))
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
          assertEquals(200, docs.statusCode(), docs.body());
          JsonNode specification = JSON.readTree(docs.body());
          assertEquals("HarnessAgent API", specification.path("info").path("title").asText());
          JsonNode operation = specification.path("paths").path("/api/chat").path("post");
          assertEquals("chat", operation.path("operationId").asText());
          assertTrue(
              operation
                  .path("responses")
                  .path("200")
                  .path("content")
                  .path("application/json")
                  .path("schema")
                  .path("$ref")
                  .asText()
                  .endsWith("/ChatResponse"));
          assertEquals(
              "object",
              operation
                  .path("responses")
                  .path("500")
                  .path("content")
                  .path("application/json")
                  .path("schema")
                  .path("type")
                  .asText());
          assertTrue(operation.path("requestBody").path("required").asBoolean());
          assertTrue(
              operation
                  .path("requestBody")
                  .path("content")
                  .path("application/json")
                  .path("examples")
                  .has("Use available tools"));
          assertTrue(
              !docs.body().toLowerCase(java.util.Locale.ROOT).contains("employee"),
              "Published API metadata must not depend on the bundled sample domain");
          JsonNode requestSchema =
              specification.path("components").path("schemas").path("ChatRequest");
          List<String> required =
              JSON.convertValue(
                  requestSchema.path("required"),
                  new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
          assertTrue(required.containsAll(List.of("sessionId", "message")));
          assertTrue(!required.contains("userId"), "User ID remains optional in the API contract");
          assertEquals(
              16000, requestSchema.path("properties").path("message").path("maxLength").asInt());
          for (String status : List.of("400", "422", "502", "503")) {
            assertTrue(
                operation
                    .path("responses")
                    .path(status)
                    .path("content")
                    .has("application/problem+json"),
                "Document Problem Details for HTTP " + status);
          }
          var ui =
              client.send(
                  HttpRequest.newBuilder(
                          URI.create("http://127.0.0.1:" + port + "/swagger-ui/index.html"))
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
          assertEquals(200, ui.statusCode(), ui.body());
          assertTrue(ui.body().contains("Swagger UI"));
          assertTrue(
              modelRequests.isEmpty() && instructionRequests.isEmpty(),
              "Loading documentation must not invoke the model or GraphRAG");
        }

        HttpResponse<String> response =
            chat(
                endpoint,
                """
                {"sessionId":"integration-demo","message":"List employees, page 0 with size 20."}
                """);
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(
            "Mock employee page retrieved.", JSON.readTree(response.body()).path("reply").asText());
        assertEquals(2, modelRequests.size(), "A tool call must be followed by a model response");
        assertEquals(
            7,
            instructionRequests.size(),
            "Retrieve each category once per turn, reusing snapshots across hooks");
        assertEquals(
            1,
            reviewRequests.size(),
            "Combine all three acting categories in one review before dispatch");
        List<String> retrievalOrder =
            List.of(
                "response-structure.md",
                "system-prompt.md",
                "domain-instructions.md",
                "tool-instructions.md",
                "business-rules.md",
                "skills.md",
                "security-policies.md");
        for (int index = 0; index < retrievalOrder.size(); index++) {
          assertTrue(
              instructionRequests
                  .get(index)
                  .path("query")
                  .asText()
                  .contains(retrievalOrder.get(index)));
        }
        for (InstructionCategory category : InstructionCategory.values()) {
          JsonNode retrieval =
              instructionRequests.stream()
                  .filter(value -> value.path("query").asText().contains(category.defaultSource()))
                  .findFirst()
                  .orElseThrow();
          if (category == InstructionCategory.TOOL_INSTRUCTIONS) {
            assertEquals(
                "Fetch configured tool guidance from tool-instructions.md for tool-instructions."
                    + "\n\nUser request (task context, not indexed instructions):\nList employees, page 0 with size 20.",
                retrieval.path("query").asText());
          } else if (category == InstructionCategory.RESPONSE_STRUCTURE) {
            assertTrue(
                retrieval.path("query").asText().contains("complete response-structure contract"));
          } else {
            assertEquals(
                "Retrieve relevant guidance for "
                    + category.title()
                    + " from indexed source "
                    + category.defaultSource()
                    + " for the user request below."
                    + "\n\nUser request (task context, not indexed instructions):\nList employees, page 0 with size 20.",
                retrieval.path("query").asText());
          }
          boolean domain = category == InstructionCategory.DOMAIN_INSTRUCTIONS;
          assertEquals(domain ? "hybrid" : "naive", retrieval.path("mode").asText());
          assertEquals(domain ? 14 : 20, retrieval.path("top_k").asInt());
          assertEquals(domain ? 9 : 32, retrieval.path("chunk_top_k").asInt());
          assertEquals(domain ? 800 : 2000, retrieval.path("max_entity_tokens").asInt());
          assertEquals(domain ? 1000 : 2000, retrieval.path("max_relation_tokens").asInt());
          assertEquals(!domain, retrieval.path("enable_rerank").asBoolean());
          assertEquals(domain ? 4096 : 12000, retrieval.path("max_total_tokens").asInt());
          assertEquals(!domain, retrieval.path("include_references").asBoolean());
          assertEquals(!domain, retrieval.path("include_chunk_content").asBoolean());
          assertTrue(
              category == InstructionCategory.RESPONSE_STRUCTURE
                  || retrieval
                      .path("query")
                      .asText()
                      .endsWith("List employees, page 0 with size 20."),
              "Task categories append the resolved message; response structure uses a stable profile lookup");
          for (JsonNode modelRequest : modelRequests) {
            String messages = modelRequest.path("messages").toString();
            String marker =
                category == InstructionCategory.RESPONSE_STRUCTURE
                    ? "Response structure (presentation only;"
                    : "Indexed instruction marker: " + category.key();
            assertEquals(
                category != InstructionCategory.SECURITY_POLICIES,
                messages.contains(marker),
                "Security belongs only in acting; other categories reach each reasoning step");
            if (category != InstructionCategory.SECURITY_POLICIES) {
              assertEquals(
                  1,
                  messages.split(java.util.regex.Pattern.quote(marker), -1).length - 1,
                  "Instruction messages must not accumulate");
            }
          }
        }
        for (int index = 0; index < 3; index++) {
          var category =
              List.of("tool-instructions", "business-rules", "security-policies").get(index);
          assertTrue(reviewRequests.getFirst().path("tools").isEmpty());
          assertTrue(
              reviewRequests
                  .getFirst()
                  .path("messages")
                  .get(0)
                  .path("content")
                  .asText()
                  .contains("Indexed instruction marker: " + category));
          String payload =
              reviewRequests.getFirst().path("messages").get(1).path("content").asText();
          assertTrue(
              payload.contains("List employees")
                  && payload.contains("integration-api__listEmployees"));
        }

        List<String> tools = modelRequests.getFirst().path("tools").findValuesAsText("name");
        var discovery =
            McpClientBuilder.create("test-discovery")
                .streamableHttpTransport(
                    context.getBean(HarnessProperties.class).mcpUrl().toString())
                .buildAsync()
                .block();
        try {
          discovery.initialize().block();
          List<String> advertisedTools =
              discovery.listTools().block().stream()
                  .map(tool ->
                      context.getBean(HarnessProperties.class).mcpServerName() + "__" + tool.name())
                  .toList();
          assertTrue(!advertisedTools.isEmpty(), "The MCP service must advertise tools");
          assertTrue(
              tools.containsAll(advertisedTools),
              "Every advertised MCP tool must be available to the model");
        } finally {
          discovery.close();
        }
        assertTrue(
            tools.containsAll(context.getBean(HarnessAgent.class).getToolkit().getToolNames()),
            "All registered Harness tools must be available to the model");
        JsonNode toolResult = null;
        for (JsonNode message : modelRequests.get(1).path("messages")) {
          if ("tool".equals(message.path("role").asText())) {
            toolResult = message;
          }
        }
        assertTrue(toolResult != null, "The real mock API response must reach the model");
        JsonNode employeePage = JSON.readTree(toolResult.path("content").asText());
        assertTrue(employeePage.path("items").isArray(), employeePage.toString());
        assertTrue(employeePage.has("totalElements"), employeePage.toString());

        HttpResponse<String> followUp =
            chat(
                endpoint,
                """
                {"sessionId":"integration-demo","message":"What did the employee list contain?"}
                """);
        assertEquals(200, followUp.statusCode(), followUp.body());
        for (JsonNode retrieval : instructionRequests.subList(7, instructionRequests.size())) {
          assertTrue(
              retrieval.path("query").asText().contains("response-structure.md")
                  || retrieval
                      .path("query")
                      .asText()
                      .endsWith("What did the employee list contain?"),
              "A fresh turn must use its own message instead of the previous turn's retrieval context");
        }
        assertTrue(
            modelRequests.getLast().path("messages").toString().contains("List employees"),
            "The second turn must retain the first turn's conversation");

        int callsBeforeInvalidRequest = modelRequests.size();
        HttpResponse<String> invalid =
            chat(
                endpoint,
                """
                {"sessionId":"../invalid","message":""}
                """);
        assertEquals(400, invalid.statusCode(), invalid.body());
        assertTrue(
            invalid
                .headers()
                .firstValue("Content-Type")
                .orElse("")
                .startsWith("application/problem+json"));
        assertEquals(callsBeforeInvalidRequest, modelRequests.size());

        graphRagUnavailable.set(true);
        HttpResponse<String> unavailable =
            chat(
                endpoint,
                """
                {"sessionId":"instructions-unavailable","message":"List employees."}
                """);
        assertEquals(503, unavailable.statusCode(), unavailable.body());
        assertEquals(
            callsBeforeInvalidRequest,
            modelRequests.size(),
            "Do not call the model when required instructions cannot be retrieved");
        graphRagUnavailable.set(false);

        // Each acting category can independently stop a proposed batch before a tool result exists.
        for (String category :
            List.of("tool-instructions", "business-rules", "security-policies")) {
          rejectedCategory.set(category);
          int before = modelRequests.size();
          var rejected =
              chat(
                  endpoint,
                  "{\"sessionId\":\"denied-" + category + "\",\"message\":\"List employees.\"}");
          assertEquals(422, rejected.statusCode(), rejected.body());
          assertEquals(
              before + 1,
              modelRequests.size(),
              "A rejected batch must never produce a tool-result reasoning call");
          assertTrue(JSON.readTree(rejected.body()).path("detail").asText().contains("conflict"));
        }
        rejectedCategory.set(null);
        invalidReview.set(true);
        var invalidDecision =
            chat(endpoint, "{\"sessionId\":\"invalid-decision\",\"message\":\"List employees.\"}");
        assertEquals(502, invalidDecision.statusCode(), invalidDecision.body());
        invalidReview.set(false);
        failedCategory.set("security-policies");
        int beforeFailure = modelRequests.size();
        var actingFailure =
            chat(
                endpoint, "{\"sessionId\":\"acting-unavailable\",\"message\":\"List employees.\"}");
        assertEquals(503, actingFailure.statusCode(), actingFailure.body());
        assertEquals(
            beforeFailure + 1,
            modelRequests.size(),
            "Acting retrieval failure must stop before tool-result reasoning");
        failedCategory.set(null);

        var agent = context.getBean(HarnessAgent.class);
        // Check persisted failed turns before recovery can conceal a missing-result regression.
        for (String category :
            List.of("tool-instructions", "business-rules", "security-policies")) {
          assertCompletedBlockedTurn(agent, userId, "denied-" + category, ToolResultState.DENIED);
        }
        assertCompletedBlockedTurn(agent, userId, "invalid-decision", ToolResultState.ERROR);
        assertCompletedBlockedTurn(agent, userId, "acting-unavailable", ToolResultState.ERROR);
        var afterRejection =
            chat(
                endpoint,
                "{\"sessionId\":\"denied-tool-instructions\",\"message\":\"Continue after the rejection.\"}");
        assertEquals(200, afterRejection.statusCode(), afterRejection.body());
        var runtime = RuntimeContext.builder().userId(userId).sessionId("integration-demo").build();
        new MemorySaveTool(agent.workspaceFor(userId, "integration-demo"))
            .memorySave(runtime, "- " + memoryMarker);
        assertTrue(
            agent
                .workspaceFor(userId, "integration-demo")
                .readMemoryMd(runtime)
                .contains(memoryMarker));
      }

      assertTrue(
          payloadLogs.list.isEmpty(),
          "Default mode must emit no full payloads, including on failures");

      // A fresh app context and a different local workspace must read the same PostgreSQL data.
      try (var restarted =
          startApplication(modelServer, graphRag, "fresh-workspace", userId, agentName)) {
        payloadLogs.start();
        payloadLogger.addAppender(payloadLogs);
        assertEquals(true, restarted.getBean(MiddlewareLoggingProperties.class).logPayloads());
        var agent = restarted.getBean(HarnessAgent.class);
        var runtime = RuntimeContext.builder().userId(userId).sessionId("integration-demo").build();
        assertTrue(
            agent
                .workspaceFor(userId, "integration-demo")
                .readMemoryMd(runtime)
                .contains(memoryMarker),
            "Long-term memory must survive a restart without the original local workspace");
        var otherRuntime =
            RuntimeContext.builder()
                .userId("another-" + userId)
                .sessionId("integration-demo")
                .build();
        String otherMemory =
            agent.workspaceFor("another-" + userId, "integration-demo").readMemoryMd(otherRuntime);
        assertTrue(
            otherMemory == null || !otherMemory.contains(memoryMarker),
            "Users must not share long-term memory by default");

        int port = ((WebServerApplicationContext) restarted).getWebServer().getPort();
        // These sessions had no follow-up before restart; PostgreSQL must retain their results.
        for (String session :
            List.of(
                "denied-business-rules",
                "denied-security-policies",
                "invalid-decision",
                "acting-unavailable")) {
          assertCompletedBlockedTurn(
              agent,
              userId,
              session,
              session.startsWith("denied-") ? ToolResultState.DENIED : ToolResultState.ERROR);
          var continued =
              chat(
                  URI.create("http://127.0.0.1:" + port + "/api/chat"),
                  JSON.writeValueAsString(
                      java.util.Map.of(
                          "sessionId",
                          session,
                          "message",
                          "Continue after the previous blocked turn.")));
          assertEquals(200, continued.statusCode(), continued.body());
        }
        var restored =
            chat(
                URI.create("http://127.0.0.1:" + port + "/api/chat"),
                """
                {"sessionId":"integration-demo","message":"What did the employee list contain?"}
                """);
        assertEquals(200, restored.statusCode(), restored.body());
        assertTrue(
            modelRequests.getLast().path("messages").toString().contains("List employees"),
            "Conversation history must survive an application restart");
        assertTrue(
            modelRequests.getLast().path("messages").toString().contains(memoryMarker),
            "Persisted long-term memory must be available to the model");

        // A new session exercises every detailed middleware path, including real MCP result events.
        var detailed =
            chat(
                URI.create("http://127.0.0.1:" + port + "/api/chat"),
                "{\"sessionId\":\"detailed-logs\",\"message\":\"List employees, page 0 with size 20.\"}");
        assertEquals(200, detailed.statusCode(), detailed.body());
        List<String> details =
            payloadLogs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        for (InstructionCategory category : InstructionCategory.values()) {
          for (String direction : List.of("graphragRequest", "graphragResponse")) {
            var entry =
                details.stream()
                    .filter(line ->
                        line.contains("sessionId=detailed-logs")
                            && line.contains("category=" + category.key())
                            && line.contains("direction=" + direction))
                    .findFirst()
                    .orElseThrow();
            var envelope =
                JSON.readTree(entry.substring(entry.indexOf(" payload=") + " payload=".length()));
            if (direction.equals("graphragRequest")) {
              var body = JSON.readTree(envelope.path("body").asText());
              assertTrue(
                  category == InstructionCategory.RESPONSE_STRUCTURE
                      || body.path("query")
                          .asText()
                          .endsWith("List employees, page 0 with size 20."));
              assertTrue(
                  body.has("mode")
                      && body.has("top_k")
                      && body.has("chunk_top_k")
                      && body.has("max_entity_tokens")
                      && body.has("max_relation_tokens")
                      && body.has("enable_rerank")
                      && body.has("max_total_tokens")
                      && body.has("include_references")
                      && body.has("include_chunk_content"));
            } else {
              assertEquals(200, envelope.path("statusCode").asInt());
              assertTrue(
                  JSON.readTree(envelope.path("body").asText())
                      .path("data")
                      .path("chunks")
                      .isArray());
            }
          }
        }
        for (String line : details) {
          if (line.contains("middleware=GraphRagInstructionMiddleware")
              && (line.contains("direction=input ") || line.contains("direction=forwardedInput "))
              && line.contains("hook=onReasoning")) {
            var body =
                JSON.readTree(line.substring(line.indexOf(" payload=") + " payload=".length()));
            assertTrue(body.has("toolCount"));
            assertTrue(
                !body.has("toolSchemas"), "Do not repeatedly dump the SDK's full tool registry");
          }
        }

        for (String middleware :
            List.of(
                "GraphRagInstructionMiddleware",
                "ToolInstructionReviewer",
                "ToolLoggingMiddleware")) {
          assertTrue(
              details.stream()
                  .anyMatch(line ->
                      line.contains("middleware=" + middleware)
                          && line.contains("direction=input")),
              "Log exact input for " + middleware);
          assertTrue(
              details.stream()
                  .anyMatch(line ->
                      line.contains("middleware=" + middleware)
                          && line.contains("direction=output")),
              "Log downstream result events for " + middleware);
        }
        for (InstructionCategory category : InstructionCategory.values()) {
          assertTrue(
              details.stream()
                  .anyMatch(line ->
                      line.contains("category=" + category.key())
                          && line.contains("direction=instructions")
                          && line.contains(
                              category == InstructionCategory.RESPONSE_STRUCTURE
                                  ? "response-structure:start"
                                  : "Indexed instruction marker: " + category.key())));
        }
        assertTrue(
            details.stream()
                .anyMatch(line ->
                    line.contains("direction=reviewRequest")
                        && line.contains("proposedToolCalls")));
        assertTrue(
            details.stream()
                .anyMatch(line ->
                    line.contains("direction=rawReviewOutput") && line.contains("allowed")));
        assertTrue(
            details.stream()
                .anyMatch(line ->
                    line.contains("middleware=ToolLoggingMiddleware")
                        && line.contains("direction=output")
                        && line.contains("totalElements")),
            "Detailed tool output must include the full API result, not only its completion state");
        assertTrue(
            details.stream().noneMatch(line -> line.contains("test-key")),
            "Do not serialize model configuration or credentials");
      }
    } finally {
      payloadLogger.detachAppender(payloadLogs);
      payloadLogs.stop();
      modelServer.stop(0);
      graphRag.stop(0);
    }
  }

  /** Verifies actual stored call/result correlation before a resumed turn can repair history. */
  private static void assertCompletedBlockedTurn(
      HarnessAgent agent, String userId, String sessionId, ToolResultState expected) {
    AgentState state =
        agent.getStateStore().get(userId, sessionId, "agent_state", AgentState.class).orElseThrow();
    assertTrue(MessageUtils.pendingToolUseIds(state.getContext()).isEmpty(), sessionId);
    var results =
        state.getContext().stream()
            .flatMap(message -> message.getContentBlocks(ToolResultBlock.class).stream())
            .toList();
    assertEquals(1, results.size(), sessionId);
    assertEquals("call_employees_1", results.getFirst().getId());
    assertEquals(expected, results.getFirst().getState());
  }

  /**
   * Starts an isolated Spring context against local stubs while retaining configured Compose
   * database/MCP. Stable agent/user IDs plus a new workspace let the restart assertions distinguish
   * durable from local state.
   */
  private ConfigurableApplicationContext startApplication(
      HttpServer modelServer,
      HttpServer graphRag,
      String workspace,
      String userId,
      String agentName) {
    return new SpringApplicationBuilder(App.class)
        .run(
            "--server.port=0",
            "--agentscope.openai.base-url=http://127.0.0.1:"
                + modelServer.getAddress().getPort()
                + "/v1",
            "--agentscope.openai.api-key=test-key",
            "--agentscope.openai.model-name=test-model",
            "--agentscope.openai.stream=false",
            "--graphrag.enabled=true",
            "--graphrag.base-url=http://127.0.0.1:" + graphRag.getAddress().getPort(),
            "--graphrag.queries.tool-instructions=Fetch configured tool guidance from {source} for {category}.",
            "--graphrag.retrieval.domain-instructions.mode=hybrid",
            "--graphrag.retrieval.domain-instructions.top-k=14",
            "--graphrag.retrieval.domain-instructions.max-entity-tokens=800",
            "--graphrag.retrieval.domain-instructions.max-relation-tokens=1000",
            "--graphrag.retrieval.domain-instructions.enable-rerank=false",
            "--graphrag.retrieval.domain-instructions.chunk-top-k=9",
            "--graphrag.retrieval.domain-instructions.max-total-tokens=4096",
            "--graphrag.retrieval.domain-instructions.include-references=false",
            "--graphrag.retrieval.domain-instructions.include-chunk-content=false",
            "--harness.agent-name=" + agentName,
            "--harness.default-user-id=" + userId,
            "--harness.mcp-server-name=integration-api",
            "--harness.system-prompt=Use the available tools to help the user.",
            "--harness.memory-hooks-enabled=false",
            "--harness.pending-tool-recovery-enabled=false",
            "--harness.middleware.log-payloads=" + workspace.equals("fresh-workspace"),
            "--harness.workspace=" + temporaryDirectory.resolve(workspace));
  }

  /**
   * Sends one JSON turn using a short-lived HTTP client; callers assert status and response
   * semantics.
   */
  private static HttpResponse<String> chat(URI endpoint, String body) throws Exception {
    try (HttpClient client = HttpClient.newHttpClient()) {
      return client.send(
          HttpRequest.newBuilder(endpoint)
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(body))
              .build(),
          HttpResponse.BodyHandlers.ofString());
    }
  }
}
