package com.agent.io.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.io.instructions.GraphRagInstructionClient;
import com.agent.io.instructions.GraphRagProperties;
import com.agent.io.instructions.InstructionCategory;
import com.agent.io.instructions.InstructionRequest;
import com.agent.io.instructions.InstructionRetrievalException;
import com.agent.io.instructions.InstructionReviewException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.ReasoningInput;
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
import io.agentscope.core.tool.ToolResultMessageBuilder;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.MessageUtils;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Runs real SDK turns to verify blocked batches do not leave an unusable persisted session. */
class PendingToolRecoveryTest {
  private static final String SESSION = "recovery-session";
  private static final String USER = "recovery-user";
  private static final List<ToolUseBlock> CALLS =
      List.of(
          ToolUseBlock.builder().id("call-one").name("read_probe").input(Map.of()).build(),
          ToolUseBlock.builder().id("call-two").name("read_probe").input(Map.of()).build());
  private final AtomicReference<String> decision = new AtomicReference<>("{\"allowed\":true}");
  private final AtomicReference<String> failedCategory = new AtomicReference<>();
  private final AtomicInteger reasoningCalls = new AtomicInteger();
  private final AtomicInteger dispatched = new AtomicInteger();
  private final InMemoryAgentStateStore store = new InMemoryAgentStateStore();
  private final MiddlewarePayloadLogger payloads =
      new MiddlewarePayloadLogger(new MiddlewareLoggingProperties(false));
  private final Model model =
      new Model() {
        /** Identifies this local model stub without constructing a provider client. */
        public String getModelName() {
          return "recovery-test-model";
        }

        /**
         * Proposes two calls once; separate tool-free requests return the configurable decision.
         */
        public Flux<ChatResponse> stream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
          if (tools.isEmpty()) {
            return "model-error".equals(decision.get())
                ? Flux.error(new IllegalStateException("Test review failure"))
                : Flux.just(
                    ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text(decision.get()).build()))
                        .build());
          }
          return Flux.just(
              ChatResponse.builder()
                  .content(
                      reasoningCalls.getAndIncrement() == 0
                          ? List.copyOf(CALLS)
                          : List.of(TextBlock.builder().text("Follow-up completed").build()))
                  .build());
        }
      };
  private HttpServer server;
  private GraphRagInstructionClient client;

  /** Starts only a local retrieval stub; tests need no database, model, or MCP service. */
  @BeforeEach
  void startGraphRag() throws Exception {
    var json = new ObjectMapper();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/knowledge/retrieve",
        exchange -> {
          String query = json.readTree(exchange.getRequestBody()).path("query").asText();
          var category =
              Arrays.stream(InstructionCategory.values())
                  .filter(value -> query.contains(value.defaultSource()))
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
                                  "Test guidance")))));
          exchange.sendResponseHeaders(
              category.key().equals(failedCategory.get()) ? 503 : 200, body.length);
          try (var output = exchange.getResponseBody()) {
            output.write(body);
          }
        });
    server.start();
    Map<String, String> sources = new LinkedHashMap<>();
    for (var category : InstructionCategory.values()) {
      sources.put(category.key(), category.defaultSource());
    }
    client =
        new GraphRagInstructionClient(
            new GraphRagProperties(
                true,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                Duration.ofSeconds(3),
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
                "Retrieve {title} from {source}.",
                Map.of(),
                "Return JSON allowed.",
                Map.of()));
  }

  /** Closes both ends of the test retrieval connection after every scenario. */
  @AfterEach
  void closeGraphRag() {
    client.close();
    server.stop(0);
  }

  /** Cleanup works even with recovery disabled, retaining the original rejection/failure type. */
  @ParameterizedTest
  @ValueSource(strings = {"{\"allowed\":false}", "invalid-json", "model-error"})
  void reviewFailureCompletesTheBatchAndAllowsFollowingTurns(String output) {
    decision.set(output);
    var agent = agent(false);
    var error =
        assertThrows(
            InstructionReviewException.class,
            () -> agent.call(List.of(new UserMessage("First turn")), context()).block());
    boolean rejected = output.equals("{\"allowed\":false}");
    assertEquals(rejected, error.rejected());
    assertResolvedResults(rejected ? ToolResultState.DENIED : ToolResultState.ERROR);
    assertEquals(0, dispatched.get());
    assertEquals(
        "Follow-up completed",
        agent.call(List.of(new UserMessage("Follow-up")), context()).block().getTextContent());
    // Reconstructing the engine forces it to load the same completed failed batch from the store.
    assertEquals(
        "Follow-up completed",
        agent(false)
            .call(List.of(new UserMessage("After restart")), context())
            .block()
            .getTextContent());
    assertEquals(0, dispatched.get());
  }

  /** Acting-time retrieval failure must resolve every call before persisting HTTP 503's cause. */
  @Test
  void retrievalFailureCompletesTheBatchBeforeDispatch() {
    failedCategory.set("security-policies");
    var agent = agent(false);
    assertThrows(
        InstructionRetrievalException.class,
        () -> agent.call(List.of(new UserMessage("First turn")), context()).block());
    assertResolvedResults(ToolResultState.ERROR);
    assertEquals(0, dispatched.get());
    failedCategory.set(null);
    assertEquals(
        "Follow-up completed",
        agent(false)
            .call(List.of(new UserMessage("After restart")), context())
            .block()
            .getTextContent());
    assertEquals(0, dispatched.get());
  }

  /** Configurable SDK recovery repairs old persisted orphans without replaying their calls. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void repairsHistoricalOrphansOnlyWhenEnabled(boolean recovery) {
    var state = state();
    store.save(USER, SESSION, "agent_state", state);
    reasoningCalls.set(1);
    var agent = agent(recovery);
    if (recovery) {
      assertEquals(
          "Follow-up completed",
          agent.call(List.of(new UserMessage("Continue")), context()).block().getTextContent());
      assertResolvedResults(ToolResultState.ERROR);
    } else {
      var error =
          assertThrows(
              IllegalStateException.class,
              () -> agent.call(List.of(new UserMessage("Continue")), context()).block());
      assertTrue(error.getMessage().contains("Pending tool calls exist without results"));
    }
    assertEquals(0, dispatched.get());
  }

  /** Existing results are retained and repeated cleanup does not create duplicate results. */
  @Test
  void preservesCompletedResultsAndOnlyResolvesMissingIds() {
    var context = context();
    var state = state();
    state
        .contextMutable()
        .add(
            ToolResultMessageBuilder.buildToolResultMsg(
                ToolResultBlock.text("Already completed").withState(ToolResultState.SUCCESS),
                CALLS.getFirst(),
                "recovery-agent"));
    context.setAgentState(state);
    for (int attempt = 0; attempt < 2; attempt++) {
      BlockedToolResults.record(
          null, context, new ActingInput(CALLS), ToolResultState.ERROR, "Blocked before dispatch");
    }
    var results = results(state);
    assertEquals(2, results.size());
    assertEquals(ToolResultState.SUCCESS, results.getFirst().getState());
    assertEquals(ToolResultState.ERROR, results.getLast().getState());
    assertTrue(MessageUtils.pendingToolUseIds(state.getContext()).isEmpty());
  }

  /** Genuine pending permission confirmations must remain available to the SDK's HITL flow. */
  @Test
  void doesNotResolvePendingPermissionConfirmations() {
    var context = context();
    var asking = CALLS.getFirst().withState(ToolCallState.ASKING);
    var state =
        AgentState.builder()
            .userId(USER)
            .sessionId(SESSION)
            .context(
                List.of(
                    Msg.builder()
                        .name("recovery-agent")
                        .role(MsgRole.ASSISTANT)
                        .content(asking)
                        .build()))
            .build();
    context.setAgentState(state);
    BlockedToolResults.record(
        null,
        context,
        new ActingInput(List.of(asking)),
        ToolResultState.ERROR,
        "Blocked before dispatch");
    assertTrue(results(state).isEmpty());
    assertFalse(MessageUtils.pendingToolUseIds(state.getContext()).isEmpty());
  }

  /** Failures after dispatch starts must not fabricate pre-dispatch results for uncertain calls. */
  @Test
  void downstreamExecutionFailurePreservesPartlyCompletedBatch() {
    var context = context();
    var state = state();
    context.setAgentState(state);
    context.put(
        ReasoningInput.class,
        new ReasoningInput(state.getContext(), List.of(), GenerateOptions.builder().build()));
    var reviewer = new ToolInstructionReviewer(model, "Return JSON allowed.", payloads);
    for (var category :
        List.of(InstructionCategory.TOOL_INSTRUCTIONS, InstructionCategory.BUSINESS_RULES)) {
      reviewer.addInstructions(
          context,
          category,
          new GraphRagInstructionClient.Instructions(category.defaultSource(), "Test guidance", 1));
    }
    var security =
        new GraphRagInstructionMiddleware(
            InstructionCategory.SECURITY_POLICIES, client, reviewer, payloads);
    var failure = new IllegalStateException("Execution failed after the first result");
    var observed =
        assertThrows(
            IllegalStateException.class,
            () ->
                security
                    .onActing(
                        null,
                        context,
                        new ActingInput(CALLS),
                        input ->
                            reviewer.onActing(
                                null,
                                context,
                                input,
                                approved -> {
                                  state
                                      .contextMutable()
                                      .add(
                                          ToolResultMessageBuilder.buildToolResultMsg(
                                              ToolResultBlock.text("Actual result")
                                                  .withState(ToolResultState.SUCCESS),
                                              CALLS.getFirst(),
                                              "recovery-agent"));
                                  return Flux.error(failure);
                                }))
                    .blockLast());
    assertEquals(failure, observed);
    assertEquals(1, results(state).size());
    assertEquals(ToolResultState.SUCCESS, results(state).getFirst().getState());
    assertEquals(java.util.Set.of("call-two"), MessageUtils.pendingToolUseIds(state.getContext()));
  }

  /** Assembles real instruction/review middleware around the SDK engine with an isolated store. */
  private ReActAgent agent(boolean recovery) {
    var toolkit = new Toolkit();
    toolkit.registerAgentTool(
        new AgentTool() {
          /** Matches the dynamically advertised operation used only by this fixture. */
          public String getName() {
            return "read_probe";
          }

          /** Describes the local tool without depending on a domain-specific API. */
          public String getDescription() {
            return "Read-only recovery fixture";
          }

          /** Exposes an empty input schema so calls need no external identifiers. */
          public Map<String, Object> getParameters() {
            return Map.of("type", "object", "properties", Map.of());
          }

          /** Detects any dispatch that incorrectly passes a rejected or incomplete review. */
          public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            dispatched.incrementAndGet();
            return Mono.just(ToolResultBlock.text("Unexpected dispatch"));
          }
        });
    var reviewer = new ToolInstructionReviewer(model, "Return JSON allowed.", payloads);
    var builder =
        ReActAgent.builder()
            .name("recovery-agent")
            .model(model)
            .toolkit(toolkit)
            .stateStore(store)
            .enablePendingToolRecovery(recovery)
            .permissionContext(PermissionContextState.builder().mode(PermissionMode.BYPASS).build())
            .middleware(reviewer);
    for (var category : InstructionCategory.values()) {
      builder.middleware(new GraphRagInstructionMiddleware(category, client, reviewer, payloads));
    }
    return builder.build();
  }

  /** Creates fresh request-local instruction state while reusing the same session identity. */
  private RuntimeContext context() {
    var context = RuntimeContext.builder().userId(USER).sessionId(SESSION).build();
    context.put(InstructionRequest.class, new InstructionRequest("Test recovery guidance"));
    return context;
  }

  /** Creates an older conversation containing two orphaned calls, before this fix was installed. */
  private AgentState state() {
    return AgentState.builder()
        .userId(USER)
        .sessionId(SESSION)
        .context(
            List.of(
                Msg.builder()
                    .name("recovery-agent")
                    .role(MsgRole.ASSISTANT)
                    .content(List.copyOf(CALLS))
                    .build()))
        .build();
  }

  /** Checks the persisted failed turn, not only the middleware's transient runtime context. */
  private void assertResolvedResults(ToolResultState expected) {
    var state = store.get(USER, SESSION, "agent_state", AgentState.class).orElseThrow();
    assertTrue(MessageUtils.pendingToolUseIds(state.getContext()).isEmpty());
    var results = results(state);
    assertEquals(
        CALLS.stream().map(ToolUseBlock::getId).toList(),
        results.stream().map(ToolResultBlock::getId).toList());
    assertTrue(results.stream().allMatch(result -> result.getState() == expected));
    assertTrue(results.stream().allMatch(result -> result.getName().equals("read_probe")));
  }

  /** Extracts correlated tool results from the SDK's persisted conversation messages. */
  private List<ToolResultBlock> results(AgentState state) {
    return state.getContext().stream()
        .flatMap(message -> message.getContentBlocks(ToolResultBlock.class).stream())
        .toList();
  }
}
