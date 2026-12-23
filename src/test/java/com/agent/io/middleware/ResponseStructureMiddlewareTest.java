package com.agent.io.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.io.diagnostics.AgentDiagnostics;
import com.agent.io.instructions.GraphRagInstructionClient;
import com.agent.io.instructions.GraphRagProperties;
import com.agent.io.response.ResponseContractLoader;
import com.agent.io.response.ResponseFixtures;
import com.agent.io.response.ResponseStructureException;
import com.agent.io.response.ResponseStructureProperties;
import com.agent.io.response.ResponseViewStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.util.JsonUtils;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class ResponseStructureMiddlewareTest {
  private final AtomicReference<String> document =
      new AtomicReference<>(ResponseFixtures.passThrough());
  private final AtomicReference<String> formatting = new AtomicReference<>();
  private final AtomicInteger formattingCalls = new AtomicInteger();
  private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
  private final InMemoryAgentStateStore store = new InMemoryAgentStateStore();
  private final ResponseViewStore views = new ResponseViewStore(store);
  private HttpServer server;
  private GraphRagInstructionClient client;
  private ResponseContractLoader loader;
  private final Model model =
      new Model() {
        public String getModelName() {
          return "formatter-test";
        }

        public Flux<ChatResponse> stream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
          formattingCalls.incrementAndGet();
          assertTrue(tools.isEmpty(), "Formatting cannot dispatch or replay tools");
          assertEquals(
              ResponseStructureMiddleware.FORMAT_PROMPT, messages.getFirst().getTextContent());
          if ("timeout".equals(formatting.get())) {
            return Flux.never();
          }
          String text = formatting.get();
          return Flux.just(
              ChatResponse.builder()
                  .content(List.of(TextBlock.builder().text(text).build()))
                  .build());
        }
      };

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/knowledge/retrieve",
        exchange -> {
          requests.add(new ObjectMapper().readTree(exchange.getRequestBody()));
          byte[] body =
              JsonUtils.getJsonCodec()
                  .toJson(
                      Map.of(
                          "status",
                          "success",
                          "data",
                          Map.of(
                              "chunks",
                              List.of(
                                  Map.of(
                                      "file_path",
                                      "response-structure.md",
                                      "content",
                                      document.get())))))
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          try (var output = exchange.getResponseBody()) {
            output.write(body);
          }
        });
    server.start();
    var graph =
        new GraphRagProperties(
            true,
            URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
            Duration.ofSeconds(3),
            "naive",
            20,
            32,
            2000,
            2000,
            12000,
            true,
            true,
            true,
            20000,
            Map.of("response-structure", "response-structure.md"),
            "Retrieve {title} from {source}.",
            Map.of(),
            "Review.",
            Map.of(
                "response-structure",
                new GraphRagProperties.RetrievalOptions(
                    "mix", 3, 2, 100, 200, 3000, false, true, true)));
    client = new GraphRagInstructionClient(graph);
    loader = new ResponseContractLoader(client, graph, ResponseStructureProperties.defaults());
  }

  @AfterEach
  void stop() {
    if (client != null) {
      client.close();
    }
    if (server != null) {
      server.stop(0);
    }
  }

  private ResponseStructureMiddleware middleware(Duration timeout) {
    return new ResponseStructureMiddleware(
        loader,
        model,
        new ResponseStructureProperties("default", "", "", timeout, 20000, false),
        views,
        new MiddlewarePayloadLogger(new MiddlewareLoggingProperties(false)),
        Duration.ofSeconds(5));
  }

  private RuntimeContext context() {
    return RuntimeContext.builder().userId("user-a").sessionId("session-a").build();
  }

  private AgentInput input() {
    return new AgentInput(List.of(new UserMessage("Yes")));
  }

  private Msg canonical() {
    return Msg.builder()
        .role(MsgRole.ASSISTANT)
        .textContent("Confirm deletion of REC-123?")
        .metadata(Map.of("keep", "metadata"))
        .build()
        .withGenerateReason(GenerateReason.TOOL_RETURN_DIRECT);
  }

  @Test
  void includesEveryRetrievalFieldInjectsGuidanceOnceAndPreservesMetadataAndMemory() {
    var context = context();
    var canonical = canonical();
    var middleware = middleware(Duration.ofSeconds(2));
    assertEquals(-525, middleware.order());
    var original =
        new ReasoningInput(
            List.of(new UserMessage("Yes")), List.of(), GenerateOptions.builder().build());
    var event = new AgentResultEvent(canonical);
    event.withMetadata(Map.of("trace", "preserve"));
    var actual =
        middleware
            .onAgent(
                null,
                context,
                input(),
                ignored -> {
                  for (int index = 0; index < 2; index++) {
                    middleware
                        .onReasoning(
                            null,
                            context,
                            original,
                            enriched -> {
                              assertEquals(2, enriched.messages().size());
                              assertTrue(
                                  enriched
                                      .messages()
                                      .getFirst()
                                      .getTextContent()
                                      .contains("Response structure"));
                              assertSame(original.options(), enriched.options());
                              return Flux.empty();
                            })
                        .blockLast();
                  }
                  return Flux.just(event);
                })
            .ofType(AgentResultEvent.class)
            .blockLast();
    assertEquals(canonical.getId(), actual.getResult().getId());
    assertEquals(canonical.getMetadata(), actual.getResult().getMetadata());
    assertEquals(canonical.getGenerateReason(), actual.getResult().getGenerateReason());
    assertEquals(event.getMetadata(), actual.getMetadata());
    assertEquals(1, original.messages().size());
    assertEquals(0, formattingCalls.get());
    assertEquals(1, requests.size());
    var request = requests.getFirst();
    assertEquals(10, request.size());
    assertEquals("mix", request.path("mode").asText());
    assertEquals(3, request.path("top_k").asInt());
    assertEquals(2, request.path("chunk_top_k").asInt());
    assertEquals(100, request.path("max_entity_tokens").asInt());
    assertEquals(200, request.path("max_relation_tokens").asInt());
    assertEquals(3000, request.path("max_total_tokens").asInt());
    assertFalse(request.path("enable_rerank").asBoolean());
    assertTrue(request.path("include_references").asBoolean());
    assertTrue(request.path("include_chunk_content").asBoolean());
    assertFalse(request.path("query").asText().endsWith("Yes"));
    assertEquals(
        canonical.getTextContent(), views.find(context, canonical.getId()).canonicalText());
    assertEquals(
        canonical.getTextContent(), views.find(context, canonical.getId()).deliveredText());
    assertEquals(
        null,
        views.find(
            RuntimeContext.builder().userId("other").sessionId("session-a").build(),
            canonical.getId()));
  }

  @Test
  void finalWrapperFormatsEarlyReturnWithoutReasoningAndNeverRerunsTheAction() {
    document.set(ResponseFixtures.document("default", "1", "markdown", List.of("Details"), null));
    var canonical = canonical();
    formatting.set("## Details\n\n" + canonical.getTextContent());
    var nextCalls = new AtomicInteger();
    var context = context();
    AgentDiagnostics.stopped(
        context, "confirmation", "CONFIRMATION_REQUIRED", "Approval required.", Map.of());
    var actual =
        middleware(Duration.ofSeconds(2))
            .onAgent(
                null,
                context,
                input(),
                ignored -> {
                  nextCalls.incrementAndGet();
                  return Flux.just(new AgentResultEvent(canonical));
                })
            .ofType(AgentResultEvent.class)
            .blockLast();
    assertEquals(formatting.get(), actual.getResult().getTextContent());
    assertEquals(1, nextCalls.get());
    assertEquals(1, formattingCalls.get());
    var saved = views.find(context, canonical.getId());
    assertEquals("needs_confirmation", saved.outcome());
    assertEquals(canonical.getTextContent(), saved.canonicalText());
    assertEquals(formatting.get(), saved.deliveredText());
    assertEquals(
        saved,
        JsonUtils.getJsonCodec()
            .fromJson(JsonUtils.getJsonCodec().toJson(saved), ResponseViewStore.View.class));
  }

  @Test
  void jsonFormattingMustValidateAndPreserveExactCanonicalQuestion() {
    document.set(
        ResponseFixtures.document("default", "1", "json", List.of(), ResponseFixtures.schema()));
    var canonical = canonical();
    formatting.set(
        JsonUtils.getJsonCodec()
            .toJson(Map.of("status", "needs_confirmation", "details", canonical.getTextContent())));
    var result =
        middleware(Duration.ofSeconds(2))
            .onAgent(
                null, context(), input(), ignored -> Flux.just(new AgentResultEvent(canonical)))
            .ofType(AgentResultEvent.class)
            .blockLast();
    assertEquals(formatting.get(), result.getResult().getTextContent());
    assertEquals(1, formattingCalls.get());
  }

  @Test
  void invalidContractFailsBeforeAnyDownstreamAction() {
    document.set("Partial contract");
    var calls = new AtomicInteger();
    var error =
        assertThrows(
            ResponseStructureException.class,
            () ->
                middleware(Duration.ofSeconds(2))
                    .onAgent(
                        null,
                        context(),
                        input(),
                        ignored -> {
                          calls.incrementAndGet();
                          return Flux.empty();
                        })
                    .blockLast());
    assertEquals("RESPONSE_CONTRACT_INCOMPLETE", error.code());
    assertFalse(error.postExecution());
    assertEquals(0, calls.get());
  }

  @Test
  void validJsonPassesWithoutAnotherModelCallAndContractChangesApplyNextTurn() {
    document.set(
        ResponseFixtures.document("default", "1", "json", List.of(), ResponseFixtures.schema()));
    Msg json =
        Msg.builder()
            .role(MsgRole.ASSISTANT)
            .textContent("{\"status\":\"completed\",\"details\":\"Done\"}")
            .build();
    var middleware = middleware(Duration.ofSeconds(2));
    assertEquals(
        json.getTextContent(),
        middleware
            .onAgent(null, context(), input(), ignored -> Flux.just(new AgentResultEvent(json)))
            .ofType(AgentResultEvent.class)
            .blockLast()
            .getResult()
            .getTextContent());
    assertEquals(0, formattingCalls.get());
    document.set(ResponseFixtures.document("default", "2", "markdown", List.of("Details"), null));
    var next = canonical();
    formatting.set("## Details\n\n" + next.getTextContent());
    var context = context();
    middleware
        .onAgent(null, context, input(), ignored -> Flux.just(new AgentResultEvent(next)))
        .blockLast();
    assertEquals("2", views.find(context, next.getId()).version());
    assertEquals(2, requests.size());
    assertEquals(1, formattingCalls.get());
  }

  @Test
  void preservesOtherEventsAndRecordsPartialToolOutcome() {
    var tool = new ToolResultEndEvent("agent", "c1", "update", ToolResultState.ERROR);
    var child = new AgentResultEvent(canonical());
    child.withMetadata(Map.of(AgentEvent.METADATA_TASK_ID, "child-task"));
    var canonical = canonical();
    var context = context();
    var events =
        middleware(Duration.ofSeconds(2))
            .onAgent(
                null,
                context,
                input(),
                ignored -> Flux.just(tool, child, new AgentResultEvent(canonical)))
            .collectList()
            .block();
    assertSame(tool, events.getFirst());
    assertSame(child, events.get(1));
    assertEquals("partial", views.find(context, canonical.getId()).outcome());
  }

  @Test
  void sessionGuardCoversTheWholeTurnAndReleasesOnCancellation() throws Exception {
    var middleware = middleware(Duration.ofSeconds(2));
    var entered = new CountDownLatch(1);
    var first =
        middleware
            .onAgent(
                null,
                context(),
                input(),
                ignored -> {
                  entered.countDown();
                  return Flux.never();
                })
            .subscribe();
    try {
      assertTrue(entered.await(3, TimeUnit.SECONDS));
      var error =
          assertThrows(
              org.springframework.web.server.ResponseStatusException.class,
              () ->
                  middleware
                      .onAgent(null, context(), input(), ignored -> Flux.empty())
                      .blockLast());
      assertEquals(409, error.getStatusCode().value());
    } finally {
      first.dispose();
    }
    middleware
        .onAgent(null, context(), input(), ignored -> Flux.just(new AgentResultEvent(canonical())))
        .blockLast();
    assertEquals(2, requests.size());
  }

  @Test
  void failedFormattingIsBoundedAndNeverReplaysDownstream() {
    document.set(ResponseFixtures.document("default", "1", "markdown", List.of("Details"), null));
    for (String output : List.of("Invalid", "## Details\n\nA different target", "timeout")) {
      formatting.set(output);
      int before = formattingCalls.get();
      var calls = new AtomicInteger();
      var error =
          assertThrows(
              ResponseStructureException.class,
              () ->
                  middleware(Duration.ofMillis(50))
                      .onAgent(
                          null,
                          context(),
                          input(),
                          ignored -> {
                            calls.incrementAndGet();
                            return Flux.just(new AgentResultEvent(canonical()));
                          })
                      .blockLast());
      assertTrue(error.postExecution());
      assertEquals(1, calls.get());
      assertEquals(before + 1, formattingCalls.get());
    }
  }

  @Test
  void executionExceptionsPassThroughWithoutFormatting() {
    var original = new IllegalStateException("Execution failed");
    assertSame(
        original,
        assertThrows(
            IllegalStateException.class,
            () ->
                middleware(Duration.ofSeconds(2))
                    .onAgent(null, context(), input(), ignored -> Flux.error(original))
                    .blockLast()));
    assertEquals(0, formattingCalls.get());
  }
}
