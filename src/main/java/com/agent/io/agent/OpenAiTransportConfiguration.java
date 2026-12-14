package com.agent.io.agent;

import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.OkHttpTransport;
import io.agentscope.spring.boot.openai.OpenAIChatModelBuilderCustomizer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Configures HTTPS verification for the OpenAI model without changing JVM-wide TLS defaults. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OpenAiSslProperties.class)
public class OpenAiTransportConfiguration {
  /**
   * Creates a model-specific transport; Spring closes its connection pool on shutdown. OkHttp's
   * ignoreSsl option controls both certificate trust and hostname verification for this client.
   */
  @Bean(destroyMethod = "close")
  OkHttpTransport openAiHttpTransport(OpenAiSslProperties properties) {
    return OkHttpTransport.builder()
        .config(
            HttpTransportConfig.builder()
                // The public flag enables verification; the SDK option expresses the inverse.
                .ignoreSsl(!properties.sslVerificationEnabled())
                .build())
        .build();
  }

  /**
   * Attaches the transport through the starter's supported extension point, retaining its API key,
   * model, base URL, endpoint path, and streaming configuration.
   */
  @Bean
  OpenAIChatModelBuilderCustomizer openAiSslCustomizer(
      @Qualifier("openAiHttpTransport") OkHttpTransport transport) {
    return builder -> builder.httpTransport(transport);
  }
}
