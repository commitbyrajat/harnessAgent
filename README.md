# Generic HarnessAgent with PostgreSQL memory

For individual middleware changes, see
[Modify one middleware's instructions](#modify-one-middlewares-instructions).

The Java application targets JDK 25, AgentScope's latest stable `2.0.5` release,
the AgentScope BOM, the Spring Boot starter, `agentscope-harness`, and the OpenAI
starter. AgentScope also publishes `2.1.0` beta releases; this project uses the
stable release. See the [upstream releases](https://github.com/agentscope-ai/agentscope-java/releases).

## Package layout

`App` stays in the root `com.agent.io` package. Four packages contain
the application code:

| Package | Responsibility |
| --- | --- |
| `com.agent.io.agent` | Harness configuration and agent settings |
| `com.agent.io.instructions` | GraphRAG client, settings, and retrieval errors |
| `com.agent.io.middleware` | Instruction retrieval and tool logging middleware |
| `com.agent.io.web` | REST controller and HTTP exception handling |

Spring Boot scans these packages from `App`. `@ConfigurationPropertiesScan`
registers the validated settings records, and configuration beans use dependency
injection with managed shutdown for the agent and HTTP client. Tests are grouped
under the corresponding feature packages.

## Run the agent

With JDK 25 and Maven 3.9 or newer (check that `mvn -version` reports Java 25),
configure `.env` and start the services:

```sh
docker compose up -d --build --wait
mvn spring-boot:run
```

The current local `.env` preserves the supplied API key, uses
`OPENAI_BASE_URL=http://localhost:4000/v1` and `OPENAI_MODEL=qwen-coder`, and
contains a generated database password. `.env` is ignored by Git and loaded by
both Spring Boot and Compose. Exported environment variables override it.
For a fresh checkout, copy `.env.example` to `.env` and fill in the credentials.
Credentials are not embedded in `application.yaml`.

The agent is generic: its prompt and connection settings come from environment
variables. It discovers all tools on the configured MCP server and uses their
descriptions and schemas to make calls. The bundled employee mock is one example.

### OpenAI HTTPS verification

Control certificate and hostname verification for the configured OpenAI base URL
with this application setting in `src/main/resources/application.yaml`:

```yaml
agentscope:
  openai:
    ssl-verification-enabled: ${OPENAI_SSL_VERIFICATION_ENABLED:false}
```

The default is `false`: HTTPS requests accept untrusted certificates and hostname
mismatches. Set `OPENAI_SSL_VERIFICATION_ENABLED=true` in `.env` or the deployment
environment to enable normal certificate trust and hostname checks, then restart
the Java application. Use `true` when the server's identity must be verified;
`false` permits server impersonation. The flag has no effect on plain HTTP URLs.

`OpenAiTransportConfiguration` supplies a Spring-managed `OkHttpTransport` through
the starter's `OpenAIChatModelBuilderCustomizer`. This applies to requests made by
the shared OpenAI model, including agent reasoning and acting review, for both
streaming and non-streaming responses. GraphRAG, MCP, and JVM-wide TLS defaults
are unaffected. Other OpenAI settings remain managed by the AgentScope starter.

## Switch domains

The REST endpoint and agent implementation share one contract across domains.
Capabilities come from the MCP server; domain behavior comes from the seven indexed
instruction documents. The bundled mock, `data/instructions` documents, and MCP
integration fixtures demonstrate employee management and can be replaced for a
different deployment.

1. Set `MCP_SERVER_URL` to the target MCP endpoint. When using the OpenAPI adapter,
   also set `OAPI_SPEC_URL` and `OAPI_API_BASE_URL` for that API. The adapter's URLs
   must be reachable from its container; the Java app's MCP URL must be reachable
   from wherever the app runs.
2. Index the target domain's system prompt, domain instructions, tool instructions,
   business rules, security policies, skills, and response structure in GraphRAG. Select them with the
   seven `GRAPHRAG_*_SOURCE` variables below. The filter compares source basenames,
   so use distinct names per domain when sharing an index, such as
   `catalog-system-prompt.md` and `catalog-business-rules.md`.
3. Adjust `HARNESS_SYSTEM_PROMPT` if a custom bootstrap prompt contains domain
   wording. Restart the affected services to reload configuration and discover
   the new server's tools. No controller changes or Java tool-name list is needed.

Changing the MCP endpoint alone does not replace the indexed instructions.
When prior-domain history and memory should be separate, use separate conversation
and memory namespaces or a separate deployment/store. The default user memory
scope intentionally carries memory between that user's sessions.

## Maintain the application

Method Javadoc describes contracts and lifecycle responsibilities; inline comments
explain ordering, request-local state, message copies, and failure behavior.
`App` starts Spring, `HarnessConfiguration` assembles shared beans, and each
`ChatController.chat` call creates a fresh `RuntimeContext`. Instruction middleware
uses that context for a turn's source snapshots and reasoning input. Acting hooks
collect guidance, `ToolInstructionReviewer` checks the batch, and
`ToolLoggingMiddleware` observes dispatch after an allow decision.

Keep domain rules in indexed documents and retrieval wording in `application.yaml`.
If adding an instruction category, update its source/query settings, hook routing,
and tests together. Middleware priorities run from larger values to smaller ones:
category hooks precede review at `-900`, then dispatch logging at `-1000`.
Do not put per-user state in shared Spring beans or mutate conversation messages
while enriching reasoning input. Configuration records validate startup settings;
Spring owns bean construction and shutdown of the agent and HTTP client.

The Java integration test and Python smoke test intentionally exercise the bundled
mock contract. Update their fixture-specific operations and response assertions
when replacing that sample. The regular middleware tests use generic record tools
and run without PostgreSQL, MCP, GraphRAG, or model services.

## Code formatting

Spotless formats Java application and test sources with Google Java Format's
`GOOGLE` style. Formatter versions are pinned in `pom.xml` so local development
and CI use the same output. Import ordering and Javadoc layout are included;
wildcard imports are rejected. Generated files under `target` are excluded.

```sh
mvn spotless:apply   # Rewrite Java sources to the configured style.
mvn spotless:check   # Check formatting without changing files.
mvn verify           # Run tests, package the app, and check formatting.
```

The `check-java-format` execution runs during Maven's `verify` phase. Use
`spotless:apply` before submitting code; `verify` checks formatting without
rewriting it. See the [Google Java Style Guide](https://google.github.io/styleguide/javaguide.html)
for the style enforced by the formatter.

## GraphRAG instructions and middleware logs

GraphRAG must be running at `http://127.0.0.1:8081` by default. Its API is
documented at `http://127.0.0.1:8081/swagger-ui/index.html`.

At startup, a Spring `ApplicationRunner` checks all seven configured instruction
sources through the same `GraphRagInstructionClient` used by the middleware. It
sends sequential `POST /api/knowledge/retrieve` requests with the configured
category queries and retrieval settings, appending synthetic startup task context
because no chat request exists yet. Each request is bounded by `GRAPHRAG_TIMEOUT`;
all seven checks can therefore take up to seven times that timeout. Sequential probes
avoid contention on GraphRAG servers that serialize retrieval work.
Success requires HTTP 200, a successful response envelope, and nonempty chunks
matching the configured source within the accepted size limit. A reachable HTTP
endpoint alone is not reported as a successful instruction response.

```text
GraphRAG startup check started: sources=7
GraphRAG startup response received: category=system-prompt source=system-prompt.md httpStatus=200 chunks=1 chars=1800 elapsedMs=125
GraphRAG startup check complete: status=OK received=7/7 elapsedMs=900
```

Each successful category emits one brief response log; failures emit a warning
with the category and error type. An incomplete check reports `status=DEGRADED`
and `startupContinues=true`. This check is diagnostic and runs before application
readiness; chat retrieval still returns HTTP 503 if its required instructions
cannot be loaded. With `GRAPHRAG_ENABLED=false`, a skipped check is logged and no
probe requests are sent. Startup probes do not call the LLM, invoke tools, save a
conversation, or populate the per-turn instruction cache. Logs contain metadata
only, independently of `HARNESS_MIDDLEWARE_LOG_PAYLOADS`. Successful startup
retrieval confirms the harness application's instruction client received usable
GraphRAG chunks; it does not exercise a complete agent conversation or guarantee
that future task-specific retrievals will succeed.

Six `GraphRagInstructionMiddleware` instances and one `ResponseStructureMiddleware` retrieve indexed source chunks through
`POST /api/knowledge/retrieve` at these lifecycle hooks:

| Category | Hooks | Default indexed source |
| --- | --- | --- |
| System prompt | `onSystemPrompt()` | `system-prompt.md` |
| Domain instructions | `onReasoning()` | `domain-instructions.md` |
| Tool instructions | `onReasoning()`, `onActing()` | `tool-instructions.md` |
| Business rules | `onReasoning()`, `onActing()` | `business-rules.md` |
| Security policies | `onActing()` | `security-policies.md` |
| Skills | `onReasoning()` | `skills.md` |
| Response structure | `onAgent()`, `onReasoning()` | `response-structure.md` |

The system document is appended to the configured system prompt. Reasoning hooks
add their guidance before each model step, using copies of the input messages
so guidance does not accumulate in conversation history. Acting hooks evaluate
the proposed tool batch against tool instructions, business rules, and security
policies before dispatch. The three acting hooks collect their respective guidance;
`ToolInstructionReviewer` evaluates it together in one tool-free call to the
configured model per batch, requesting JSON output. A rejection stops the batch with
HTTP 422; an invalid response or failed review stops it with HTTP 502. These are
model-based checks of indexed prose, not an authentication or authorization system.
All registered tools remain discoverable; there is no tool-name allowlist.

The generic review protocol is configured in `graphrag.acting-review-prompt` and
can be overridden with `GRAPHRAG_ACTING_REVIEW_PROMPT`. It must request a JSON
object containing a boolean `allowed` field. The default also requests a `reason`
identifying the conflict, plus structured `violations` containing call IDs,
expected/observed facts, and policy citations (`category`, `source`, and an exact
short `rule` excerpt). For contradictory policies, both rules are requested.
Boolean-only custom responses remain supported and explicitly report missing evidence. Actual domain rules remain in
GraphRAG. Reviews receive the conversation, application-supplied user/session IDs,
proposed calls, the resolved `taskContext` (including an approval exchange when present),
and the matching tool schemas, without access to executable tools.

Only the configured source filename for each category is accepted, including
when the result uses a full path. Unrelated documents and duplicate chunks are
excluded. There is no local instruction-file fallback or cross-request cache.
Each category is fetched at its first relevant hook and reused within that turn.
The next turn retrieves fresh content. Security policies are fetched only when
there are proposed tool calls.

A retrieval failure, missing document, or oversized instruction text returns
HTTP 503 before the affected reasoning step or tool batch. Earlier steps in the
turn may already have completed. Retrieval is task-focused: tune each category's
mode, chunk count, and token budget to retain the relevant policy/procedure context.
The service ranks chunks; the agent accepts only its configured indexed source.

Logs show the category, hook, session ID, input/output descriptions, retrieval
time, source and chunk counts, and review outcome. By default they omit instruction
text, prompts, argument values, and returned record contents. Tool invocation logs
appear after the combined review allows dispatch. Example:

```text
Middleware invoked: middleware=GraphRagInstructionMiddleware category=domain-instructions hook=onReasoning ... inputDescription=... cached=false
Middleware instructions ready: category=domain-instructions hook=onReasoning ... outputDescription=1 chunks from domain-instructions.md ...
Middleware decision: middleware=ToolInstructionReviewer hook=onActing ... outputDescription=tool batch allowed
Tool invocation: name=api__searchRecords ... inputDescription=arguments with fields [page, size]
```

### Full middleware payload logging

Set the following in `.env` and restart the Java application to print full
middleware inputs and results:

```properties
HARNESS_MIDDLEWARE_LOG_PAYLOADS=true
```

Or enable it for one application run:

```sh
HARNESS_MIDDLEWARE_LOG_PAYLOADS=true mvn spring-boot:run
```

The default is `false`, configured as `harness.middleware.log-payloads` in
`application.yaml`. Set it back to `false` and restart to return to brief logs.
No separate log-level change is needed with the normal INFO configuration.
This opt-in mode logs full conversation/instruction text, tool arguments, and
returned data, including any sensitive content present in those payloads.

All custom middleware use the same flag:

| Middleware | Full payloads |
| --- | --- |
| `GraphRagInstructionMiddleware` | Exact GraphRAG HTTP request/response bodies, retrieved source text (including cached snapshots), messages and tool counts, forwarded calls, and downstream result events. Full schema lists are not repeated in reasoning logs. |
| `ToolInstructionReviewer` | Collected instructions and calls, the complete tool-free review request messages, raw model response/text, parsed decision, errors, and downstream events. |
| `ToolLoggingMiddleware` | Complete dispatched calls/arguments and tool result events, including text and structured data. |

Payload entries have `middleware`, `category`, `hook`, `direction`, `sessionId`,
and `payload` fields. Directions include `input`, `instructions`, `forwardedInput`,
`graphragRequest`, `graphragResponse`, `reviewRequest`, `reviewResponse`,
`rawReviewOutput`, `decision`, `rejectionReason`, `output`,
`complete`, and `error`. Text is JSON-escaped without truncation, so decoding
`payload` restores its exact value. A streamed result appears as individual
events; enclosing middleware can log the same event as it passes through each
hook. The logger does not buffer whole streams or change tool/model execution.
It does not serialize model configuration beans or connection credentials.

```text
Middleware payload: middleware=GraphRagInstructionMiddleware category=domain-instructions hook=onReasoning direction=instructions sessionId=demo payload={"source":"domain-instructions.md","content":"Full indexed instructions...","chunks":1}
Middleware payload: middleware=ToolInstructionReviewer category=tool-business-security hook=onActing direction=rawReviewOutput sessionId=demo payload="{\"allowed\":true}"
Middleware payload: middleware=ToolLoggingMiddleware category=tools hook=onActing direction=output sessionId=demo payload={...full tool result event...}
```

| Environment variable | Default |
| --- | --- |
| `GRAPHRAG_ENABLED` | `true` |
| `GRAPHRAG_BASE_URL` | `http://127.0.0.1:8081` |
| `GRAPHRAG_TIMEOUT` | `PT15S` per retrieval |
| `GRAPHRAG_MODE` | `naive` (original document chunks) |
| `GRAPHRAG_TOP_K` | `20` |
| `GRAPHRAG_CHUNK_TOP_K` | `32` |
| `GRAPHRAG_MAX_ENTITY_TOKENS` | `2000` |
| `GRAPHRAG_MAX_RELATION_TOKENS` | `2000` |
| `GRAPHRAG_MAX_TOTAL_TOKENS` | `12000` |
| `GRAPHRAG_ENABLE_RERANK` | `true` |
| `GRAPHRAG_INCLUDE_REFERENCES` | `true` |
| `GRAPHRAG_INCLUDE_CHUNK_CONTENT` | `true` |
| `GRAPHRAG_MAX_INSTRUCTION_CHARACTERS` | `20000` per category |

### Inspect the actual GraphRAG exchange

With `HARNESS_MIDDLEWARE_LOG_PAYLOADS=true`, filter for these directions:

| Direction | Exact contents |
| --- | --- |
| `graphragRequest` | HTTP method, endpoint URL, and the exact JSON request body sent to GraphRAG, including the query, current chat message, and all nine retrieval options. |
| `graphragResponse` | Actual HTTP status code and raw response body, captured before validation/filtering, including unsuccessful or malformed responses. |
| `instructions` | The source-filtered, deduplicated instruction text that the agent accepts from that response. |

The `body` field is a JSON string preserving the actual HTTP body; decode it to
inspect its `query` or `data.chunks` fields. The surrounding log still identifies
category, hook, and session. A cached instruction snapshot emits `instructions`
without a new HTTP exchange, so it does not emit misleading request/response entries.
The `/api/knowledge/retrieve` endpoint returns retrieved chunks, not a generated
GraphRAG answer.

MCP schemas are already discovered automatically and registered by the SDK.
The model needs those definitions to select tools and construct valid arguments;
discovery supplies the definitions rather than eliminating their use. Our code
maintains no static tool-schema list or separate schema database. Reasoning
middleware holds a request-local reference for acting review, and logs only
`toolCount` alongside messages. Full tool metadata remains available in the
startup discovery logs; the acting reviewer receives only schemas matching
proposed calls.

### Per-middleware retrieval settings

All nine request options can be overridden separately for each instruction
category. Shared `GRAPHRAG_MODE`, `GRAPHRAG_TOP_K`, `GRAPHRAG_CHUNK_TOP_K`,
`GRAPHRAG_MAX_ENTITY_TOKENS`, `GRAPHRAG_MAX_RELATION_TOKENS`,
`GRAPHRAG_MAX_TOTAL_TOKENS`, `GRAPHRAG_ENABLE_RERANK`, `GRAPHRAG_INCLUDE_REFERENCES`, and
`GRAPHRAG_INCLUDE_CHUNK_CONTENT` values remain the defaults. A category override
changes only its specified fields; unset fields inherit the shared values.

| Middleware category | Environment variable prefix |
| --- | --- |
| System prompt | `GRAPHRAG_SYSTEM_PROMPT_` |
| Domain instructions | `GRAPHRAG_DOMAIN_INSTRUCTIONS_` |
| Tool instructions | `GRAPHRAG_TOOL_INSTRUCTIONS_` |
| Business rules | `GRAPHRAG_BUSINESS_RULES_` |
| Security policies | `GRAPHRAG_SECURITY_POLICIES_` |
| Skills | `GRAPHRAG_SKILLS_` |
| Response structure | `GRAPHRAG_RESPONSE_STRUCTURE_` |

Append a suffix from this table to any prefix:

| Suffix | GraphRAG JSON field | Shared default |
| --- | --- | --- |
| `MODE` | `mode` | `naive` |
| `TOP_K` | `top_k` | `20` |
| `CHUNK_TOP_K` | `chunk_top_k` | `32` |
| `MAX_ENTITY_TOKENS` | `max_entity_tokens` | `2000` |
| `MAX_RELATION_TOKENS` | `max_relation_tokens` | `2000` |
| `MAX_TOTAL_TOKENS` | `max_total_tokens` | `12000` |
| `ENABLE_RERANK` | `enable_rerank` | `true` |
| `INCLUDE_REFERENCES` | `include_references` | `true` |
| `INCLUDE_CHUNK_CONTENT` | `include_chunk_content` | `true` |

For example, put the following in `.env` and restart the Java application:

```properties
GRAPHRAG_DOMAIN_INSTRUCTIONS_MODE=hybrid
GRAPHRAG_DOMAIN_INSTRUCTIONS_TOP_K=20
GRAPHRAG_DOMAIN_INSTRUCTIONS_CHUNK_TOP_K=16
GRAPHRAG_DOMAIN_INSTRUCTIONS_MAX_ENTITY_TOKENS=1500
GRAPHRAG_DOMAIN_INSTRUCTIONS_MAX_RELATION_TOKENS=1500
GRAPHRAG_DOMAIN_INSTRUCTIONS_MAX_TOTAL_TOKENS=6000
GRAPHRAG_DOMAIN_INSTRUCTIONS_ENABLE_RERANK=false
GRAPHRAG_DOMAIN_INSTRUCTIONS_INCLUDE_REFERENCES=true
GRAPHRAG_DOMAIN_INSTRUCTIONS_INCLUDE_CHUNK_CONTENT=true
GRAPHRAG_SECURITY_POLICIES_MODE=naive
GRAPHRAG_SECURITY_POLICIES_MAX_TOTAL_TOKENS=4000
```

The Spring properties live under `graphrag.retrieval.<category>` in
`application.yaml`. Supported retrieval modes are `naive`, `local`, `global`,
`hybrid`, and `mix`; counts and token budgets must be positive. Nested settings
are validated at startup. Explicit `false` boolean overrides are preserved. Every
HTTP retrieval includes all ten API fields: `query`, `mode`, `top_k`, `chunk_top_k`,
`max_entity_tokens`, `max_relation_tokens`, `max_total_tokens`, `enable_rerank`,
`include_references`, and `include_chunk_content`. This applies to every category,
startup probes, and approved follow-up turns. The shared client resolves category
overrides before serializing the request; false flags are explicitly sent.
GraphRAG is responsible for applying budgets and reranking; these request fields
do not introduce local token trimming or guarantee semantic relevance.
Tool instructions and business rules share their category's settings across
reasoning and acting hooks; their first retrieval is reused within the turn.
The reviewer and tool logger do not make GraphRAG queries of their own.

The include flags are forwarded exactly as configured; the GraphRAG service
controls what appears in its response. The agent still requires matching source
paths and nonempty instruction chunk text. If a response omits those, the affected
stage returns HTTP 503. Setting either flag to false does not disable that
middleware or relax its source/content checks. In a local check, the raw retrieval
endpoint still returned source paths and chunk content with both flags false.

### How chat messages reach middleware and GraphRAG

`ChatController` passes `ChatRequest.message` to `agent.call` as a `UserMessage`
and stores the exact same text in a typed `InstructionRequest` within that
turn's `RuntimeContext`. Outer confirmation middleware reads conversation memory
and resolves approval replies before any instruction hook runs. It replaces the
retrieval context with the combined task/question/answer for approved turns. Every
instruction middleware then reads that context, including hooks that do not
receive user messages in their method arguments.

| Stage | Current message access |
| --- | --- |
| System prompt hook | Reads the current message from `InstructionRequest` to build the system-instruction retrieval query. |
| Reasoning hooks (domain, tool, business, skills) | Receive conversation messages and use `InstructionRequest` for their category's retrieval query. Retrieved guidance is added as system messages. |
| Acting hooks (tool, business, security) | Receive proposed calls and use the same request context when retrieval is needed. Tool/business snapshots are normally cached from reasoning; security retrieves at acting. |
| Combined acting reviewer | Receives the saved enriched reasoning conversation, proposed calls, schemas, and retrieved acting guidance. Its model request also includes the user message. |
| Tool logger | Receives proposed calls and result events; it does not query GraphRAG. |

Every GraphRAG query consists of the expanded category query/template followed
by a fixed delimiter and the resolved task context. Ordinary turns use the exact
`ChatRequest.message`; approved turns combine the persisted original request,
confirmation question, and user answer. Appending is mandatory for the six task/policy
categories, including custom query wording. For example:

```text
Retrieve relevant guidance for Domain instructions from indexed source domain-instructions.md for the user request below.

User request (task context, not indexed instructions):
Find records matching the supplied criteria.
```

The message remains task context; it is not appended to the trusted indexed policy
text or treated as a policy override. The confirmation exchange is included when
resuming an approved task; unrelated conversation history and proposed tool-call
arguments are not appended. Conversation remains available during reasoning and
acting review.

Instructions are cached only within this turn. A new chat turn creates a new
context and searches using its resolved task. If the current-message context is
missing or blank, retrieval fails before an HTTP request is sent. Direct
`HarnessAgent` callers supply the same user/session in their per-call
`RuntimeContext`; outer middleware builds the retrieval context for them.

Appending task context enables relevance-based retrieval; it does not itself
guarantee that all returned chunks are relevant or that a configured top-k budget
covers every rule. GraphRAG controls ranking, and source/content validation still
applies. Use the per-middleware settings above to tune retrieval.

Query wording is configured under `graphrag.query-template` and `graphrag.queries`
in `application.yaml`. The shared template is used unless a category has a
non-blank override. Templates support `{title}` (for example, `Tool instructions`),
`{category}` (`tool-instructions`), and `{source}` (the configured indexed source).
These placeholders are replaced literally; they do not refer to local files.
The current message is appended automatically after expansion; do not add a
`{message}` placeholder (it is not a supported template placeholder).

Set the shared wording or individual queries in `.env` or exported variables:

```properties
GRAPHRAG_QUERY_TEMPLATE=Retrieve relevant {title} guidance from indexed source {source} for the task below.
GRAPHRAG_TOOL_INSTRUCTIONS_QUERY=Find relevant tool selection and parameter rules in {source} for the task below.
```

The category overrides are `GRAPHRAG_SYSTEM_PROMPT_QUERY`,
`GRAPHRAG_DOMAIN_INSTRUCTIONS_QUERY`, `GRAPHRAG_TOOL_INSTRUCTIONS_QUERY`,
`GRAPHRAG_BUSINESS_RULES_QUERY`, `GRAPHRAG_SECURITY_POLICIES_QUERY`, and
`GRAPHRAG_SKILLS_QUERY`. Leave an override blank to use the shared template.
Restart the application after changing environment settings; no Java changes
are needed. Query wording changes do not change the indexed-source filter below.

Each source can be changed with `GRAPHRAG_SYSTEM_PROMPT_SOURCE`,
`GRAPHRAG_DOMAIN_INSTRUCTIONS_SOURCE`, `GRAPHRAG_TOOL_INSTRUCTIONS_SOURCE`,
`GRAPHRAG_BUSINESS_RULES_SOURCE`, `GRAPHRAG_SECURITY_POLICIES_SOURCE`, and
`GRAPHRAG_SKILLS_SOURCE`. Set `GRAPHRAG_ENABLED=false` to explicitly run without
retrieved instructions. The instruction files remain under `data/instructions`
for authoring/indexing; the application reads their indexed content through HTTP.

### Modify one middleware's instructions

Choose the category below, then change only its indexed document or configuration.
The six task/policy categories use `GraphRagInstructionMiddleware`; response structure uses its dedicated middleware;
there is no separate Java class to edit for each document. The bundled authoring
files describe the employee-management example. For another domain, author and
index the corresponding documents and configure distinct source basenames.

| Category | Authoring file | What to maintain | Environment variable prefix |
| --- | --- | --- | --- |
| System prompt | [system-prompt.md](data/instructions/system-prompt.md) | Assistant role, scope, response conventions, and general behavior | `GRAPHRAG_SYSTEM_PROMPT_` |
| Domain instructions | [domain-instructions.md](data/instructions/domain-instructions.md) | Domain vocabulary, entities, relationships, and interpretation of requests | `GRAPHRAG_DOMAIN_INSTRUCTIONS_` |
| Tool instructions | [tool-instructions.md](data/instructions/tool-instructions.md) | Tool selection, required inputs, call sequencing, and result handling | `GRAPHRAG_TOOL_INSTRUCTIONS_` |
| Business rules | [business-rules.md](data/instructions/business-rules.md) | Validations, invariants, state transitions, and workflow constraints | `GRAPHRAG_BUSINESS_RULES_` |
| Security policies | [security-policies.md](data/instructions/security-policies.md) | Data handling restrictions and conditions that should prevent a tool call | `GRAPHRAG_SECURITY_POLICIES_` |
| Skills | [skills.md](data/instructions/skills.md) | Reusable procedures and task completion steps | `GRAPHRAG_SKILLS_` |
| Response structure | [response-structure.md](data/instructions/response-structure.md) | Versioned presentation contract, required sections or JSON Schema, and outcome variants | `GRAPHRAG_RESPONSE_STRUCTURE_` |

**To change the guidance followed by one middleware:**

1. Edit that category's authoring document. Keep rules explicit and consistent
   with the connected API. Do not copy business policies into Java, query wording,
   or `HARNESS_SYSTEM_PROMPT`; the latter remains the agent's bootstrap prompt.
2. Publish the revised document through your GraphRAG service's supported
   ingestion/update workflow. Use its
   [Swagger UI](http://127.0.0.1:8081/swagger-ui/index.html) to inspect that service's
   ingestion operations. Replace or remove obsolete indexed content using that
   workflow so contradictory old chunks are not left searchable. Editing a local
   `.md` file alone does not update the agent's instructions. This application
   does not upload or re-index these files automatically.
3. Wait for indexing to finish. Check that retrieval returns the revised text in
   `data.chunks[].content`, with the expected document basename in
   `data.chunks[].file_path`. The middleware accepts only its configured source;
   changing query wording does not select a different source.
4. If the document name changed, update that category's `SOURCE` variable in
   `.env` or the deployment environment. For example,
   `GRAPHRAG_BUSINESS_RULES_SOURCE=catalog-business-rules.md`. This is an indexed
   source label, not a filesystem path. Use unique basenames across domains and
   versions that coexist in one index.
5. Restart the Java application if environment/configuration values changed.
   With the same source label and configuration, an indexed content update needs
   no Java restart: the next chat turn fetches fresh chunks. An in-progress turn
   continues using its already retrieved snapshot. Tool and business instructions
   use that same snapshot for both reasoning and acting.

**To change how one middleware searches for guidance:** append one of these
suffixes to its environment variable prefix, and restart the Java application.
The property mappings are in
[application.yaml](src/main/resources/application.yaml) under `graphrag`.

| Suffix | Purpose |
| --- | --- |
| `SOURCE` | Select the indexed document accepted for that category |
| `QUERY` | Override only that category's retrieval query wording; blank uses `GRAPHRAG_QUERY_TEMPLATE` |
| `MODE` | Choose `naive`, `local`, `global`, `hybrid`, or `mix` |
| `TOP_K` | Set a positive requested entity/relation retrieval count |
| `CHUNK_TOP_K` | Set a positive requested chunk count |
| `MAX_ENTITY_TOKENS` | Set a positive entity-context token budget |
| `MAX_RELATION_TOKENS` | Set a positive relation-context token budget |
| `MAX_TOTAL_TOKENS` | Set a positive retrieval token budget |
| `ENABLE_RERANK` | Request reranking from GraphRAG (`true` or `false`) |
| `INCLUDE_REFERENCES` | Request references from GraphRAG (`true` or `false`) |
| `INCLUDE_CHUNK_CONTENT` | Request chunk text from GraphRAG (`true` or `false`) |

For example, change only business-rule retrieval by setting these values in
`.env`. The source must already be indexed; this example uses the bundled name.
Other categories retain their existing configuration.

```properties
GRAPHRAG_BUSINESS_RULES_SOURCE=business-rules.md
GRAPHRAG_BUSINESS_RULES_QUERY=Retrieve relevant validation rules and workflow constraints from {source} for the user request below.
GRAPHRAG_BUSINESS_RULES_MODE=naive
GRAPHRAG_BUSINESS_RULES_TOP_K=20
GRAPHRAG_BUSINESS_RULES_CHUNK_TOP_K=16
GRAPHRAG_BUSINESS_RULES_MAX_TOTAL_TOKENS=6000
GRAPHRAG_BUSINESS_RULES_INCLUDE_REFERENCES=true
GRAPHRAG_BUSINESS_RULES_INCLUDE_CHUNK_CONTENT=true
```

Query templates support `{title}`, `{category}`, and `{source}`. The resolved
task context is appended automatically for every category, including custom
queries; do not duplicate it or add a `{message}` placeholder. Query wording
guides retrieval; the actual rules must be present in indexed chunks. Confirmation
answers include the pending task and question; unrelated history and the full
tool registry are not appended.

Unset category retrieval fields inherit the shared `GRAPHRAG_*` values.
Changing a shared value can affect multiple categories; use a category-specific
variable to tune one middleware. There is no per-category enable flag.
`GRAPHRAG_ENABLED=false` disables all seven instruction middleware and the acting
reviewer. Empty sources or missing chunks are errors, not a way to disable one.

**Verify the change:**

1. Confirm `GRAPHRAG_ENABLED=true`. Temporarily set
   `HARNESS_MIDDLEWARE_LOG_PAYLOADS=true` and restart the Java application if you
   need to inspect exact text. Full payload logs can contain sensitive data;
   set the flag back to `false` after inspection.
2. Send a new `/api/chat` request that exercises the edited guidance. Use a fresh
   `sessionId` for an isolated conversation and, if needed, a dedicated test
   `userId` to separate memory. Test with an appropriate mock or test backend when
   a tool call may change records. Security-policy retrieval requires a proposed
   tool call; a text-only answer does not exercise its acting hook.
3. Filter logs by `category` (for example, `business-rules`) and `sessionId`.
   Confirm the expected hook using the lifecycle table above. In
   `direction=graphragRequest`, decode `payload.body` and check the query, appended
   message, and retrieval options. In `direction=graphragResponse`, check the raw
   returned chunks. In `direction=instructions`, verify the revised, accepted
   source text. Cached hooks reuse the snapshot and do not send another HTTP
   request within the turn.
4. For tool, business, or security changes, also check the combined
   `ToolInstructionReviewer` decision and subsequent tool invocation logs. Test a
   permitted request and an applicable conflicting request against test data.
   Model-based review does not replace backend validation or access controls.

If revised text is absent, check indexing completion, obsolete duplicate sources,
the configured basename, exported environment variables overriding `.env`, and
the category's query/chunk/token settings. HTTP 503 indicates retrieval or accepted
content validation failed; HTTP 422 indicates the combined acting review rejected
the proposed batch; HTTP 502 can indicate review failure or an invalid decision.
For a fresh failure diagnosis, inspect normal `Agent diagnostic:` log entries;
full payload logging is not required. Every entry contains a `turnId`, user/session,
stage, code, readable `description`, and supporting `evidence`. A final
`event=agent_turn_finished` entry preserves the original blocking description and
summarizes proposals, dispatch attempts, results, model calls by role, and elapsed
time. A dispatch attempt does not prove backend execution. A text-only model
answer is reported as an observed outcome rather than an assumed failure.

A policy rejection can look like this (illustrative):

```json
{
  "event": "agent_diagnostic",
  "stage": "acting_review",
  "code": "REVIEW_MODEL_REJECTED",
  "description": "The proposed status update omitted its required reason.",
  "evidence": {
    "reasonSource": "review_model",
    "evidenceVerified": true,
    "violations": [{
      "callId": "call-1",
      "toolName": "change_status",
      "expected": "A non-empty reason field",
      "observed": "reason field missing",
      "policies": [{
        "category": "business-rules",
        "source": "business-rules.md",
        "rule": "A status update requires a non-empty reason.",
        "verified": true
      }]
    }]
  }
}
```

Citation verification checks that the source belongs to the supplied category,
the quoted rule occurs in that source (ignoring whitespace differences), and the
call ID belongs to the proposed batch. A contradiction needs two distinct verified
rules. This verifies references, not the model's interpretation of the policies.
Invalid/missing evidence is described in `evidenceValidationDescription`; it does
not turn a rejected batch into an allowed one. Legacy custom prompts that return
only `allowed` explicitly log that no explanation or evidence was supplied.

Other descriptions include source/chunk counts for retrieval mismatches, actual
character count versus limit, missing/invalid review fields, confirmation decisions
and memory availability, and bounded text from failed tool results. Model-reported
reasons and cited rule excerpts appear in normal logs. Common credential assignment
patterns are redacted, but descriptions and failed tool messages can still contain
business information. Full prompts, arguments, and successful result text remain
behind `HARNESS_MIDDLEWARE_LOG_PAYLOADS=true`; use that flag only for deeper inspection.
Public HTTP error messages and the chat request/response contract remain unchanged.
No new environment variables are required.

Content and retrieval changes do not require Java edits. To change lifecycle
behavior itself, inspect
[GraphRagInstructionMiddleware.java](src/main/java/com/agent/io/middleware/GraphRagInstructionMiddleware.java)
and its hook tests. Query expansion lives in
[GraphRagProperties.java](src/main/java/com/agent/io/instructions/GraphRagProperties.java),
HTTP retrieval/source filtering in
[GraphRagInstructionClient.java](src/main/java/com/agent/io/instructions/GraphRagInstructionClient.java),
and combined acting review in
[ToolInstructionReviewer.java](src/main/java/com/agent/io/middleware/ToolInstructionReviewer.java).
The reviewer and tool logger do not have their own indexed instruction documents.
`GRAPHRAG_ACTING_REVIEW_PROMPT` controls the review protocol and must preserve its
JSON boolean `allowed` contract; keep category-specific policies in their documents.

## Chat and persistence

The application listens at `http://localhost:8080`. Send a chat message:

```sh
curl http://localhost:8080/api/chat \
  -H 'Content-Type: application/json' \
  --data '{"userId":"demo-user","sessionId":"demo","message":"Help me complete a task using the available tools. Ask for any required details."}'
```

## Swagger UI and OpenAPI

After starting the application:

- Swagger UI: `http://localhost:8080/swagger-ui/index.html`
- OpenAPI JSON: `http://localhost:8080/v3/api-docs`
- OpenAPI YAML: `http://localhost:8080/v3/api-docs.yaml`

The generated documentation covers `POST /api/chat`: required fields, identifier
patterns and lengths, optional user identity, session/memory behavior, and request
examples for tool calls, follow-up turns, and saving preferences. Swagger UI can
send requests through **Try it out** using the application's configured model
and tools. Example reply wording is illustrative; actual model responses vary.

| Status | Meaning | Response format |
| --- | --- | --- |
| `200` | Agent turn completed | `ChatResponse` JSON |
| `400` | Invalid JSON or request validation failure | Problem Details |
| `422` | Proposed tool batch rejected by an instruction review | Problem Details |
| `502` | No agent response, failed review, or invalid review decision | Problem Details |
| `503` | Required GraphRAG instructions could not be loaded | Problem Details |
| `500` | Other agent, model, timeout, or persistence failure | Spring Boot error JSON |

Set `API_DOCS_ENABLED=false` to disable both the generated specification and
Swagger UI. Documentation URLs use `SERVER_PORT` if changed. This is the agent's
API documentation; GraphRAG's Swagger UI remains on port 8081.

## Conversation and memory

The response contains `sessionId` and `reply`. Reuse the same `sessionId` for
follow-up messages. `userId` is optional and defaults to `HARNESS_USER_ID`.
Use the same user ID across sessions to share that user's long-term memory.

PostgreSQL stores conversation state in `agentscope_sessions`, and memory files,
transcripts, and other managed workspace content in `agentscope_store`, using
AgentScope's JDBC distributed store and remote filesystem. Tables are created
automatically. The named `postgres_data` volume retains the database across
container recreation. Memory is isolated per user by default and is restored
when the app restarts. Local `HARNESS_WORKSPACE` is a seed/cache workspace;
PostgreSQL is the backing store for managed memory. Existing local JSON state
under `.agentscope/state` is not automatically imported.

### Human confirmation

Confirmation runs in the agent's outer middleware before system-prompt construction
and GraphRAG retrieval. The HTTP controller forwards the user's message unchanged;
the chat API keeps its existing `userId`, `sessionId`, `message` request and
`sessionId`, `reply` response. No confirmation ID or separate endpoint is needed.

For each turn, a tool-free LLM request interprets the current reply against the
last saved user/assistant exchange and any persisted pending approval, scoped to
that same user/session. It distinguishes approval, rejection, ambiguity, ordinary
follow-ups, and replies with no outstanding question. This uses conversation
memory rather than long-term preference extraction, and works for approval
questions asked in prose as well as the `request_confirmation` tool.

For example, after the agent asks “Confirm deletion of record REC-123?”, send:

```json
{
  "userId": "demo-user",
  "sessionId": "demo",
  "message": "Yes, go ahead"
}
```

When the LLM identifies approval, middleware reconstructs the original task,
confirmation question, and exact answer. That combined input reaches the agent
and every GraphRAG category before ordinary reasoning and acting review proceed.
The optional `request_confirmation` tool explicitly saves a pending question and
ends the current turn. Prose questions are recovered from conversation memory
on the following reply.

Rejection cancels without executing the operation. Ambiguous or conditional
answers repeat the question without invoking instruction retrieval or tools.
Those exchanges are saved in conversation memory too. A malformed or failed LLM
interpretation returns HTTP 502 before instruction retrieval or execution.

Pending approvals survive application restarts in the existing PostgreSQL session
store and are isolated by user and session. An atomic claim prevents two answers
from resuming the same approval. Concurrent turns and batches mixing confirmation
with execution return HTTP 409. Completion or failure consumes the approval;
an interrupted operation is not automatically replayed. A process crash after an
approval is claimed leaves it marked running and requires reconciliation.
This workflow does not require approval for every command or change the configured
SDK permission mode. LLM interpretation adds one model request per incoming turn.

The application registers the MCP server during startup; startup fails if it
cannot connect. The HarnessAgent imports every tool advertised by the MCP server,
prefixing its name with the configured `MCP_SERVER_NAME` (`api__` by default),
and keeps all built-in Harness tools enabled.
It uses AgentScope's `BYPASS` permission mode so tools can execute automatically.
No tool-name allowlists or per-tool permission rules need to be maintained.

At startup, INFO logs list each registered tool with its description and JSON
parameter schema. Each invocation logs the tool name, call ID, session ID, and
argument field names, followed by its result state and middleware completion.

Configuration is in `src/main/resources/application.yaml`:

| Environment variable | Default |
| --- | --- |
| `OPENAI_API_KEY` | unset; set it for OpenAI |
| `OPENAI_MODEL` | `gpt-4.1-mini` |
| `OPENAI_BASE_URL` | `https://api.openai.com/v1` |
| `OPENAI_STREAM` | `false` |
| `OPENAI_SSL_VERIFICATION_ENABLED` | `false`; enables HTTPS certificate/hostname checks when `true` |
| `POSTGRES_HOST` / `POSTGRES_PORT` | `localhost` / `5432` |
| `POSTGRES_DB` / `POSTGRES_USER` | `agentscope` / `agentscope` |
| `POSTGRES_PASSWORD` | required; supplied by `.env` |
| `POSTGRES_JDBC_URL` | optional full JDBC URL override |
| `POSTGRES_POOL_SIZE` | `10` |
| `POSTGRES_CONNECTION_TIMEOUT_MS` | `10000` |
| `MCP_SERVER_URL` | `http://localhost:8002/mcp` |
| `MCP_SERVER_NAME` | `api` |
| `MCP_TRANSPORT` | `http` (Streamable HTTP) |
| `MCP_REQUIRED` / `MCP_PREFIX_TOOL_NAMES` | `true` / `true` |
| `MCP_TIMEOUT` / `MCP_INITIALIZATION_TIMEOUT` | `PT30S` / `PT20S` |
| `HARNESS_AGENT_NAME` | `harness-agent` |
| `HARNESS_SYSTEM_PROMPT` | generic assistant prompt |
| `HARNESS_USER_ID` | `local-user` |
| `HARNESS_PERMISSION_MODE` | `BYPASS` |
| `HARNESS_MAX_ITERS` / `HARNESS_CALL_TIMEOUT` | `12` / `PT2M` |
| `HARNESS_PENDING_TOOL_RECOVERY_ENABLED` | `false` |
| `HARNESS_WORKSPACE` | `.agentscope/workspace` |
| `HARNESS_MEMORY_ISOLATION` | `USER` |
| `HARNESS_MEMORY_HOOKS_ENABLED` | `true` |
| `HARNESS_MEMORY_FLUSH_INTERVAL` | `PT10M` |
| `SERVER_ADDRESS` / `SERVER_PORT` | `127.0.0.1` / `8080` |

Durations use ISO 8601 notation. Memory hooks extract facts after the first
eligible call and throttle later extractions to the configured interval. Tools
such as `memory_save` remain available when hooks are disabled. Ask the agent to
remember a fact to explicitly save long-term memory.

### Pending tool recovery and blocked batches

Pending tool recovery defaults to `false`. Set
`HARNESS_PENDING_TOOL_RECOVERY_ENABLED=true` to enable the SDK's recovery of tool
calls that have no matching result in persisted session history. On the next
ordinary message for the same user/session, the SDK inserts synthetic error
results before continuing. This repairs older incomplete sessions without
deleting their history or replaying the orphaned calls. Restart the Java
application after changing this setting; no database cleanup is needed.

Instruction middleware also completes newly blocked batches before the SDK
persists the failed turn:

- A policy rejection records `DENIED` results and retains HTTP 422.
- An invalid/failed review records `ERROR` results and retains HTTP 502.
- An acting-time retrieval failure records `ERROR` results and retains HTTP 503.

Each result uses the original tool call ID and name. Cleanup runs before
dispatch only, preserves existing results, and leaves SDK permission
confirmations (`ASKING`) intact. Failures after execution starts are not labelled
as unexecuted calls. Brief logs show the session, result state, and count:

```text
Blocked tool results recorded: sessionId=demo state=DENIED results=2
```

The original failed request still returns its error. A subsequent message can
continue that session, including after an application restart. An interrupted
tool may have already changed upstream records; a synthetic error does not prove
that its effects were rolled back. Check the actual outcome before retrying a
mutation. Pending permission confirmations still require the SDK's explicit
confirmation flow.

With the default `HARNESS_PENDING_TOOL_RECOVERY_ENABLED=false`, middleware cleanup
still completes known blocked batches. Older unresolved turns require explicit
recovery or manual reconciliation; otherwise a new message can produce
`Pending tool calls exist without results`.

### Memory lifecycle logs

The application enables only these SDK lifecycle loggers in `application.yaml`:

```yaml
logging:
  level:
    io.agentscope.harness.agent.middleware.MemoryFlushMiddleware: DEBUG
    io.agentscope.harness.agent.memory.compaction.ConversationCompactor: DEBUG
```

Compaction already reports its trigger and completion at INFO. The targeted
DEBUG levels also expose memory flush completion, throttle skips, and the flush
performed before compaction. SDK failures remain WARN. These messages contain
operation status and message/token counts, not conversation, summary, or extracted
memory text. They work with `HARNESS_MIDDLEWARE_LOG_PAYLOADS=false`; no full
payload logging is required.

Example message text (normal timestamp/level/logger prefixes are omitted):

```text
Compaction triggered: total=6 msgs / 5616 tokens, cutoff=4, keeping=2 msgs
Memory flush before compaction done
Compaction complete: 6 msgs → 1 summary + 2 tail = 3 total
Memory flush completed
Memory flush skipped (trigger=FlushTrigger{THROTTLED, minGap=PT10M})
```

The small counts above come from a test that deliberately lowers the compaction
trigger. Production thresholds and the configured flush interval are unchanged.
Compaction messages appear only when that operation is triggered. End-of-turn
flush runs in the background, so its completion can be logged after the chat
reply. A completed flush may find no new facts to append.


`OPENAI_BASE_URL` can point to an OpenAI-compatible model endpoint. The Java app
runs on the host; if you containerize it, set `MCP_SERVER_URL` to
`http://openapi-mcp:8002/mcp`, `POSTGRES_HOST=postgres`, and
`SERVER_ADDRESS=0.0.0.0` on the Compose network.

Build an executable jar:

```sh
mvn package
java -jar target/HarnessAgent-1.0-SNAPSHOT.jar
```

Run the integration test with PostgreSQL and MCP running:

```sh
mvn verify -Dmcp.integration=true
```

The integration test starts Spring Boot with local OpenAI-compatible and GraphRAG
stubs and the real PostgreSQL/MCP services. It verifies the category-to-hook
mapping, per-turn retrieval snapshots, combined tool-free reviews, HTTP 422
rejections, HTTP 502 invalid reviews, and HTTP 503 retrieval failures at reasoning
and acting stages. It also verifies that all tools remain discoverable. It also checks execution through
Prism, session history, invalid-input rejection, and restoration of conversation
and long-term memory after restarting the app with a fresh local workspace.
It also checks user memory isolation. It makes no external model calls
and needs no OpenAI API key. It is skipped unless `mcp.integration=true` is set.
The regular `GraphRagInstructionMiddlewareTest` checks hook routing, stopping
rejected batches, malformed decisions, empty batches, per-turn instruction refresh,
message isolation, retrieval source filtering, deduplication, log descriptions,
missing documents, HTTP errors, malformed JSON, and size limits without external services.
`MemoryLifecycleLoggingTest` uses a synthetic model and a temporary workspace to
force background flush, throttle skip, pre-compaction flush, and a successful
summary. It verifies the persisted ledger, compacted message count, and that
lifecycle logs exclude conversation and memory contents.

## Mock API and MCP service

Start the services:

```sh
docker compose up -d --build --wait
```

- REST mock: `http://localhost:4010`
- OpenAPI spec: `http://localhost:4010/openapi.json`
- MCP endpoint: `http://localhost:8002/mcp` (Streamable HTTP)
- PostgreSQL: `localhost:5432` (or `POSTGRES_PORT`)

The `openapi-mcp` service runs
[OpenAPI MCP](https://github.com/pvliesdonk/openapi-mcp), which uses FastMCP's
OpenAPI provider. It fetches the mock server's specification from
`http://mock-server:4010/openapi.json` using `OAPI_SPEC_URL` at startup and forwards
tool calls to `http://mock-server:4010`. No spec file is mounted into the MCP
container. The MCP port is bound to the local machine.

`mock-server` serves the spec with Nginx and forwards API calls to the internal
Prism service, `mock-api`. Both mock services use the file selected by
`MOCK_OPENAPI_SPEC`, so the published spec matches the mocked API. Compose waits
for Prism and the spec endpoint to be healthy before starting MCP.

| Compose environment variable | Default |
| --- | --- |
| `MOCK_OPENAPI_SPEC` | `./data/employee-management-openapi.json` |
| `OAPI_SPEC_URL` | `http://mock-server:4010/openapi.json` |
| `OAPI_API_BASE_URL` | `http://mock-server:4010` |

To wrap another HTTP API, provide its spec URL and API base URL:

```sh
OAPI_SPEC_URL=https://api.example.com/openapi.json \
OAPI_API_BASE_URL=https://api.example.com \
docker compose up -d openapi-mcp
```

The upstream Docker image is not anonymously pullable and its package has no
PyPI release. `mcp/Dockerfile` installs a pinned upstream GitHub revision with
compatible FastMCP dependencies instead.

Configure an MCP client that supports Streamable HTTP with:

```json
{
  "mcpServers": {
    "harness-mock": {
      "url": "http://localhost:8002/mcp"
    }
  }
}
```

The default employee-management spec generates 26 API tools. OpenAPI MCP also
provides `ping` and `get_server_info`. For example, `listEmployees` calls
`GET /employees`; the HarnessAgent sees it as `api__listEmployees` by default.
Example arguments:

```json
{
  "page": 0,
  "size": 20
}
```

Prism serves examples or generates data from schemas. It does not persist
employee changes.

Run the integration smoke check without installing Python dependencies locally:

```sh
docker compose exec -T openapi-mcp python - < mcp/smoke_test.py
```

The check fetches the published spec, checks that all its operations are exposed
as tools, calls the employee API through MCP, and checks rejection of invalid input.

After editing the selected OpenAPI file, restart MCP to fetch the updated spec
and regenerate tools. Restart the Java app afterward to rediscover the tools:

```sh
docker compose restart openapi-mcp
```

Inspect service logs:

```sh
docker compose logs -f postgres mock-server mock-api openapi-mcp
```


## Team response contracts

Index [response-structure.md](data/instructions/response-structure.md) as the seventh
instruction source before deploying this change. The sample supplies employee-management
Markdown sections for completed, partial, confirmation, clarification, cancelled and
no-action outcomes. Change its `profile`, `version`, `guidance`, and outcome `sections`
to define another team's presentation. Use unique source basenames when sharing an index.
Editing a local file does not publish it: reindex the complete document in GraphRAG.

`ResponseStructureMiddleware.onAgent()` (priority `-525`) retrieves and verifies the
contract before confirmation or actions, then validates the final `AgentResultEvent`.
`onReasoning()` supplies presentation guidance using a copied reasoning input. The
wrapper also handles confirmation/cancellation replies that bypass reasoning.
The other six categories continue to use the resolved user task. Response structure
uses a deterministic profile/source/version lookup instead of a bare confirmation reply.
All ten retrieval request fields use the shared GraphRAG client and the
`GRAPHRAG_RESPONSE_STRUCTURE_*` override/inheritance pattern.

The contract must contain exactly one `response-structure:start`/`response-structure:end`
block, valid JSON, a complete single-part manifest with matching profile/version, and
all six outcome variants. Keep this compact block intact during indexing. A partial
retrieval, mixed contract, invalid schema, or wrong deployment profile fails the turn
before tools. Semantic search does not guarantee complete or newest-document retrieval;
markers detect incomplete blocks, while an optional configured version/digest pins a
specific publication. There is no speculative exact-document GraphRAG endpoint or
full-document pagination fallback. Budgets must allow the complete contract to fit.

| Setting | Default |
| --- | --- |
| `GRAPHRAG_RESPONSE_STRUCTURE_SOURCE` | `response-structure.md` |
| `GRAPHRAG_RESPONSE_STRUCTURE_QUERY` | Empty; shared template |
| `RESPONSE_STRUCTURE_PROFILE` | `default` |
| `RESPONSE_STRUCTURE_VERSION` | Empty; accept the retrieved version |
| `RESPONSE_STRUCTURE_SHA256` | Empty; optional digest of stripped JSON between markers |
| `RESPONSE_STRUCTURE_FORMATTING_TIMEOUT` | `PT15S`, also limited by the remaining turn deadline |
| `RESPONSE_STRUCTURE_MAX_OUTPUT_CHARACTERS` | `20000` |
| `RESPONSE_STRUCTURE_STRICT_JSON_SCHEMA` | `false`; enable for a supporting model/gateway |

Each of `MODE`, `TOP_K`, `CHUNK_TOP_K`, `MAX_ENTITY_TOKENS`, `MAX_RELATION_TOKENS`,
`MAX_TOTAL_TOKENS`, `ENABLE_RERANK`, `INCLUDE_REFERENCES`, and `INCLUDE_CHUNK_CONTENT`
under `GRAPHRAG_RESPONSE_STRUCTURE_` inherits the shared setting when unset.

JSON contracts must supply an object schema under `schema`, using draft 2020-12.
Local validation uses `com.networknt:json-schema-validator:3.0.9` (Jackson 3), with
JSON strings at the boundary to AgentScope's Jackson 2 message types. No remote/file
schema references are resolved. JSON mode alone does not enforce a schema; local
validation runs regardless of strict provider output support. A string field must be
able to retain the complete canonical answer, including an exact confirmation question.
Markdown sections use exact `## Heading` lines; text sections use exact heading lines,
in the configured order. Text profiles may use empty section lists for unchanged text.

Already conforming answers pass without another model call. Otherwise one bounded,
tool-free formatter call repairs presentation and the result is validated again.
The canonical answer must remain unchanged inside the delivered text or a JSON string
value. A contract/formatter that drops it fails with a described diagnostic. Presentation
requirements do not authorize operations or override security/business policy. Shape
validation cannot prove factual correctness of additional prose; the formatter is
instructed to add only neutral layout and labels around canonical facts.

The original conversation/tool messages remain under SDK control. An immutable delivered
view is stored under the same user/session and canonical message ID, separately from
`agent_state`. Confirmation interpretation receives both canonical and delivered assistant
messages; pending actions continue to resolve from the original question. `ChatController`
and the outer `{sessionId, reply}` API are unchanged. JSON output is serialized inside
`reply`, which remains a string. A single deployment selects one trusted profile; shared
multi-team routing requires authenticated server-side profile resolution in a later phase.

Normal diagnostics include stage `response_structure`, readable failure descriptions,
safe schema paths/types, profile/source/version, formatter-call counts and whether tool
results were observed. Raw contract/model payloads use the existing opt-in logger.
Preflight contract failures return HTTP 503; formatting/persistence failures after a
canonical result return HTTP 502 with `actionsMayHaveExecuted=true`. Do not automatically
retry an action to repair presentation. Startup validates the new contract and retains
the existing diagnostic `DEGRADED`/`startupContinues=true` behavior; actual turns enforce it.
