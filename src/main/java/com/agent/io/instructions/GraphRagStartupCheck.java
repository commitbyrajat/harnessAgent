package com.agent.io.instructions;

import com.agent.io.diagnostics.DiagnosticFailure;
import com.agent.io.response.ResponseContractLoader;
import com.agent.io.response.ResponseStructureProperties;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Checks the agent's real instruction retrieval path before Spring reports application readiness.
 * This diagnostic uses synthetic task context, never calls the model or tools, and does not seed
 * conversation state or the middleware's per-turn cache.
 */
@Component
public final class GraphRagStartupCheck implements ApplicationRunner {
  private static final Logger log = LoggerFactory.getLogger(GraphRagStartupCheck.class);
  private static final String PROBE_MESSAGE =
      "Verify that the indexed guidance for this instruction category can be retrieved.";

  private final GraphRagProperties properties;
  private final GraphRagInstructionClient client;
  private final ResponseContractLoader responseContracts;

  /** Uses the same configured HTTP client and source mappings as the instruction middleware. */
  public GraphRagStartupCheck(GraphRagProperties properties, GraphRagInstructionClient client) {
    this(
        properties,
        client,
        new ResponseContractLoader(client, properties, ResponseStructureProperties.defaults()));
  }

  @Autowired
  public GraphRagStartupCheck(
      GraphRagProperties properties,
      GraphRagInstructionClient client,
      ResponseContractLoader responseContracts) {
    this.properties = properties;
    this.client = client;
    this.responseContracts = responseContracts;
  }

  /**
   * Probes all configured categories sequentially with a per-request timeout. Failures are reported
   * without changing startup availability; actual chat hooks still reject missing instructions.
   */
  @Override
  public void run(ApplicationArguments args) {
    if (!properties.enabled()) {
      log.info("GraphRAG startup check skipped: instructions disabled");
      return;
    }
    long started = System.nanoTime();
    InstructionCategory[] categories = InstructionCategory.values();
    log.info("GraphRAG startup check started: sources={}", categories.length);
    // Avoid competing startup requests on GraphRAG servers that serialize retrieval work.
    long received =
        Flux.fromArray(categories)
            .concatMap(this::check)
            .filter(Boolean::booleanValue)
            .count()
            .block();
    if (received == categories.length) {
      log.info(
          "GraphRAG startup check complete: status=OK received={}/{} elapsedMs={}",
          received,
          categories.length,
          (System.nanoTime() - started) / 1_000_000);
    } else {
      log.warn(
          "GraphRAG startup check complete: status=DEGRADED received={}/{} elapsedMs={} startupContinues=true",
          received,
          categories.length,
          (System.nanoTime() - started) / 1_000_000);
    }
  }

  /**
   * Confirms a successful HTTP response also passes source, content, and size validation. Logs only
   * metadata, even when full middleware payload logging is enabled.
   */
  private Mono<Boolean> check(InstructionCategory category) {
    return Mono.defer(() -> {
      long started = System.nanoTime();
      // Synthetic startup context follows the normal query expansion; there is no ChatRequest yet.
      return client
          .retrieve(
              category,
              category == InstructionCategory.RESPONSE_STRUCTURE
                  ? responseContracts.lookupContext()
                  : PROBE_MESSAGE)
          .timeout(properties.timeout())
          .doOnNext(instructions -> {
            if (category == InstructionCategory.RESPONSE_STRUCTURE) {
              responseContracts.parse(instructions.source(), instructions.content());
            }
          })
          .doOnNext(instructions ->
              log.info(
                  "GraphRAG startup response received: category={} source={} httpStatus=200 chunks={} chars={} elapsedMs={}",
                  category.key(),
                  instructions.source(),
                  instructions.chunks(),
                  instructions.content().length(),
                  (System.nanoTime() - started) / 1_000_000))
          .map(instructions -> true)
          .onErrorResume(error -> {
            // Do not log response bodies or exception messages that might contain indexed text.
            log.warn(
                "GraphRAG startup retrieval failed: category={} errorType={} elapsedMs={} code={} description={} evidence={}",
                category.key(),
                ObjectUtils.getIfNull(ExceptionUtils.getRootCause(error), error)
                    .getClass()
                    .getSimpleName(),
                (System.nanoTime() - started) / 1_000_000,
                error instanceof DiagnosticFailure failure
                    ? failure.code()
                    : "STARTUP_RETRIEVAL_FAILED",
                error instanceof DiagnosticFailure failure
                    ? failure.description()
                    : "The startup retrieval probe failed or timed out before validation completed.",
                error instanceof DiagnosticFailure failure
                    ? failure.evidence()
                    : java.util.Map.of());
            return Mono.just(false);
          });
    });
  }
}
