package com.agent.io.agent;

import io.agentscope.core.permission.PermissionMode;
import io.agentscope.harness.agent.IsolationScope;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Validated deployment settings bound by Spring from the harness section of application.yaml. These
 * settings configure infrastructure and execution; domain rules belong in GraphRAG.
 *
 * @param agentName stable agent identity; changing it may select a different persisted namespace
 * @param systemPrompt generic bootstrap prompt, augmented by SDK and GraphRAG middleware
 * @param defaultUserId memory namespace used when the REST caller omits userId; not authentication
 * @param maxIters maximum SDK reasoning/action iterations in one turn
 * @param callTimeout maximum synchronous wait for the complete REST turn
 * @param pendingToolRecoveryEnabled whether new messages repair orphaned calls with error results
 * @param permissionMode SDK tool-permission behavior, independent of instruction review and caller
 *     authentication
 * @param mcpUrl complete MCP endpoint, including the server's MCP path
 * @param mcpServerName logical connection name, also used when prefixing imported tool names
 * @param mcpTransport transport understood by the SDK, such as http
 * @param mcpRequired whether an unavailable MCP server prevents agent initialization
 * @param prefixToolNames whether imported names are qualified with the logical server name
 * @param mcpTimeout timeout for MCP operations
 * @param mcpInitializationTimeout timeout for MCP connection setup and discovery
 * @param workspace SDK workspace root; remote workspace contents use the configured distributed
 *     store
 * @param memoryIsolation SDK namespace boundary for persisted workspace and memory
 * @param memoryHooksEnabled whether automatic memory extraction runs after turns
 * @param memoryFlushInterval minimum interval used by the SDK's throttled memory extraction trigger
 */
@Validated
@ConfigurationProperties(prefix = "harness")
public record HarnessProperties(
    @NotBlank String agentName,
    @NotBlank String systemPrompt,
    @NotBlank String defaultUserId,
    @Min(1) int maxIters,
    @NotNull Duration callTimeout,
    boolean pendingToolRecoveryEnabled,
    @NotNull PermissionMode permissionMode,
    @NotNull URI mcpUrl,
    @NotBlank String mcpServerName,
    @NotBlank String mcpTransport,
    boolean mcpRequired,
    boolean prefixToolNames,
    @NotNull Duration mcpTimeout,
    @NotNull Duration mcpInitializationTimeout,
    @NotNull Path workspace,
    @NotNull IsolationScope memoryIsolation,
    boolean memoryHooksEnabled,
    @NotNull Duration memoryFlushInterval) {}
