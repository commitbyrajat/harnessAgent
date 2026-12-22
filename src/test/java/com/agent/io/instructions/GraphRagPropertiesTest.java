package com.agent.io.instructions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * Exercises real YAML placeholders, environment names, fallback precedence, and nested validation.
 */
class GraphRagPropertiesTest {
  /** The shared top-k default and environment override apply to every category. */
  @Test
  void bindsSharedTopKAndDefault() {
    for (Map<String, ?> environment :
        java.util.List.<Map<String, ?>>of(Map.of(), Map.of("GRAPHRAG_TOP_K", "27"))) {
      runner(environment)
          .run(context -> {
            assertNull(context.getStartupFailure());
            var properties = context.getBean(GraphRagProperties.class);
            int expected = environment.isEmpty() ? 20 : 27;
            assertEquals(expected, properties.topK());
            for (InstructionCategory category : InstructionCategory.values()) {
              assertEquals(expected, properties.retrieval(category).topK());
            }
          });
    }
  }

  /** Verifies every supported per-category environment variable resolves into a typed setting. */
  @Test
  void bindsAllCategoryEnvironmentOverrides() {
    Map<String, Object> environment = new LinkedHashMap<>();
    for (InstructionCategory category : InstructionCategory.values()) {
      String prefix = "GRAPHRAG_" + category.key().replace('-', '_').toUpperCase(Locale.ROOT);
      environment.put(prefix + "_MODE", "hybrid");
      environment.put(prefix + "_TOP_K", String.valueOf(20 + category.ordinal()));
      environment.put(prefix + "_CHUNK_TOP_K", String.valueOf(10 + category.ordinal()));
      environment.put(prefix + "_MAX_TOTAL_TOKENS", String.valueOf(2000 + category.ordinal()));
      environment.put(prefix + "_INCLUDE_REFERENCES", "false");
      environment.put(prefix + "_INCLUDE_CHUNK_CONTENT", "false");
    }
    runner(environment)
        .run(context -> {
          assertNull(context.getStartupFailure());
          var properties = context.getBean(GraphRagProperties.class);
          for (InstructionCategory category : InstructionCategory.values()) {
            var options = properties.retrieval(category);
            assertEquals("hybrid", options.mode());
            assertEquals(20 + category.ordinal(), options.topK());
            assertEquals(10 + category.ordinal(), options.chunkTopK());
            assertEquals(2000 + category.ordinal(), options.maxTotalTokens());
            assertEquals(false, options.includeReferences());
            assertEquals(false, options.includeChunkContent());
          }
        });
  }

  /**
   * Shared property overrides remain effective for every category field without a specific
   * override.
   */
  @Test
  void partialOverridesInheritEffectiveSharedProperties() {
    runner(Map.of("GRAPHRAG_TOOL_INSTRUCTIONS_CHUNK_TOP_K", "6"))
        .withPropertyValues(
            "graphrag.mode=mix",
            "graphrag.top-k=31",
            "graphrag.chunk-top-k=23",
            "graphrag.max-total-tokens=7000",
            "graphrag.include-references=false",
            "graphrag.include-chunk-content=true")
        .run(context -> {
          assertNull(context.getStartupFailure());
          var properties = context.getBean(GraphRagProperties.class);
          for (InstructionCategory category : InstructionCategory.values()) {
            var options = properties.retrieval(category);
            assertEquals("mix", options.mode());
            assertEquals(31, options.topK());
            assertEquals(
                category == InstructionCategory.TOOL_INSTRUCTIONS ? 6 : 23, options.chunkTopK());
            assertEquals(7000, options.maxTotalTokens());
            assertEquals(false, options.includeReferences());
            assertEquals(true, options.includeChunkContent());
          }
        });
  }

  /** Invalid category mode/count/budget values fail configuration binding before agent creation. */
  @Test
  void rejectsInvalidCategorySettingsAtStartup() {
    for (var entry :
        Map.of(
                "GRAPHRAG_DOMAIN_INSTRUCTIONS_MODE",
                "unsupported",
                "GRAPHRAG_TOP_K",
                "0",
                "GRAPHRAG_TOOL_INSTRUCTIONS_TOP_K",
                "-1",
                "GRAPHRAG_SKILLS_TOP_K",
                "0",
                "GRAPHRAG_BUSINESS_RULES_CHUNK_TOP_K",
                "0",
                "GRAPHRAG_SECURITY_POLICIES_MAX_TOTAL_TOKENS",
                "-1")
            .entrySet()) {
      runner(Map.of(entry.getKey(), entry.getValue()))
          .run(context -> assertNotNull(context.getStartupFailure()));
    }
  }

  /**
   * Loads application.yaml with a controlled environment and excludes the developer's private .env
   * import.
   */
  private ApplicationContextRunner runner(Map<String, ?> environment) {
    return new ApplicationContextRunner()
        .withPropertyValues(
            "spring.config.location=classpath:application.yaml", "spring.config.import=")
        .withInitializer(context ->
            context
                .getEnvironment()
                .getPropertySources()
                .addFirst(
                    new SystemEnvironmentPropertySource(
                        "retrieval-test-environment", new LinkedHashMap<>(environment))))
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withUserConfiguration(PropertiesConfiguration.class);
  }

  /**
   * Registers only the settings bean so these tests require no model, MCP, database, or GraphRAG
   * service.
   */
  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(GraphRagProperties.class)
  static class PropertiesConfiguration {}
}
