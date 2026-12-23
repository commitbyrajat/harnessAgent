package com.agent.io.response;

import com.agent.io.instructions.GraphRagInstructionClient;
import com.agent.io.instructions.GraphRagProperties;
import com.agent.io.instructions.InstructionCategory;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;

/** All contract retrieval uses the shared client's source checks and complete request settings. */
public final class ResponseContractLoader {
  private final GraphRagInstructionClient client;
  private final GraphRagProperties graphRag;
  private final ResponseStructureProperties properties;

  public ResponseContractLoader(
      GraphRagInstructionClient client,
      GraphRagProperties graphRag,
      ResponseStructureProperties properties) {
    this.client = client;
    this.graphRag = graphRag;
    this.properties = properties;
  }

  public String lookupContext() {
    return "Retrieve the complete response-structure contract, including its manifest, all outcome variants, schema and start/end markers, from "
        + graphRag.source(InstructionCategory.RESPONSE_STRUCTURE)
        + " for profile "
        + properties.profile()
        + (properties.version() == null || properties.version().isBlank()
            ? "."
            : ", version " + properties.version() + ".");
  }

  public Mono<ResponseContract> load(BiConsumer<String, Supplier<?>> observer) {
    return Mono.defer(() ->
            client.retrieve(InstructionCategory.RESPONSE_STRUCTURE, lookupContext(), observer))
        .map(instructions -> {
          observer.accept("instructions", () -> instructions);
          return parse(instructions.source(), instructions.content())
              .withChunks(instructions.chunks());
        });
  }

  public ResponseContract parse(String source, String content) {
    return ResponseContract.parse(source, content, properties);
  }
}
