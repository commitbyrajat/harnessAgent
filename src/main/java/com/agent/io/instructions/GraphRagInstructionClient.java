package com.agent.io.instructions;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.util.JsonUtils;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.apache.commons.lang3.StringUtils;
import reactor.core.publisher.Mono;

/**
 * Retrieves original indexed text over HTTP; it never reads local instruction files or asks
 * GraphRAG to generate an answer. Source filtering and size checks happen before text reaches the
 * agent.
 */
public final class GraphRagInstructionClient implements AutoCloseable {
  /**
   * One validated source snapshot, suitable for reuse within a single agent turn.
   *
   * @param source configured indexed-source identifier, not a local path to open
   * @param content nonempty source text with duplicate chunk bodies removed
   * @param chunks number of distinct, accepted chunk bodies
   */
  public record Instructions(String source, String content, int chunks) {}

  private final GraphRagProperties properties;
  private final HttpClient http;
  private final URI endpoint;

  /**
   * Creates a reusable HTTP client and resolves the retrieval endpoint from the configured base
   * URL.
   */
  public GraphRagInstructionClient(GraphRagProperties properties) {
    this.properties = properties;
    this.http = HttpClient.newBuilder().connectTimeout(properties.timeout()).build();
    this.endpoint =
        URI.create(
            properties.baseUrl().toString().replaceAll("/+$", "") + "/api/knowledge/retrieve");
  }

  /**
   * Fetches one category using configured wording plus the current message for semantic relevance.
   * Failures become InstructionRetrievalException so the web layer can return HTTP 503. Caching
   * belongs to middleware RuntimeContext, not this shared client.
   */
  public Mono<Instructions> retrieve(InstructionCategory category, String message) {
    return retrieve(category, message, (direction, payload) -> {});
  }

  /**
   * Retrieves instructions while exposing the exact outbound body and unfiltered inbound body to an
   * optional diagnostic observer. Payload suppliers avoid building log envelopes when disabled. The
   * middleware observer supplies hook/session correlation and handles logging failures.
   */
  public Mono<Instructions> retrieve(
      InstructionCategory category, String message, BiConsumer<String, Supplier<?>> observer) {
    // Defer request creation so cancellation/error handling remains part of the reactive hook
    // chain.
    return Mono.defer(
            () -> {
              String source = properties.source(category);
              var options = properties.retrieval(category);
              String body =
                  JsonUtils.getJsonCodec()
                      .toJson(
                          Map.of(
                              // query() appends ChatRequest.message to this middleware's
                              // instruction query.
                              "query", properties.query(category, message),
                              "mode", options.mode(),
                              "top_k", options.topK(),
                              "chunk_top_k", options.chunkTopK(),
                              "max_total_tokens", options.maxTotalTokens(),
                              "include_references", options.includeReferences(),
                              "include_chunk_content", options.includeChunkContent()));
              var request =
                  HttpRequest.newBuilder(endpoint)
                      .timeout(properties.timeout())
                      .header("Content-Type", "application/json")
                      .header("Accept", "application/json")
                      // The JSON query field already contains the category wording plus the
                      // message.
                      .POST(HttpRequest.BodyPublishers.ofString(body))
                      .build();
              // Log exactly the body sent over HTTP; exclude headers and connection credentials.
              observer.accept(
                  "graphragRequest",
                  () -> Map.of("method", "POST", "url", endpoint.toString(), "body", body));
              return Mono.fromFuture(http.sendAsync(request, HttpResponse.BodyHandlers.ofString()))
                  // Capture the actual response before status, JSON, source, or size validation.
                  .doOnNext(response ->
                      observer.accept(
                          "graphragResponse",
                          () ->
                              Map.of("statusCode", response.statusCode(), "body", response.body())))
                  .map(response -> extract(response, source));
            })
        .onErrorMap(error ->
            error instanceof InstructionRetrievalException
                ? error
                : new InstructionRetrievalException(
                    "Cannot retrieve GraphRAG instructions for " + category.key(), error));
  }

  /**
   * Validates the response envelope, accepts only the configured source, and preserves chunk order.
   * Missing or oversized guidance fails the stage instead of silently dropping required rules.
   */
  private Instructions extract(HttpResponse<String> response, String source) {
    if (response.statusCode() != 200) {
      throw new InstructionRetrievalException(
          "GraphRAG returned HTTP " + response.statusCode() + " while retrieving " + source);
    }
    JsonNode root = JsonUtils.getJsonCodec().fromJson(response.body(), JsonNode.class);
    JsonNode chunks = root.path("data").path("chunks");
    if (!"success".equals(root.path("status").asText()) || !chunks.isArray()) {
      throw new InstructionRetrievalException(
          "GraphRAG returned an unsuccessful retrieval for " + source);
    }
    // Insertion order keeps the server's chunk sequence while eliminating repeated chunk bodies.
    var content = new LinkedHashSet<String>();
    for (JsonNode chunk : chunks) {
      // Each category trusts only its configured document, never other search results.
      if (basename(source).equals(basename(chunk.path("file_path").asText()))) {
        String text = chunk.path("content").asText("").strip();
        if (StringUtils.isNotEmpty(text)) {
          content.add(text);
        }
      }
    }
    if (content.isEmpty()) {
      throw new InstructionRetrievalException(
          "GraphRAG returned no instruction chunks from " + source);
    }
    String text = String.join("\n\n", content);
    if (text.length() > properties.maxInstructionCharacters()) {
      throw new InstructionRetrievalException(
          "GraphRAG instructions exceed the size limit for " + source);
    }
    return new Instructions(source, text, content.size());
  }

  /**
   * Matches indexed source labels whether GraphRAG returns a bare name or a Unix/Windows-style
   * path.
   */
  private static String basename(String path) {
    String normalized = path.replace('\\', '/');
    return normalized.substring(normalized.lastIndexOf('/') + 1);
  }

  /** Releases the shared JDK HTTP client when the Spring bean is destroyed. */
  @Override
  public void close() {
    http.close();
  }
}
