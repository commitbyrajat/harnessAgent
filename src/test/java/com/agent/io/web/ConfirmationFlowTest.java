package com.agent.io.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.agent.io.agent.HarnessProperties;
import com.agent.io.confirmation.ConfirmationService;
import com.agent.io.confirmation.ConfirmationService.Status;
import com.agent.io.confirmation.ConfirmationTool;
import com.agent.io.instructions.GraphRagInstructionClient;
import com.agent.io.instructions.GraphRagProperties;
import com.agent.io.instructions.InstructionCategory;
import com.agent.io.middleware.AgentDiagnosticsMiddleware;
import com.agent.io.middleware.ConfirmationMiddleware;
import com.agent.io.middleware.GraphRagInstructionMiddleware;
import com.agent.io.middleware.MiddlewareLoggingProperties;
import com.agent.io.middleware.MiddlewarePayloadLogger;
import com.agent.io.middleware.ResponseStructureMiddleware;
import com.agent.io.middleware.ToolInstructionReviewer;
import com.agent.io.response.ResponseContractLoader;
import com.agent.io.response.ResponseFixtures;
import com.agent.io.response.ResponseStructureProperties;
import com.agent.io.response.ResponseViewStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.HarnessAgent;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Real SDK turns, middleware and HTTP requests exercise approval without a model or database. */
class ConfirmationFlowTest {
  private static final String TASK = "Delete record REC-123.";
  private static final String QUESTION = "Confirm deletion of record REC-123?";
  private final InMemoryAgentStateStore store = new InMemoryAgentStateStore();
  private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
  private final List<List<Msg>> modelInputs = new CopyOnWriteArrayList<>();
  private final AtomicInteger rounds = new AtomicInteger();
  private final AtomicInteger executions = new AtomicInteger();
  private boolean mixedBatch;
  private final AtomicReference<String> responseContract =
      new AtomicReference<>(ResponseFixtures.passThrough());
  private GraphRagProperties graphProperties;
  private boolean proseQuestion;
  private boolean reasoningFailure;
  private Model model;
  private ReActAgent engine;
  private final AtomicReference<String> interpretation = new AtomicReference<>();
  private final AtomicReference<String> reviewDecision =
      new AtomicReference<>("{\"allowed\":true}");
  private final List<JsonNode> interpretationInputs = new CopyOnWriteArrayList<>();
  private HttpServer server;
  private GraphRagInstructionClient client;
  private ConfirmationService confirmations;
  private ChatController controller;
  private HarnessAgent harness;

  @BeforeEach
  void start() throws Exception {
    var json = new ObjectMapper();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/knowledge/retrieve",
        exchange -> {
          var request = json.readTree(exchange.getRequestBody());
          requests.add(request);
          var category =
              Arrays.stream(InstructionCategory.values())
                  .filter(value -> request.path("query").asText().contains(value.defaultSource()))
                  .findFirst()
                  .orElseThrow();
          byte[] body =
              json.writeValueAsBytes(
                  Map.of(
                      "status",
                      "success",
                      "data",
                      Map.of(
                          "chunks",
                          List.of(
                              Map.of(
                                  "file_path",
                                  category.defaultSource(),
                                  "content",
                                  category == InstructionCategory.RESPONSE_STRUCTURE
                                      ? responseContract.get()
                                      : "Applicable instructions")))));
          exchange.sendResponseHeaders(200, body.length);
          try (var output = exchange.getResponseBody()) {
            output.write(body);
          }
        });
    server.start();
    Map<String, String> sources = new LinkedHashMap<>();
    for (var category : InstructionCategory.values()) {
      sources.put(category.key(), category.defaultSource());
    }
    graphProperties =
        new GraphRagProperties(
            true,
            URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
            Duration.ofSeconds(3),
            "naive",
            20,
            10,
            2000,
            2000,
            12000,
            true,
            true,
            true,
            20000,
            sources,
            "Retrieve {title} from {source}.",
            Map.of(),
            "Return JSON allowed.",
            Map.of());
    client = new GraphRagInstructionClient(graphProperties);
    rebuild();
  }

  /** Rebuilds application services and the engine around persisted session state. */
  private void rebuild() {
    var toolkit = new Toolkit();
    toolkit.registerAgentTool(
        new AgentTool() {
          public String getName() {
            return "delete_record";
          }

          public String getDescription() {
            return "Delete the test record";
          }

          public Map<String, Object> getParameters() {
            return Map.of("type", "object", "properties", Map.of());
          }

          public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            executions.incrementAndGet();
            return Mono.just(ToolResultBlock.text("Deleted REC-123"));
          }
        });
    model =
        new Model() {
          public String getModelName() {
            return "confirmation-test";
          }

          public Flux<ChatResponse> stream(
              List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            modelInputs.add(List.copyOf(messages));
            if (messages
                .getFirst()
                .getTextContent()
                .equals(ResponseStructureMiddleware.FORMAT_PROMPT)) {
              var data =
                  JsonUtils.getJsonCodec()
                      .fromJson(messages.getLast().getTextContent(), JsonNode.class);
              return Flux.just(
                  ChatResponse.builder()
                      .content(
                          List.of(
                              TextBlock.builder()
                                  .text("## Details\n\n" + data.path("canonicalAnswer").asText())
                                  .build()))
                      .build());
            }
            if (messages.getFirst().getTextContent().equals(ConfirmationService.INTERPRET_PROMPT)) {
              JsonNode data =
                  JsonUtils.getJsonCodec()
                      .fromJson(messages.getLast().getTextContent(), JsonNode.class);
              interpretationInputs.add(data);
              String answer = interpretation.get();
              if (answer == null) {
                String status = data.path("confirmation").path("status").asText();
                String decision =
                    data.path("currentUserMessage").asText().equals(TASK)
                        ? "CONTINUE"
                        : (!status.isEmpty() && !status.equals("PENDING")
                                || data.path("previousAssistantMessage").asText().isBlank()
                                    && status.isEmpty())
                            ? "ORPHAN_REPLY"
                            : "APPROVE";
                answer = "{\"decision\":\"" + decision + "\"}";
              }
              return Flux.just(
                  ChatResponse.builder()
                      .content(List.of(TextBlock.builder().text(answer).build()))
                      .build());
            }
            if (tools.isEmpty()) {
              return Flux.just(
                  ChatResponse.builder()
                      .content(List.of(TextBlock.builder().text(reviewDecision.get()).build()))
                      .build());
            }
            if (reasoningFailure) {
              return Flux.error(new IllegalStateException("Failure after approval"));
            }
            var content =
                switch (rounds.getAndIncrement()) {
                  case 0 ->
                      proseQuestion
                          ? List.of(TextBlock.builder().text(QUESTION).build())
                          : mixedBatch
                              ? List.of(confirmationCall(), deleteCall())
                              : List.of(confirmationCall());
                  case 1 -> List.of(deleteCall());
                  default -> List.of(TextBlock.builder().text("Operation completed").build());
                };
            return Flux.just(ChatResponse.builder().content(new ArrayList<>(content)).build());
          }
        };
    confirmations = new ConfirmationService(store, model);
    toolkit.registerAgentTool(new ConfirmationTool(confirmations));
    var payloads = new MiddlewarePayloadLogger(new MiddlewareLoggingProperties(false));
    var reviewer = new ToolInstructionReviewer(model, "Return JSON allowed.", payloads);
    var builder =
        ReActAgent.builder()
            .name("confirmation-test")
            .sysPrompt(ConfirmationTool.PROMPT)
            .model(model)
            .toolkit(toolkit)
            .stateStore(store)
            .permissionContext(PermissionContextState.builder().mode(PermissionMode.BYPASS).build())
            .middleware(new AgentDiagnosticsMiddleware())
            .middleware(new ConfirmationMiddleware(confirmations))
            .middleware(reviewer);
    for (var category : InstructionCategory.values()) {
      if (category == InstructionCategory.RESPONSE_STRUCTURE) {
        builder.middleware(
            new ResponseStructureMiddleware(
                new ResponseContractLoader(
                    client, graphProperties, ResponseStructureProperties.defaults()),
                model,
                ResponseStructureProperties.defaults(),
                new ResponseViewStore(store),
                payloads,
                Duration.ofSeconds(5)));
      } else {
        builder.middleware(new GraphRagInstructionMiddleware(category, client, reviewer, payloads));
      }
    }
    engine = builder.build();
    harness = mock(HarnessAgent.class);
    when(harness.call(any(Msg.class), any(RuntimeContext.class)))
        .thenAnswer(call ->
            engine.call(
                List.of(call.getArgument(0, Msg.class)),
                call.getArgument(1, RuntimeContext.class)));
    var properties = mock(HarnessProperties.class);
    when(properties.defaultUserId()).thenReturn("user-a");
    when(properties.callTimeout()).thenReturn(Duration.ofSeconds(5));
    controller = new ChatController(harness, properties);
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

  @Test
  void formattedConfirmationPreservesCanonicalMemoryAndLaterApproval() {
    responseContract.set(
        ResponseFixtures.document("default", "1", "markdown", List.of("Details"), null));
    var first = chat(TASK);
    assertEquals("## Details\n\n" + QUESTION, first.reply());
    var saved = store.get("user-a", "session-a", "agent_state", AgentState.class).orElseThrow();
    assertEquals(QUESTION, saved.getContext().getLast().getTextContent());
    var view =
        new ResponseViewStore(store)
            .find(context("user-a", "session-a"), saved.getContext().getLast().getId());
    assertEquals(first.reply(), view.deliveredText());
    rebuild();
    assertEquals("## Details\n\nOperation completed", chat("Yes").reply());
    assertEquals(1, executions.get());
    assertEquals(
        QUESTION, interpretationInputs.getLast().path("previousAssistantMessage").asText());
    assertEquals(
        first.reply(),
        interpretationInputs.getLast().path("previousDeliveredAssistantMessage").asText());
    assertEquals(Status.COMPLETED, confirmations.current(context("user-a", "session-a")).status());
    assertTrue(chat("Yes").reply().contains("no pending confirmation"));
    assertEquals(1, executions.get());
  }

  @Test
  void formatsCancellationAfterConfirmationShortCircuitWithoutRunningTools() {
    responseContract.set(
        ResponseFixtures.document("default", "1", "markdown", List.of("Details"), null));
    chat(TASK);
    interpretation.set("{\"decision\":\"REJECT\"}");
    var reply = chat("No").reply();
    assertEquals("## Details\n\nCancelled. The pending operation was not executed.", reply);
    assertEquals(0, executions.get());
    assertEquals(Status.CANCELLED, confirmations.current(context("user-a", "session-a")).status());
  }

  @Test
  void approvalIsInterpretedByLlmAndResolvedBeforeEveryHttpQuery() {
    assertEquals(QUESTION, chat(TASK).reply());
    assertEquals(0, executions.get());
    assertEquals(1, rounds.get(), "Return-direct must stop reasoning after asking for approval");
    rebuild();
    int before = requests.size();
    assertEquals("Operation completed", chat("Yes, go ahead").reply());
    assertEquals(1, executions.get());
    var resumed = requests.subList(before, requests.size());
    assertEquals(7, resumed.size());
    for (var request : resumed) {
      assertEquals(10, request.size());
      assertEquals(2000, request.path("max_entity_tokens").asInt());
      assertEquals(2000, request.path("max_relation_tokens").asInt());
      assertTrue(request.path("enable_rerank").asBoolean());
      String query = request.path("query").asText();
      if (query.contains("response-structure.md")) {
        continue;
      }
      assertTrue(query.contains(TASK));
      assertTrue(query.contains(QUESTION));
      assertTrue(query.endsWith("User response:\nYes, go ahead"));
    }
    JsonNode interpretationInput = interpretationInputs.getLast();
    assertEquals(TASK, interpretationInput.path("confirmation").path("originalRequest").asText());
    assertEquals(QUESTION, interpretationInput.path("confirmation").path("question").asText());
    assertEquals("Yes, go ahead", interpretationInput.path("currentUserMessage").asText());
    assertTrue(
        modelInputs.stream()
            .anyMatch(input ->
                input.stream()
                    .anyMatch(message ->
                        message.getTextContent().contains("proposedToolCalls")
                            && message.getTextContent().contains("User response"))));
    assertEquals(Status.COMPLETED, confirmations.current(context("user-a", "session-a")).status());
    assertTrue(chat("Yes").reply().contains("no pending confirmation"));
    assertEquals(1, executions.get(), "Repeated approval must not replay the operation");
  }

  /** User approval supplies intent but a negative policy review still blocks execution. */
  @Test
  void approvedTaskCanStillBeRejectedWithItsResolvedContextPresent() throws Exception {
    chat(TASK);
    reviewDecision.set(
        "{\"allowed\":false,\"reason\":\"Business rules prohibit this proposed operation.\"}");
    assertThrows(com.agent.io.instructions.InstructionReviewException.class, () -> chat("Yes"));
    assertEquals(0, executions.get());
    var review =
        modelInputs.stream()
            .filter(messages -> messages.getLast().getTextContent().contains("proposedToolCalls"))
            .reduce((first, second) -> second)
            .orElseThrow();
    var data = new ObjectMapper().readTree(review.getLast().getTextContent());
    assertTrue(data.path("taskContext").asText().contains(TASK));
    assertTrue(data.path("taskContext").asText().contains(QUESTION));
    assertTrue(data.path("taskContext").asText().endsWith("User response:\nYes"));
  }

  @Test
  void proseConfirmationIsRecoveredFromConversationWithoutControllerOrQuestionTool() {
    proseQuestion = true;
    var firstContext = context("user-a", "session-a");
    assertEquals(
        QUESTION,
        engine.call(List.of(new UserMessage(TASK)), firstContext).block().getTextContent());
    assertNull(confirmations.current(firstContext));
    rebuild();
    int before = requests.size();
    var followUp = context("user-a", "session-a");
    engine.call(List.of(new UserMessage("Please proceed")), followUp).block();
    var interpreted = interpretationInputs.getLast();
    assertEquals(TASK, interpreted.path("previousUserMessage").asText());
    assertEquals(QUESTION, interpreted.path("previousAssistantMessage").asText());
    assertEquals(1, executions.get());
    assertEquals(7, requests.size() - before);
    assertTrue(requests.get(before + 1).path("query").asText().contains(QUESTION));
  }

  @Test
  void ambiguousAnswerAndCancellationUseLlmAndNeverReachToolsOrRetrieval() {
    chat(TASK);
    int before = requests.size();
    interpretation.set("{\"decision\":\"CLARIFY\"}");
    for (String answer : List.of("Maybe", "Yes, but delete a different record", "Yes and no")) {
      assertTrue(chat(answer).reply().contains("Please clarify"));
      assertEquals(answer, interpretationInputs.getLast().path("currentUserMessage").asText());
    }
    interpretation.set("{\"decision\":\"REJECT\"}");
    assertTrue(chat("Don't do it").reply().startsWith("Cancelled"));
    assertEquals(before + 4, requests.size());
    assertEquals(0, executions.get());
    assertEquals(1, rounds.get());
    assertEquals(Status.CANCELLED, confirmations.current(context("user-a", "session-a")).status());
    var history =
        store
            .get("user-a", "session-a", "agent_state", AgentState.class)
            .orElseThrow()
            .getContext();
    assertEquals("Don't do it", history.get(history.size() - 2).getTextContent());
    assertTrue(history.getLast().getTextContent().startsWith("Cancelled"));
  }

  @Test
  void confirmationReasonIsLoggedInNormalDiagnosticsWithoutChangingTheDecision() {
    var logger =
        (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(com.agent.io.diagnostics.AgentDiagnostics.class);
    var logs =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    logs.start();
    logger.addAppender(logs);
    try {
      chat(TASK);
      interpretation.set(
          "{\"decision\":\"CLARIFY\",\"reason\":\"The reply changes the target rather than approving the pending operation.\"}");
      assertTrue(chat("Yes, but use a different target").reply().contains("Please clarify"));
      assertEquals(0, executions.get());
      assertTrue(
          logs.list.stream()
              .anyMatch(
                  entry -> entry.getFormattedMessage().contains("The reply changes the target")));
      assertTrue(
          logs.list.stream()
              .anyMatch(entry ->
                  entry.getFormattedMessage().contains("CONFIRMATION_AMBIGUOUS")
                      && entry.getFormattedMessage().contains("no operation was dispatched")));
    } finally {
      logger.detachAppender(logs);
      logs.stop();
    }
  }

  @Test
  void confirmationMemoryIsIsolatedByUserAndSession() {
    chat(TASK);
    controller.chat(new ChatController.ChatRequest("other-user", "session-a", "Yes"));
    controller.chat(new ChatController.ChatRequest(null, "other-session", "Yes"));
    assertTrue(interpretationInputs.getLast().path("previousAssistantMessage").asText().isEmpty());
    assertEquals(Status.PENDING, confirmations.current(context("user-a", "session-a")).status());
    assertEquals(0, executions.get());
  }

  @Test
  void malformedLlmDecisionStopsBeforeRetrievalOrExecution() {
    chat(TASK);
    int before = requests.size();
    interpretation.set("{\"decision\":\"APPROVE\",\"unexpected\":true}");
    var error = assertThrows(ResponseStatusException.class, () -> chat("Yes"));
    assertEquals(HttpStatus.BAD_GATEWAY, error.getStatusCode());
    assertEquals(before + 1, requests.size());
    assertEquals(0, executions.get());
    assertEquals(Status.PENDING, confirmations.current(context("user-a", "session-a")).status());
  }

  @Test
  void llmCanContinueOrdinaryFollowUpsWithoutTreatingThemAsApproval() {
    proseQuestion = true;
    chat(TASK);
    interpretation.set("{\"decision\":\"CONTINUE\"}");
    int before = requests.size();
    chat("Use the archived list instead");
    assertTrue(
        requests.get(before + 1).path("query").asText().endsWith("Use the archived list instead"));
  }

  @Test
  void mixedConfirmationAndExecutionBatchIsBlockedBeforeDispatch() {
    mixedBatch = true;
    assertConflict(() -> chat(TASK));
    assertEquals(0, executions.get());
    assertNull(confirmations.current(context("user-a", "session-a")));
  }

  @Test
  void concurrentApprovalsClaimTheOperationOnlyOnce() throws Exception {
    chat(TASK);
    var barrier = new CyclicBarrier(2);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var tasks =
          java.util.stream.IntStream.range(0, 2)
              .<java.util.concurrent.Callable<Boolean>>mapToObj(index ->
                  () -> {
                    barrier.await();
                    try {
                      return new ConfirmationService(store, model)
                          .resolve(context("user-a", "session-a"), "Yes")
                          .block()
                          .shouldRun();
                    } catch (ResponseStatusException error) {
                      assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
                      return false;
                    }
                  })
              .toList();
      int claims = 0;
      for (var future : executor.invokeAll(tasks)) {
        if (future.get()) {
          claims++;
        }
      }
      assertEquals(1, claims);
    }
  }

  @Test
  void failedApprovedTurnIsNotAutomaticallyRetried() {
    chat(TASK);
    reasoningFailure = true;
    assertThrows(IllegalStateException.class, () -> chat("Yes"));
    assertEquals(Status.FAILED, confirmations.current(context("user-a", "session-a")).status());
    assertTrue(chat("Yes").reply().contains("no pending confirmation"));
  }

  @Test
  void durableRecordRoundTripsWithTheSdkJsonCodec() {
    chat(TASK);
    var pending = confirmations.current(context("user-a", "session-a"));
    var codec = JsonUtils.getJsonCodec();
    assertEquals(
        pending, codec.fromJson(codec.toJson(pending), ConfirmationService.Confirmation.class));
  }

  @Test
  void unresolvedApprovalBlocksDirectMiddlewareCalls() {
    chat(TASK);
    var middleware = new ConfirmationMiddleware(confirmations);
    assertConflict(() ->
        middleware
            .onActing(
                null,
                context("user-a", "session-a"),
                new ActingInput(List.of(deleteCall())),
                input -> {
                  fail("Unresolved approval must never dispatch");
                  return Flux.empty();
                })
            .blockLast());
  }

  private ChatController.ChatResponse chat(String message) {
    return controller.chat(new ChatController.ChatRequest(null, "session-a", message));
  }

  private RuntimeContext context(String user, String session) {
    return RuntimeContext.builder().userId(user).sessionId(session).build();
  }

  private ToolUseBlock confirmationCall() {
    return ToolUseBlock.builder()
        .id("ask-approval")
        .name(ConfirmationTool.NAME)
        .input(Map.of("question", QUESTION))
        .build();
  }

  private ToolUseBlock deleteCall() {
    return ToolUseBlock.builder().id("delete-once").name("delete_record").input(Map.of()).build();
  }

  private void assertConflict(org.junit.jupiter.api.function.Executable action) {
    assertEquals(
        HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class, action).getStatusCode());
  }
}
