# Implementation plan: domain-specific response structure

Status: implemented for one trusted profile per deployment, including the sample at
`data/instructions/response-structure.md`. `ChatController` remains unchanged.

Implementation notes: complete self-contained contract blocks are supported; arbitrary
multipart reconstruction and authenticated routing among several teams in one deployment
remain later phases as described below. The existing startup check remains diagnostic
and reports `DEGRADED`; actual turns reject missing/invalid contracts before actions.
JSON Schema validation uses Maven Central's `com.networknt:json-schema-validator:3.0.9`,
with a JSON string boundary between Jackson 3 validation and AgentScope's Jackson 2 types.

## Decision and feasibility

Yes. Add `RESPONSE_STRUCTURE("response-structure", "Response structure")` to `InstructionCategory` and a dedicated `ResponseStructureMiddleware`. Teams publish versioned response contracts in the GraphRAG knowledge base. The middleware selects the configured contract, supplies it to reasoning, and validates/renders the final answer before the existing controller returns it.

Two methods have distinct responsibilities:

| Method | Intended responsibility |
| --- | --- |
| `onAgent(...)` | Resolve and validate the response contract before execution; wrap the downstream event stream; validate/render the final `AgentResultEvent`. This is the final-response enforcement point. |
| `onReasoning(...)` | Add the cached response requirements to a copy of `ReasoningInput.messages()` so the model can produce a conforming answer initially. |

`onActing(...)` remains responsible for tool execution policy. It must not become a response-formatting gate. No new `onResponse()` method is available in the installed SDK. AgentScope Java 2.0.5 exposes five middleware stages, including `onAgent` and `onReasoning`; this proposal uses those existing APIs. See the [version-pinned AgentScope documentation](https://java.agentscope.io/v2.0.5/en/docs).

`ChatController` and its request/response records stay unchanged. Its `reply` field is a string: Markdown, plain text, or serialized JSON can be returned inside that string. Returning a native JSON object as `reply`, or adding domain fields to the outer HTTP response, would require a separate API change.

## What the current code does

- `InstructionCategory.java` defines six categories. Appending a seventh preserves existing ordinal-based middleware priorities.
- `HarnessConfiguration` creates a `GraphRagInstructionMiddleware` for every enum value when GraphRAG is enabled and requires a configured source for each one.
- `GraphRagInstructionMiddleware.onSystemPrompt` accepts only `SYSTEM_PROMPT`.
- Its `onReasoning` accepts only domain instructions, tool instructions, business rules, and skills. Its `onActing` accepts only tool instructions, business rules, and security policies.
- Therefore, adding the enum alone registers an instance that retrieves/applies nothing during normal turns. The explicit hook routing must change.
- `ConfirmationMiddleware` can return an `AgentResultEvent` without calling downstream middleware. The confirmation tool also supports direct return. A reasoning-only solution would miss these responses.
- Instruction retrieval already supports all ten supplied API fields: `query`, `mode`, `top_k`, `chunk_top_k`, `max_entity_tokens`, `max_relation_tokens`, `max_total_tokens`, `enable_rerank`, `include_references`, and `include_chunk_content`.
- The client includes the source in the natural-language query and filters returned chunk references by source basename. The current request has no exact document-ID or team-filter field. Semantic retrieval does not guarantee a complete contract.
- Startup checking iterates over enum values. Adding this category also adds a startup retrieval requirement; configuration and indexed content must be prepared together.

Relevant implementation files:

- `src/main/java/com/agent/io/instructions/InstructionCategory.java`
- `src/main/java/com/agent/io/instructions/GraphRagProperties.java`
- `src/main/java/com/agent/io/instructions/GraphRagInstructionClient.java`
- `src/main/java/com/agent/io/instructions/GraphRagStartupCheck.java`
- `src/main/java/com/agent/io/middleware/GraphRagInstructionMiddleware.java`
- `src/main/java/com/agent/io/middleware/ConfirmationMiddleware.java`
- `src/main/java/com/agent/io/agent/HarnessConfiguration.java`
- `src/main/resources/application.yaml`

## Team and domain selection

Start with one configured response profile per deployment, using the existing source mapping. Different teams can deploy the same Java application with different indexed response contracts.

If one deployment serves several teams, introduce a server-side `ResponseProfileResolver` that maps trusted caller/team context to an allowed profile, source, and version. Keep the resolver outside the controller. The current request has no authenticated team/domain field, and user/session identifiers alone do not establish team membership. Do not infer authorization to a team's profile from a user's prompt or a semantically retrieved document.

The current client resolves one source per category from shared configuration. Supporting several profiles in one deployment would also require a validated per-call retrieval descriptor/source override in that shared client; do not mutate global `GraphRagProperties` between requests. This extension is a later phase if deployment-level selection satisfies the initial requirement.

Select a profile independently of the wording of the latest message. A confirmation such as "Yes" must retain the original action's profile. Resolve any task-specific examples from the confirmation service's combined/resolved task context once available; do not select a new response contract based on "Yes".

Cache the selected contract in `RuntimeContext`, keyed by profile identity, source, and version. Keep that snapshot stable for the turn and retrieve the current published version on a subsequent turn. A shared middleware instance must not hold mutable caller-specific state.

## Knowledge-base contract

Teams author presentation requirements in the new `response-structure` category. Keep executable permissions, tool selection rules, and business/security policy in their existing categories.

Each published response contract should contain:

| Contract element | Purpose |
| --- | --- |
| Profile ID, team/domain, immutable version | Identify the selected requirements and make diagnostics reproducible. |
| Output format | `markdown`, `text`, or JSON serialized inside `reply`. |
| Required fields/sections and order | Define the visible response shape. |
| JSON Schema or deterministic text rules | Enable application-side validation instead of relying only on prompting. |
| Outcome variants | Support completed, partial, needs-confirmation, needs-clarification, cancelled, and no-action outcomes. |
| Empty/missing data policy | Define nulls, omitted values, unknown values, and permitted explanatory text. |
| Presentation conventions | Units, timestamps/time zone, language, headings, and reference placement. |
| Examples | Illustrate each applicable outcome without becoming tool-execution instructions. |
| Completeness manifest | Identify all mandatory contract components and their expected version/content digest. |

Illustrative team contract, not a new HTTP API schema:

```json
{
  "profile": "atlas-operations",
  "version": "1",
  "format": "json",
  "requiredFields": ["status", "summary", "details", "nextAction"],
  "allowedStatus": ["completed", "partial", "needs_confirmation", "needs_clarification", "cancelled", "no_action"],
  "missingData": "Use null; never invent a value",
  "confirmation": "Preserve the exact requested action and its confirmation question"
}
```

Publish the actual JSON Schema and completeness manifest with this profile. The illustration alone is not a complete schema.

Response requirements may change wording and layout, but cannot override security, business rules, tool schemas, or actual execution results. A required field must never cause the model to invent an identifier, claim a tool ran, or change a failed action into success. Handle incompatible requirements as a described contract conflict.

### Complete retrieval is required

Semantic snippets are adequate for optional examples; mandatory schemas must be complete. A low `chunk_top_k` or token budget can omit required fields even when retrieval succeeds. Raising the budget alone is not a completeness check, and `chunk_top_k=1` does not prove that a full contract fits in one chunk.

Implementation should:

1. Publish a compact, self-contained contract with a trusted configured version/digest or an equivalent authoritative manifest. If chunked, identify and assemble every mandatory part in order and verify the resulting contract.
2. Reject missing parts, mixed versions, invalid schemas, wrong profiles, and truncation before starting tools. Retrieve only the contract's required parts; do not fetch entire unrelated domain documents.
3. Use distinct indexed basenames, such as `atlas-response-structure-v1.md` and `billing-response-structure-v1.md`. Different directories containing `response-structure.md` are insufficient with the client's current basename matching.
4. If the existing retrieval endpoint cannot reliably supply a complete verified contract, add/verify an exact-source retrieval capability before promising mandatory enforcement. Do not assume the supplied endpoint supports document-ID filtering. Keep the canonical contract in an authoritative exact lookup and use GraphRAG for examples if necessary.

Perform the same contract checks at startup for configured mandatory profiles. Do not silently accept a partially retrieved schema or fall back to an unrelated team's profile.

## Middleware registration and execution

Add the enum entry after `SKILLS`:

```java
RESPONSE_STRUCTURE("response-structure", "Response structure")
```

In `HarnessConfiguration`, keep validating source mappings for every category. Register `ResponseStructureMiddleware` once for `RESPONSE_STRUCTURE`; register the existing generic middleware for the other six. Avoid duplicate ownership/retrieval of the new category. Keep the existing acting-review category set unchanged.

Use an explicit priority of `-525` for the new middleware. AgentScope's larger priorities wrap smaller priorities. The relevant nesting becomes:

```text
AgentDiagnosticsMiddleware (-500)
  ResponseStructureMiddleware (-525)
    ConfirmationMiddleware (-550)
      Existing GraphRAG middleware (-600 ... -605)
        ToolInstructionReviewer (-900)
          ToolLoggingMiddleware (-1000)
            SDK lifecycle
```

This places response rendering outside confirmation early returns and inside diagnostics, so diagnostics can observe the delivered result or formatting failure. Relying on the new enum's generic ordinal order (`-606`) would place it inside confirmation and miss short-circuited replies.

### `onAgent`: preflight and final response

1. Use deferred reactive work to resolve the allowed profile and retrieve/validate its complete contract before delegating to `next.apply(input)`. Supply a deterministic profile/source/version lookup context to the shared client's retrieval call, which currently requires a nonblank message and appends it to the query. Do not retrieve mandatory structure using a bare "Yes" or overwrite the conversation's `InstructionRequest`; the other categories still need the actual resolved task.
2. Cache the contract in the turn context. The SDK's normal state loading happens inside its lifecycle; do not assume loaded conversation state is already available at this outer hook. Use the existing store-backed services if preflight needs durable profile state.
3. Delegate the original `AgentInput` unchanged. Confirmation resolution and the ordinary reasoning/tool loop proceed normally.
4. Inspect downstream events with ordered asynchronous composition, such as `concatMap`. Pass non-final events unchanged; handle only the current top-level call's `AgentResultEvent`. Do not rewrite child-agent results or internal review responses.
5. Validate the final content against the selected outcome's contract. Render deterministically when the answer already contains the required data. If model-based formatting is necessary, pass the factual result and contract to a bounded, tool-free formatter.
6. Produce the replacement result using the SDK's immutable message/content APIs. Preserve message identity, relevant metadata, generation reason, usage, confirmation information, and any supported non-text content.
7. Return exactly one final result. Never call `agent.call()` recursively or replay tools to repair presentation.

Errors propagated as exceptions are not successful result events. Preserve the application's existing ProblemDetail/error handling; do not convert an execution failure into a successful formatted answer.

### `onReasoning`: initial guidance

Read the cached contract and insert its presentation guidance among the leading system messages in a copy of `ReasoningInput`. Preserve tools and model options when constructing the enriched input and delegate once. Do not accumulate these instructions in persisted conversation history.

Existing category middleware subsequently enriches the input and stores the combined reasoning snapshot for the reviewer. Preserve that behavior so the reviewer does not lose any instructions. Response formatting must not modify the separate JSON protocols used by confirmation classification or tool review, which call the model directly.

### Strictness and model use

Prompting alone is a soft formatting preference. For JSON profiles, validate with an application-side JSON Schema validator; for Markdown/text, validate the team's explicit required sections and deterministic rules. Schema validation checks shape, not factual accuracy.

The installed SDK provides `ResponseFormat.jsonSchema(...)` and `jsonObject()`. Use JSON Schema output on a dedicated formatter call when the configured model/provider supports it; verify the actual gateway's capability. JSON mode alone guarantees neither required fields nor their types. Handle refusal, incomplete output, and provider errors explicitly. These distinctions follow the [OpenAI Structured Outputs documentation](https://developers.openai.com/api/docs/guides/structured-outputs).

Bound formatting to one tool-free model call after local validation fails; validate its result again. Do not retry the action. Set a stage timeout within the existing total call deadline, with no controller change. Prefer deterministic assembly for action status, IDs, confirmation targets, and other fields available directly from trusted results.

If formatting still fails, emit a typed response-structure failure with a plain-language description and whether actions already executed. Do not silently deliver invalid content under a mandatory contract. A post-execution presentation failure cannot roll back a completed external action; diagnostics and recovery must make this distinction visible.

## Confirmation and conversation memory

Include confirmation, rejection/cancellation, clarification, and direct-return outcomes in every applicable profile. Formatting must preserve the exact requested action, target, and question so a later confirmation remains correctly bound to the pending action.

Transforming an outgoing `AgentResultEvent` does not prove that the SDK persisted the transformed content. Treat memory consistency as an implementation requirement:

- Verify the installed SDK's final-event/state-save order in an integration test before choosing a persistence hook.
- Preserve canonical factual/tool/confirmation messages for execution and confirmation resolution.
- Persist the delivered representation and contract version alongside the canonical message, keyed by message ID and the existing user/session scope, using the existing durable-store infrastructure. If updating conversation state is necessary, use the store's supported concurrency controls and account for SDK state saving; do not race or blindly overwrite its state.
- Ensure subsequent turns can associate what the user saw with the canonical action. Do not append duplicate assistant turns or replace tool-call/result records with formatted text.
- Verify a "Yes" after a formatted confirmation still retrieves the pending action from memory, supplies the resolved task to middleware, and executes the action at most once.

## Configuration to add

Add matching entries to `application.yaml` and document them in the environment examples:

```yaml
graphrag:
  sources:
    response-structure: ${GRAPHRAG_RESPONSE_STRUCTURE_SOURCE:response-structure.md}
  queries:
    response-structure: ${GRAPHRAG_RESPONSE_STRUCTURE_QUERY:}
```

Also add `graphrag.retrieval.response-structure` with the same override/inheritance pattern as every existing category:

| Proposed environment variable | Default |
| --- | --- |
| `GRAPHRAG_RESPONSE_STRUCTURE_SOURCE` | `response-structure.md` |
| `GRAPHRAG_RESPONSE_STRUCTURE_QUERY` | Empty; use the shared query template |
| `GRAPHRAG_RESPONSE_STRUCTURE_MODE` | Shared `graphrag.mode` (currently `naive`) |
| `GRAPHRAG_RESPONSE_STRUCTURE_TOP_K` | Shared `graphrag.top-k` (currently `20`) |
| `GRAPHRAG_RESPONSE_STRUCTURE_CHUNK_TOP_K` | Shared `graphrag.chunk-top-k` (currently `32`) |
| `GRAPHRAG_RESPONSE_STRUCTURE_MAX_ENTITY_TOKENS` | Shared `graphrag.max-entity-tokens` (currently `2000`) |
| `GRAPHRAG_RESPONSE_STRUCTURE_MAX_RELATION_TOKENS` | Shared `graphrag.max-relation-tokens` (currently `2000`) |
| `GRAPHRAG_RESPONSE_STRUCTURE_MAX_TOTAL_TOKENS` | Shared `graphrag.max-total-tokens` (currently `12000`) |
| `GRAPHRAG_RESPONSE_STRUCTURE_ENABLE_RERANK` | Shared `graphrag.enable-rerank` (currently `true`) |
| `GRAPHRAG_RESPONSE_STRUCTURE_INCLUDE_REFERENCES` | Shared `graphrag.include-references` (currently `true`) |
| `GRAPHRAG_RESPONSE_STRUCTURE_INCLUDE_CHUNK_CONTENT` | Shared `graphrag.include-chunk-content` (currently `true`) |

These variables are implemented. All retrievals use the shared `GraphRagInstructionClient` so query construction, request fields, timeouts, source filtering, and payload logging stay consistent. No middleware constructs an independent HTTP request with different defaults.

The source's team/version identity and completeness manifest are separate from retrieval budgets. Finalize their binding with the profile resolver rather than attempting to encode profile authorization in `top_k` or the user's query.

## Diagnostics

Extend existing diagnostics with stage `response_structure` and human-readable explanations. Record correlation/session IDs, selected profile/source/version, hook, cache hit, retrieved chunk IDs/count, contract validation outcome, rendering path, duration, formatter-call count, and whether tool execution had already occurred.

Proposed diagnostic codes and descriptions:

| Code | Example description |
| --- | --- |
| `RESPONSE_PROFILE_UNRESOLVED` | No allowed response profile is configured for the caller's team. |
| `RESPONSE_CONTRACT_INCOMPLETE` | Required schema part `confirmation-v1` was absent from retrieved chunks. |
| `RESPONSE_CONTRACT_INVALID` | Profile version 3 contains an invalid JSON Schema at the reported schema path. |
| `RESPONSE_CONTRACT_CONFLICT` | A presentation requirement requests a value prohibited by the applicable policy; identify both sources/rules. |
| `RESPONSE_VALIDATION_FAILED` | Required field `status` is missing, or its observed type/value differs from the selected schema. |
| `RESPONSE_FORMATTING_FAILED` | The tool-free formatter returned incomplete output; action execution had already completed. |

Log descriptions and safe field-level evidence alongside codes. Never label every schema failure as a policy conflict. Include policy evidence only when actually available, and keep raw conversations, secrets, and complete tool results behind the existing opt-in payload logger. Do not request or log private reasoning.

## Implementation sequence

1. **Category and configuration:** append the enum, add source/query/retrieval entries, define the profile/contract model, and update documentation describing the category count. Keep `ChatController` untouched.
2. **Verified contract loading:** reuse the client, implement profile resolution and complete-contract validation, and extend startup validation with readable failures.
3. **Middleware wiring:** register the dedicated middleware at `-525`, exclude the new category from generic registration, implement preflight plus `onReasoning`, and retain existing tool-policy routing.
4. **Final response enforcement:** wrap top-level final events, add deterministic rendering/local validation and bounded tool-free formatting, and preserve exceptions and execution outcomes.
5. **Memory and confirmation integration:** verify lifecycle timing, persist the delivered view/version with canonical-message association, and prove confirmation continuity and concurrency isolation.
6. **Diagnostics and rollout:** add described failures/metrics, update environment examples and operator documentation, and publish/index valid response contracts before deploying the seventh required category.

When GraphRAG is enabled, the proposed category is required, consistently with the current source-validation model. Existing deployments must publish the new source and pass startup checks before rollout. When GraphRAG is disabled, this GraphRAG-backed middleware is not registered. Do not silently disable a mandatory profile after retrieval failure.

## Validation and acceptance criteria

Implementation tests should verify behavior, not just enum presence:

- Configuration/startup tests cover seven source mappings, source/query overrides, inherited and overridden retrieval settings, and readable failures for missing/incomplete contracts.
- Inspect the actual outgoing GraphRAG request for the new category and assert all ten fields and the expected source/profile context. No middleware bypasses the client.
- Middleware tests prove both relevant hooks run, only one contract snapshot is loaded per turn, and existing acting-review categories remain unchanged.
- Integration tests prove the `-525` wrapper formats ordinary final answers, direct-return confirmation questions, and confirmation cancellation without rerunning tools.
- Two profiles produce different layouts from the same factual result; wrong/mixed profile chunks are rejected; users/sessions cannot leak cached contracts across turns.
- Validate JSON schemas, required text sections, missing/null fields, invalid schema, truncation, refusal, formatter timeout, one formatting attempt, and format failure after a successful tool call.
- Confirm that delivered formatting preserves action outcomes, identifiers, confirmation meaning, final-message metadata, and canonical/delivered memory association.
- Verify that existing errors keep their error HTTP behavior and that `ChatResponse.reply` remains a string. Assert no changes to `ChatController`.
- Update category-count assumptions in `GraphRagStartupCheckTest`, `GraphRagPropertiesTest`, `GraphRagInstructionMiddlewareTest`, `HarnessMcpIntegrationTest`, and `ConfirmationFlowTest`; inspect `PendingToolRecoveryTest` for enum-based registration. Do not mechanically replace unrelated numeric constants.
- Add focused `ResponseStructureMiddlewareTest` and contract/profile validation tests, then run the relevant existing confirmation, diagnostics, GraphRAG, and MCP integration suites.

Acceptance: a team can change its versioned knowledge-base response contract without Java/controller changes; the next turn uses the published valid version; required structure is validated; confirmation flows remain functional; incomplete contracts fail before actions; any later formatting failure clearly states whether actions already ran.

Future streaming endpoints need an additional delivery design: forwarding unformatted text deltas before replacing the final event would expose inconsistent output. The current controller waits for a final result, so streaming UI changes are outside this plan.

## Research references

- [AgentScope Java 2.0.5 documentation](https://java.agentscope.io/v2.0.5/en/docs): version-specific middleware stages and lifecycle context. Hook signatures, message APIs, and ordering were also checked against the project's installed SDK and current middleware.
- [OpenAI Structured Outputs](https://developers.openai.com/api/docs/guides/structured-outputs): JSON Schema output versus JSON mode; provider capability, refusal/incomplete-output handling, and application validation considerations.

Implementation and validation are recorded in the repository changes accompanying this plan.
