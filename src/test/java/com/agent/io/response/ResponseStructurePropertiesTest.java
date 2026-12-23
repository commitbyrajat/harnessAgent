package com.agent.io.response;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class ResponseStructurePropertiesTest {
  @Test
  void bindsDefaultsAndDeploymentOverridesWithoutPrivateEnvironmentFiles() {
    runner(Map.of())
        .run(context -> {
          assertNull(context.getStartupFailure());
          assertEquals(
              ResponseStructureProperties.defaults(),
              context.getBean(ResponseStructureProperties.class));
        });
    runner(
            Map.of(
                "RESPONSE_STRUCTURE_PROFILE",
                "billing",
                "RESPONSE_STRUCTURE_VERSION",
                "3",
                "RESPONSE_STRUCTURE_SHA256",
                "a".repeat(64),
                "RESPONSE_STRUCTURE_FORMATTING_TIMEOUT",
                "PT3S",
                "RESPONSE_STRUCTURE_MAX_OUTPUT_CHARACTERS",
                "4000",
                "RESPONSE_STRUCTURE_STRICT_JSON_SCHEMA",
                "true"))
        .run(context -> {
          assertNull(context.getStartupFailure());
          assertEquals(
              new ResponseStructureProperties(
                  "billing", "3", "a".repeat(64), Duration.ofSeconds(3), 4000, true),
              context.getBean(ResponseStructureProperties.class));
        });
  }

  @Test
  void rejectsInvalidDeploymentLimitsAndPins() {
    for (var invalid :
        Map.of(
                "RESPONSE_STRUCTURE_FORMATTING_TIMEOUT",
                "PT0S",
                "RESPONSE_STRUCTURE_MAX_OUTPUT_CHARACTERS",
                "0",
                "RESPONSE_STRUCTURE_SHA256",
                "invalid")
            .entrySet()) {
      runner(Map.of(invalid.getKey(), invalid.getValue()))
          .run(context -> assertNotNull(context.getStartupFailure()));
    }
  }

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
                        "response-environment", new LinkedHashMap<>(environment))))
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withUserConfiguration(ConfigurationOnly.class);
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(ResponseStructureProperties.class)
  static class ConfigurationOnly {}
}
