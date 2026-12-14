package com.agent.io.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** Checks recovery defaults and overrides using the application's actual YAML configuration. */
class HarnessPropertiesTest {
  /** Recovery defaults off and can be enabled without changing Java or the configured SDK mode. */
  @Test
  void bindsPendingToolRecoveryDefaultAndEnvironmentOverride() {
    runner(Map.of())
        .run(context -> {
          assertNull(context.getStartupFailure());
          assertFalse(context.getBean(HarnessProperties.class).pendingToolRecoveryEnabled());
        });
    runner(Map.of("HARNESS_PENDING_TOOL_RECOVERY_ENABLED", "true"))
        .run(context -> {
          assertNull(context.getStartupFailure());
          assertTrue(context.getBean(HarnessProperties.class).pendingToolRecoveryEnabled());
        });
  }

  /** Loads settings without private .env values, infrastructure beans, or external connections. */
  private ApplicationContextRunner runner(Map<String, Object> environment) {
    return new ApplicationContextRunner()
        .withPropertyValues(
            "spring.config.location=classpath:application.yaml", "spring.config.import=")
        .withInitializer(context ->
            context
                .getEnvironment()
                .getPropertySources()
                .replace(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    new SystemEnvironmentPropertySource("test-environment", environment)))
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withUserConfiguration(PropertiesConfiguration.class);
  }

  /** Registers only the validated deployment settings for this configuration-binding test. */
  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(HarnessProperties.class)
  static class PropertiesConfiguration {}
}
