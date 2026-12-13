package com.agent.io.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.harness.agent.memory.MemoryBackgroundTasks;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.memory.MemoryFlushManager;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.agentscope.harness.agent.middleware.MemoryFlushMiddleware;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Flux;

/** Forces actual SDK memory operations with synthetic data and no external model or database. */
@SpringBootTest(
    classes = MemoryLifecycleLoggingTest.LoggingConfiguration.class,
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {"spring.config.import=", "harness.middleware.log-payloads=false"})
class MemoryLifecycleLoggingTest {
  private static final String MEMORY = "PRIVATE_EXTRACTED_MEMORY";
  private static final String CONVERSATION = "PRIVATE_CONVERSATION_CONTENT ";
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private final Logger flushLogger = (Logger) LoggerFactory.getLogger(MemoryFlushMiddleware.class);
  private final Logger compactionLogger =
      (Logger) LoggerFactory.getLogger(ConversationCompactor.class);
  @TempDir Path workspace;

  private final Model model =
      new Model() {
        /** Identifies the in-process model without constructing a network provider. */
        public String getModelName() {
          return "memory-logging-stub";
        }

        /**
         * Returns deterministic facts or a short summary while exercising the real SDK
         * write/compaction path.
         */
        public Flux<ChatResponse> stream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
          boolean summary =
              messages.getFirst().getTextContent().contains("Context Extraction Assistant");
          return Flux.just(
              ChatResponse.builder()
                  .finishReason("stop")
                  .content(
                      List.of(
                          TextBlock.builder()
                              .text(
                                  summary ? "Short synthetic conversation summary." : "- " + MEMORY)
                              .build()))
                  .build());
        }
      };

  /** Attaches after Spring initializes logging, using the levels declared by application.yaml. */
  @BeforeEach
  void captureLifecycleLogs() {
    assertTrue(flushLogger.isDebugEnabled());
    assertTrue(compactionLogger.isDebugEnabled());
    logs.start();
    flushLogger.addAppender(logs);
    compactionLogger.addAppender(logs);
  }

  /**
   * Drains asynchronous SDK work before detaching appenders or deleting the temporary workspace.
   */
  @AfterEach
  void releaseLifecycleLogs() {
    assertTrue(MemoryBackgroundTasks.awaitQuiescence(5, TimeUnit.SECONDS));
    flushLogger.detachAppender(logs);
    compactionLogger.detachAppender(logs);
    logs.stop();
  }

  /**
   * A real background flush writes its ledger and emits completion without logging the memory body.
   */
  @Test
  void backgroundMemoryFlushLogsCompletionAndThrottleSkip() {
    var context = context();
    var state =
        AgentState.builder().sessionId(context.getSessionId()).userId(context.getUserId()).build();
    var message = new UserMessage(CONVERSATION.repeat(20));
    state.contextMutable().add(message);
    context.setAgentState(state);
    var agent = ReActAgent.builder().name("memory-log-test").model(model).build();
    try (var manager = new WorkspaceManager(workspace)) {
      var flush =
          new MemoryFlushMiddleware(
              manager,
              model,
              MemoryFlushManager.DEFAULT_FLUSH_PROMPT,
              MemoryConfig.FlushTrigger.throttled(java.time.Duration.ofMinutes(10)));
      flush
          .onAgent(agent, context, new AgentInput(List.of(message)), input -> Flux.empty())
          .blockLast();
      assertTrue(MemoryBackgroundTasks.awaitQuiescence(5, TimeUnit.SECONDS));
      assertTrue(
          manager
              .readMemoryFileUtf8(context, "memory/" + LocalDate.now() + ".md")
              .contains(MEMORY));
      assertTrue(messages().stream().anyMatch(text -> text.equals("Memory flush completed")));
      flush
          .onAgent(agent, context, new AgentInput(List.of(message)), input -> Flux.empty())
          .blockLast();
      assertTrue(MemoryBackgroundTasks.awaitQuiescence(5, TimeUnit.SECONDS));
      assertTrue(messages().stream().anyMatch(text -> text.startsWith("Memory flush skipped")));
      assertContentNotLogged();
    }
  }

  /**
   * Low test-only thresholds force a real summary and pre-compaction flush, with concise lifecycle
   * logs.
   */
  @Test
  void compactionLogsTriggerFlushAndSuccessfulSummary() {
    var context = context();
    var conversation =
        IntStream.range(0, 6)
            .mapToObj(index ->
                Msg.builder()
                    .role(MsgRole.USER)
                    .textContent(CONVERSATION.repeat(80) + index)
                    .build())
            .toList();
    var config =
        CompactionConfig.builder()
            .triggerMessages(4)
            .triggerTokens(Integer.MAX_VALUE)
            .keepMessages(2)
            .keepTokens(0)
            .offloadBeforeCompact(false)
            .build();
    try (var manager = new WorkspaceManager(workspace)) {
      var compactor = new ConversationCompactor(model, new MemoryFlushManager(manager, model));
      var result =
          compactor
              .compactIfNeeded(
                  context, conversation, config, "memory-log-test", context.getSessionId())
              .block();
      assertTrue(result.isPresent());
      assertEquals(3, result.orElseThrow().size());
      assertEquals(
          ConversationCompactor.SUMMARY_MSG_NAME, result.orElseThrow().getFirst().getName());
      assertTrue(messages().stream().anyMatch(text -> text.startsWith("Compaction triggered:")));
      assertTrue(
          messages().stream().anyMatch(text -> text.equals("Memory flush before compaction done")));
      assertTrue(messages().stream().anyMatch(text -> text.startsWith("Compaction complete:")));
      assertContentNotLogged();
    }
  }

  /** Creates unique namespaces so SDK throttle state cannot leak across test cases. */
  private RuntimeContext context() {
    return RuntimeContext.builder()
        .userId("memory-log-" + UUID.randomUUID())
        .sessionId("memory-log-session")
        .build();
  }

  /**
   * Returns formatted lifecycle metadata for assertions without inspecting global application logs.
   */
  private List<String> messages() {
    return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
  }

  /**
   * Ensures enabling lifecycle visibility does not enable instruction, conversation, or
   * extracted-fact dumps.
   */
  private void assertContentNotLogged() {
    assertFalse(
        messages().stream().anyMatch(text -> text.contains(MEMORY) || text.contains(CONVERSATION)));
  }

  /**
   * Loads Boot logging configuration without auto-configuring the agent or any external services.
   */
  @Configuration(proxyBeanMethods = false)
  static class LoggingConfiguration {}
}
