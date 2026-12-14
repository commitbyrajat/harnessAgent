package com.agent.io.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Application extension to the starter's OpenAI settings; other model properties remain owned by
 * AgentScope's OpenAIProperties.
 *
 * @param sslVerificationEnabled whether HTTPS checks certificate trust and the server hostname;
 *     defaults to false when omitted
 */
@ConfigurationProperties(prefix = "agentscope.openai")
public record OpenAiSslProperties(boolean sslVerificationEnabled) {}
