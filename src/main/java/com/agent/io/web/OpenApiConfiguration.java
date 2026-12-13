package com.agent.io.web;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Supplies deployment-independent Swagger metadata for the generic conversation endpoint. */
@Configuration(proxyBeanMethods = false)
class OpenApiConfiguration {
  /**
   * Describes capability discovery, persistence, and identity semantics without assuming a business
   * domain.
   */
  @Bean
  OpenAPI harnessOpenApi() {
    return new OpenAPI()
        .info(
            new Info()
                .title("HarnessAgent API")
                .version("1.0")
                .description(
                    """
                    Submit conversation turns to a domain-neutral, tool-enabled assistant. The agent retrieves
                    indexed instructions from GraphRAG, calls available tools as needed, and
                    persists conversation and long-term memory in PostgreSQL. Available operations
                    and business behavior come from the configured MCP server and indexed instructions;
                    the chat request schema is shared across domains.

                    Reuse userId and sessionId for conversation continuity. Long-term memory is
                    shared across sessions belonging to the same user by default. This API has
                    no authentication; userId is a memory namespace, not an authenticated identity.
                    Responses contain the assistant's completed text rather than a token stream.
                    """));
  }
}
