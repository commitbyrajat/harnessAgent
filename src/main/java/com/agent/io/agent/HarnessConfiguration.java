package com.agent.io.agent;

import com.agent.io.confirmation.ConfirmationService;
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
import com.agent.io.middleware.ToolLoggingMiddleware;
import com.agent.io.response.ResponseContractLoader;
import com.agent.io.response.ResponseStructureProperties;
import com.agent.io.response.ResponseViewStore;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.extensions.jdbc.JdbcDistributedStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.tools.McpServerConfig;
import io.agentscope.harness.agent.tools.ToolsConfig;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Assembles one shared, domain-neutral agent from Spring-managed infrastructure. Domain behavior
 * comes from indexed instructions and dynamically discovered MCP tools.
 */
@Configuration(proxyBeanMethods = false)
public class HarnessConfiguration {
  /** Shares the environment-controlled payload logger across all custom middleware. */
  @Bean
  MiddlewarePayloadLogger middlewarePayloadLogger(MiddlewareLoggingProperties properties) {
    return new MiddlewarePayloadLogger(properties);
  }

  /** Creates the dispatch observer, ordered after instruction review when GraphRAG is enabled. */
  @Bean
  ToolLoggingMiddleware toolLoggingMiddleware(MiddlewarePayloadLogger payloads) {
    return new ToolLoggingMiddleware(payloads);
  }

  /** Shares one HTTP client across requests and closes its resources when Spring shuts down. */
  @Bean(destroyMethod = "close")
  GraphRagInstructionClient graphRagInstructionClient(GraphRagProperties properties) {
    return new GraphRagInstructionClient(properties);
  }

  @Bean
  ResponseContractLoader responseContractLoader(
      GraphRagInstructionClient client,
      GraphRagProperties graphRag,
      ResponseStructureProperties response) {
    return new ResponseContractLoader(client, graphRag, response);
  }

  /** Reuses the configured model for tool-free reviews; this bean stores no conversation state. */
  @Bean
  ToolInstructionReviewer toolInstructionReviewer(
      Model model, GraphRagProperties properties, MiddlewarePayloadLogger payloads) {
    return new ToolInstructionReviewer(model, properties.actingReviewPrompt(), payloads);
  }

  /** Uses Spring's pooled DataSource for SDK conversation and remote-workspace persistence. */
  @Bean
  JdbcDistributedStore distributedStore(DataSource dataSource) {
    return JdbcDistributedStore.create(dataSource);
  }

  /** Shares durable confirmation state with conversation persistence. */
  @Bean
  ConfirmationService confirmationService(JdbcDistributedStore store, Model model) {
    return new ConfirmationService(store.agentStateStore(), model);
  }

  /**
   * Builds the agent once; per-call RuntimeContext objects isolate request state. MCP discovery
   * supplies tool names and schemas, so switching domains requires configuration, not a Java tool
   * registry. Spring closes the agent and its MCP connections on shutdown.
   */
  @Bean(destroyMethod = "close")
  HarnessAgent harnessAgent(
      Model model,
      HarnessProperties properties,
      JdbcDistributedStore store,
      GraphRagProperties graphRag,
      GraphRagInstructionClient instructionClient,
      ToolLoggingMiddleware toolLogging,
      ToolInstructionReviewer reviewer,
      MiddlewarePayloadLogger payloads,
      ConfirmationService confirmations,
      ResponseContractLoader responseContracts,
      ResponseStructureProperties responseStructure) {
    McpServerConfig mcp = new McpServerConfig();
    mcp.setTransport(properties.mcpTransport());
    mcp.setUrl(properties.mcpUrl().toString());
    mcp.setRequired(properties.mcpRequired());
    mcp.setPrefixToolNames(properties.prefixToolNames());
    mcp.setInitializationTimeout(properties.mcpInitializationTimeout());
    mcp.setTimeout(properties.mcpTimeout());

    // Import the server's advertised capabilities without maintaining a tool-name allowlist.
    ToolsConfig tools = new ToolsConfig();
    tools.setMcpServers(Map.of(properties.mcpServerName(), mcp));

    var builder =
        HarnessAgent.builder()
            .name(properties.agentName())
            .model(model)
            // Custom middleware logs descriptions; SDK tracing could include full prompts and tool
            // data.
            .enableAgentTracingLog(false)
            // Configure recovery of incomplete persisted turns before the next ordinary message.
            .enablePendingToolRecovery(properties.pendingToolRecoveryEnabled())
            .middleware(toolLogging)
            .middleware(new AgentDiagnosticsMiddleware())
            .middleware(new ConfirmationMiddleware(confirmations))
            .sysPrompt(properties.systemPrompt() + ConfirmationTool.PROMPT)
            .workspace(properties.workspace())
            .distributedStore(store)
            // The SDK remote filesystem persists workspace/memory through the JDBC store above.
            .filesystem(new RemoteFilesystemSpec().isolationScope(properties.memoryIsolation()))
            .memory(
                MemoryConfig.builder()
                    .flushTrigger(
                        MemoryConfig.FlushTrigger.throttled(properties.memoryFlushInterval()))
                    .build())
            .toolsConfig(tools)
            .permissionContext(
                PermissionContextState.builder().mode(properties.permissionMode()).build())
            .maxIters(properties.maxIters());
    // Middleware order(), rather than builder registration order, places collection before review
    // and review before dispatch logging. Keep those priorities aligned when adding middleware.
    if (graphRag.enabled()) {
      builder.middleware(reviewer);
      for (InstructionCategory category : InstructionCategory.values()) {
        graphRag.source(
            category); // Fail at startup when any category has no indexed-source mapping.
        if (category == InstructionCategory.RESPONSE_STRUCTURE) {
          builder.middleware(
              new ResponseStructureMiddleware(
                  responseContracts,
                  model,
                  responseStructure,
                  new ResponseViewStore(store.agentStateStore()),
                  payloads,
                  properties.callTimeout()));
        } else {
          builder.middleware(
              new GraphRagInstructionMiddleware(category, instructionClient, reviewer, payloads));
        }
      }
    }
    // Disables automatic fact extraction only; explicit memory tools remain registered.
    if (!properties.memoryHooksEnabled()) {
      builder.disableMemoryHooks();
    }
    var agent = builder.build();
    agent.getToolkit().registerAgentTool(new ConfirmationTool(confirmations));
    toolLogging.logTools(agent);
    return agent;
  }
}
