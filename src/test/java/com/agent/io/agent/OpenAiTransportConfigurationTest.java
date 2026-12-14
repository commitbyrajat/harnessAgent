package com.agent.io.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.spring.boot.openai.OpenAIAutoConfiguration;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** Verifies the actual starter-built model against untrusted HTTPS with a hostname mismatch. */
class OpenAiTransportConfigurationTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static SSLContext serverContext;
  @TempDir static Path certificateDirectory;
  private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
  private HttpsServer server;

  /**
   * Generates a short-lived test certificate with the JDK keytool, avoiding internal JDK APIs and
   * changes to the JVM trust store. Its hostname deliberately differs from the loopback endpoint.
   */
  @BeforeAll
  static void createServerCertificate() throws Exception {
    Path keystorePath = certificateDirectory.resolve("server.p12");
    Process keytool =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair",
                "-alias",
                "test-server",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-storetype",
                "PKCS12",
                "-keystore",
                keystorePath.toString(),
                "-storepass",
                "test-password",
                "-keypass",
                "test-password",
                "-dname",
                "CN=wrong-host.invalid",
                "-ext",
                "SAN=dns:wrong-host.invalid",
                "-validity",
                "2",
                "-noprompt")
            .redirectErrorStream(true)
            .redirectOutput(certificateDirectory.resolve("keytool.log").toFile())
            .start();
    if (!keytool.waitFor(15, TimeUnit.SECONDS)) {
      keytool.destroyForcibly();
      throw new IllegalStateException("Test certificate generation timed out");
    }
    assertEquals(
        0, keytool.exitValue(), Files.readString(certificateDirectory.resolve("keytool.log")));
    KeyStore keystore = KeyStore.getInstance("PKCS12");
    try (var input = Files.newInputStream(keystorePath)) {
      keystore.load(input, "test-password".toCharArray());
    }
    KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keys.init(keystore, "test-password".toCharArray());
    serverContext = SSLContext.getInstance("TLS");
    serverContext.init(keys.getKeyManagers(), null, null);
  }

  /**
   * Serves realistic OpenAI JSON and SSE responses through the deliberately invalid certificate.
   */
  @BeforeEach
  void startHttpsServer() throws Exception {
    server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(serverContext));
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          JsonNode request = JSON.readTree(exchange.getRequestBody());
          requests.add(request);
          boolean stream = request.path("stream").asBoolean();
          String response =
              stream
                  ? """
                  data: {"id":"test","object":"chat.completion.chunk","model":"test-model","choices":[{"index":0,"delta":{"role":"assistant","content":"TLS test response"},"finish_reason":null}]}

                  data: {"id":"test","object":"chat.completion.chunk","model":"test-model","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                  data: [DONE]

                  """
                  : """
                  {"id":"test","object":"chat.completion","model":"test-model","choices":[{"index":0,"message":{"role":"assistant","content":"TLS test response"},"finish_reason":"stop"}]}
                  """;
          byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
          exchange
              .getResponseHeaders()
              .set("Content-Type", stream ? "text/event-stream" : "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          try (var output = exchange.getResponseBody()) {
            output.write(bytes);
          }
        });
    server.start();
  }

  /** Releases the local TLS listener after each case. */
  @AfterEach
  void stopHttpsServer() {
    server.stop(0);
  }

  /** The YAML default must allow both ordinary and streaming requests to an untrusted hostname. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void defaultDisablesVerificationForTheStarterModel(boolean stream) {
    runner(Map.of(), stream)
        .run(context -> {
          assertNull(context.getStartupFailure());
          assertFalse(context.getBean(OpenAiSslProperties.class).sslVerificationEnabled());
          var responses =
              context.getBean(Model.class).stream(
                      List.of(Msg.builder().role(MsgRole.USER).textContent("Test TLS").build()),
                      List.of(),
                      options())
                  .collectList()
                  .block(Duration.ofSeconds(5));
          assertNotNull(responses);
          assertTrue(
              responses.stream()
                  .flatMap(response -> response.getContent().stream())
                  .filter(TextBlock.class::isInstance)
                  .map(TextBlock.class::cast)
                  .anyMatch(block -> block.getText().contains("TLS test response")));
          assertEquals(1, requests.size());
          assertEquals(stream, requests.getFirst().path("stream").asBoolean());
          // An unrelated JDK client must still reject this certificate; no global TLS bypass is
          // set.
          try (var otherClient = HttpClient.newHttpClient()) {
            assertThrows(
                SSLHandshakeException.class,
                () ->
                    otherClient.send(
                        HttpRequest.newBuilder(endpoint())
                            .timeout(Duration.ofSeconds(3))
                            .GET()
                            .build(),
                        HttpResponse.BodyHandlers.ofString()));
          }
        });
  }

  /** An environment override must enable real certificate validation in both response modes. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void environmentFlagEnablesVerification(boolean stream) {
    runner(Map.of("OPENAI_SSL_VERIFICATION_ENABLED", "true"), stream)
        .run(context -> {
          assertNull(context.getStartupFailure());
          assertTrue(context.getBean(OpenAiSslProperties.class).sslVerificationEnabled());
          var model = context.getBean(Model.class);
          RuntimeException failure =
              assertThrows(
                  RuntimeException.class,
                  () ->
                      model.stream(
                              List.of(
                                  Msg.builder().role(MsgRole.USER).textContent("Test TLS").build()),
                              List.of(),
                              options())
                          .blockLast(Duration.ofSeconds(5)));
          assertTrue(
              ExceptionUtils.getThrowableList(failure).stream()
                  .anyMatch(SSLHandshakeException.class::isInstance));
          assertTrue(requests.isEmpty(), "Certificate rejection must precede sending the request");
        });
  }

  /** Explicit YAML/property overrides can disable checks even when the environment enables them. */
  @Test
  void applicationPropertyCanOverrideTheEnvironmentFlag() {
    runner(Map.of("OPENAI_SSL_VERIFICATION_ENABLED", "true"), false)
        .withPropertyValues("agentscope.openai.ssl-verification-enabled=false")
        .run(context -> {
          assertNull(context.getStartupFailure());
          assertFalse(context.getBean(OpenAiSslProperties.class).sslVerificationEnabled());
          assertNotNull(
              context.getBean(Model.class).stream(
                      List.of(Msg.builder().role(MsgRole.USER).textContent("Test TLS").build()),
                      List.of(),
                      options())
                  .blockLast(Duration.ofSeconds(5)));
          assertEquals(1, requests.size());
        });
  }

  /**
   * Loads the real YAML and OpenAI starter without importing private .env credentials or services.
   */
  private ApplicationContextRunner runner(Map<String, Object> environment, boolean stream) {
    return new ApplicationContextRunner()
        .withPropertyValues(
            "spring.config.location=classpath:application.yaml",
            "spring.config.import=",
            "agentscope.openai.api-key=test-key",
            "agentscope.openai.model-name=test-model",
            "agentscope.openai.base-url=" + endpoint(),
            "agentscope.openai.stream=" + stream)
        .withInitializer(context ->
            context
                .getEnvironment()
                .getPropertySources()
                .replace(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    new SystemEnvironmentPropertySource("test-environment", environment)))
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withUserConfiguration(OpenAiTransportConfiguration.class)
        .withConfiguration(AutoConfigurations.of(OpenAIAutoConfiguration.class));
  }

  /** Returns the configured model base URL, reachable only through this test's HTTPS server. */
  private URI endpoint() {
    return URI.create("https://127.0.0.1:" + server.getAddress().getPort() + "/v1");
  }

  /**
   * Disables retries for rejected test handshakes while leaving production model defaults intact.
   */
  private GenerateOptions options() {
    return GenerateOptions.builder()
        .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
        .build();
  }
}
