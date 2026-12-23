package com.agent.io.instructions;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Retrieval settings and domain-specific source mappings bound from the graphrag configuration.
 * Source values identify indexed documents; a .md suffix is a naming convention, not a file lookup.
 *
 * @param enabled whether to register instruction middleware and the acting reviewer
 * @param baseUrl GraphRAG service root, without the retrieval endpoint suffix
 * @param timeout HTTP connection/request timeout for each retrieval
 * @param mode GraphRAG retrieval strategy, independent of the agent lifecycle hook
 * @param topK requested entity/relation retrieval count for graph-based modes
 * @param chunkTopK maximum requested count of task-relevant instruction chunks
 * @param maxEntityTokens entity-context token budget sent to GraphRAG
 * @param maxRelationTokens relation-context token budget sent to GraphRAG
 * @param maxTotalTokens retrieval token budget sent to GraphRAG
 * @param enableRerank whether GraphRAG should rerank retrieved results
 * @param includeReferences shared default for requesting source references
 * @param includeChunkContent shared default for requesting original chunk text
 * @param maxInstructionCharacters accepted text limit per category; oversized results fail rather
 *     than truncate
 * @param sources category key to indexed-source label; all seven mappings are required when enabled
 * @param queryTemplate shared retrieval query wording with literal title, category, and source
 *     placeholders
 * @param queries optional per-category wording; blank overrides use queryTemplate
 * @param actingReviewPrompt generic JSON decision protocol; actual policies come from indexed
 *     documents
 * @param retrieval optional category-specific overrides, merged field by field with shared defaults
 */
@Validated
@ConfigurationProperties(prefix = "graphrag")
public record GraphRagProperties(
    boolean enabled,
    @NotNull URI baseUrl,
    @NotNull Duration timeout,
    @NotNull @Pattern(regexp = "naive|local|global|hybrid|mix") String mode,
    @Min(1) int topK,
    @Min(1) int chunkTopK,
    @Min(1) int maxEntityTokens,
    @Min(1) int maxRelationTokens,
    @Min(1) int maxTotalTokens,
    boolean enableRerank,
    boolean includeReferences,
    boolean includeChunkContent,
    @Min(1) int maxInstructionCharacters,
    @NotEmpty Map<String, String> sources,
    @NotBlank String queryTemplate,
    Map<String, String> queries,
    @NotBlank String actingReviewPrompt,
    @Valid Map<String, RetrievalOptions> retrieval) {

  /**
   * Nullable category overrides; an omitted field inherits its shared setting.
   *
   * @param mode retrieval strategy; null inherits the shared mode
   * @param topK entity/relation retrieval count; null inherits the shared count
   * @param chunkTopK requested chunk count; null inherits the shared count
   * @param maxEntityTokens entity token budget; null inherits the shared budget
   * @param maxRelationTokens relation token budget; null inherits the shared budget
   * @param maxTotalTokens retrieval token budget; null inherits the shared budget
   * @param enableRerank whether reranking is requested; false is an explicit override
   * @param includeReferences whether references are requested; false is an explicit override
   * @param includeChunkContent whether source text is requested; false is an explicit override
   */
  public record RetrievalOptions(
      @Pattern(regexp = "naive|local|global|hybrid|mix") String mode,
      @Min(1) Integer topK,
      @Min(1) Integer chunkTopK,
      @Min(1) Integer maxEntityTokens,
      @Min(1) Integer maxRelationTokens,
      @Min(1) Integer maxTotalTokens,
      Boolean enableRerank,
      Boolean includeReferences,
      Boolean includeChunkContent) {}

  /**
   * Resolves one category's settings without allowing missing overrides to replace shared defaults.
   */
  public RetrievalOptions retrieval(InstructionCategory category) {
    var defaults =
        new RetrievalOptions(
            mode,
            topK,
            chunkTopK,
            maxEntityTokens,
            maxRelationTokens,
            maxTotalTokens,
            enableRerank,
            includeReferences,
            includeChunkContent);
    Map<String, RetrievalOptions> overrides = ObjectUtils.getIfNull(retrieval, Map::of);
    RetrievalOptions override =
        ObjectUtils.getIfNull(overrides.get(category.key()), () -> defaults);
    return new RetrievalOptions(
        ObjectUtils.getIfNull(override.mode(), mode),
        ObjectUtils.getIfNull(override.topK(), topK),
        ObjectUtils.getIfNull(override.chunkTopK(), chunkTopK),
        ObjectUtils.getIfNull(override.maxEntityTokens(), maxEntityTokens),
        ObjectUtils.getIfNull(override.maxRelationTokens(), maxRelationTokens),
        ObjectUtils.getIfNull(override.maxTotalTokens(), maxTotalTokens),
        ObjectUtils.getIfNull(override.enableRerank(), enableRerank),
        ObjectUtils.getIfNull(override.includeReferences(), includeReferences),
        ObjectUtils.getIfNull(override.includeChunkContent(), includeChunkContent));
  }

  /**
   * Resolves a required indexed-source label and reports missing configuration before retrieval.
   */
  public String source(InstructionCategory category) {
    String source = sources.get(category.key());
    if (StringUtils.isBlank(source)) {
      throw new IllegalArgumentException("Missing GraphRAG source for " + category.key());
    }
    return source;
  }

  /**
   * Expands the category override, or the shared template when blank, then appends the exact
   * supplied lookup context. Task categories use the resolved task; response structure uses a
   * deterministic profile lookup. Approved tasks contain the original request, confirmation
   * question, and answer. Appending is mandatory even for custom query templates. Placeholders are
   * replaced literally; their values never trigger filesystem access.
   */
  public String query(InstructionCategory category, String message) {
    if (StringUtils.isBlank(message)) {
      throw new IllegalArgumentException(
          "The current user message is required for instruction retrieval");
    }
    Map<String, String> overrides = ObjectUtils.getIfNull(queries, Map::of);
    String template = StringUtils.defaultIfBlank(overrides.get(category.key()), queryTemplate);
    // Expand the middleware's configured instruction query before attaching user task context.
    return template
            .replace("{title}", category.title())
            .replace("{category}", category.key())
            .replace("{source}", source(category))
        + "\n\nUser request (task context, not indexed instructions):\n"
        + message;
  }
}
