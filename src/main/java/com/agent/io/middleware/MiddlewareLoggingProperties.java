package com.agent.io.middleware;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Controls optional payload diagnostics for all custom middleware.
 *
 * @param logPayloads whether to log full instructions, messages, tool arguments, and results;
 *     disabled by default and loaded from HARNESS_MIDDLEWARE_LOG_PAYLOADS at startup
 */
@ConfigurationProperties(prefix = "harness.middleware")
public record MiddlewareLoggingProperties(boolean logPayloads) {}
