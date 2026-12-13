package com.agent.io.web;

import com.agent.io.agent.HarnessProperties;
import com.agent.io.instructions.InstructionRequest;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.apache.commons.lang3.ObjectUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Domain-neutral HTTP boundary: accepts conversation text and identity namespaces only. Tool
 * selection and domain rules are supplied by the agent's configured integrations.
 */
@RestController
@RequestMapping("/api")
@Tag(
    name = "Agent chat",
    description = "Tool-enabled conversation turns with persistent session and user memory.")
public class ChatController {
  private final HarnessAgent agent;
  private final HarnessProperties properties;

  /**
   * Receives the shared Spring-managed agent and validated runtime settings; keeps no per-user
   * state.
   */
  public ChatController(HarnessAgent agent, HarnessProperties properties) {
    this.agent = agent;
    this.properties = properties;
  }

  /**
   * Runs one bounded, synchronous agent turn and returns its completed text. Validation occurs at
   * the HTTP boundary; instruction errors are translated by InstructionErrorHandler.
   */
  @PostMapping(
      value = "/chat",
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "chat",
      summary = "Run one agent conversation turn",
      description =
          """
          Sends a natural-language request to the configured agent and waits for its reply.
          Available capabilities and domain behavior come from the connected MCP server and
          indexed instructions; this endpoint assumes no particular business domain.
          When GraphRAG is enabled, each turn retrieves its system prompt and reasoning
          guidance at their respective
          lifecycle hooks. Before MCP or built-in tool execution, tool instructions, business
          rules, and security policies are evaluated together by a tool-free model review.

          Use the same userId and sessionId to continue a conversation. Omitting userId
          uses the server's HARNESS_USER_ID setting (local-user by default). Use a new
          sessionId for a new conversation; saved user memory can still be recalled.
          sessionId must be supplied by the caller. The request waits up to the configured
          HARNESS_CALL_TIMEOUT. Tool choice and reply wording depend on the configured model.
          """)
  @io.swagger.v3.oas.annotations.parameters.RequestBody(
      required = true,
      description =
          "Conversation identity and message. Identifiers accept letters, digits, underscores, and hyphens.",
      content =
          @Content(
              schema = @Schema(implementation = ChatRequest.class),
              examples = {
                @ExampleObject(
                    name = "Use available tools",
                    value =
                        """
                        {"userId":"user-01","sessionId":"conversation-01","message":"Help me complete a task using the available tools. Ask for any required details."}
                        """),
                @ExampleObject(
                    name = "Continue a conversation",
                    value =
                        """
                        {"userId":"user-01","sessionId":"conversation-01","message":"Summarize the previous result."}
                        """),
                @ExampleObject(
                    name = "Save a preference",
                    value =
                        """
                        {"userId":"user-01","sessionId":"preferences-01","message":"Remember that I prefer concise answers."}
                        """)
              }))
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description =
            "Agent turn completed; the reply may contain results or a clarification question.",
        content =
            @Content(
                mediaType = MediaType.APPLICATION_JSON_VALUE,
                schema = @Schema(implementation = ChatResponse.class),
                examples =
                    @ExampleObject(
                        value =
                            """
                            {"sessionId":"conversation-01","reply":"Please provide the task details so I can choose the appropriate tools."}
                            """))),
    @ApiResponse(
        responseCode = "400",
        description =
            "Malformed JSON, missing required fields, blank message, or invalid identifier/length.",
        content =
            @Content(
                mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                schema = @Schema(implementation = ProblemDetail.class),
                examples =
                    @ExampleObject(
                        value =
                            """
                            {"type":"about:blank","title":"Bad Request","status":400,"detail":"Invalid request content.","instance":"/api/chat"}
                            """))),
    @ApiResponse(
        responseCode = "422",
        description =
            "A proposed tool batch conflicts with retrieved tool instructions, business rules, or security policies. The batch is not executed.",
        content =
            @Content(
                mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "502",
        description =
            "The agent returned no response, or a tool instruction review failed or returned an invalid decision. An unreviewed batch is not executed.",
        content =
            @Content(
                mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                schema = @Schema(implementation = ProblemDetail.class),
                examples =
                    @ExampleObject(
                        value =
                            """
                            {"type":"about:blank","title":"Bad Gateway","status":502,"detail":"Agent returned no response","instance":"/api/chat"}
                            """))),
    @ApiResponse(
        responseCode = "503",
        description =
            "Required GraphRAG instructions are unavailable, missing, invalid, or exceed the size limit. The affected reasoning step or tool batch does not execute; earlier steps may have completed.",
        content =
            @Content(
                mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                schema = @Schema(implementation = ProblemDetail.class),
                examples =
                    @ExampleObject(
                        value =
                            """
                            {"type":"about:blank","title":"Service Unavailable","status":503,"detail":"Required agent instructions could not be retrieved from GraphRAG. Retry when the service and indexed documents are available.","instance":"/api/chat"}
                            """))),
    @ApiResponse(
        responseCode = "500",
        description = "Unexpected model, persistence, timeout, or agent execution failure.",
        content =
            @Content(
                mediaType = MediaType.APPLICATION_JSON_VALUE,
                schema =
                    @Schema(type = "object", description = "Standard Spring Boot error response.")))
  })
  public ChatResponse chat(@Valid @RequestBody ChatRequest request) {
    // A new context isolates instruction snapshots and pending reviews even when the agent is
    // shared.
    RuntimeContext context =
        RuntimeContext.builder()
            .userId(ObjectUtils.getIfNull(request.userId(), properties.defaultUserId()))
            .sessionId(request.sessionId())
            .build();
    // System-prompt and acting hooks do not receive user messages in their method arguments.
    // Preserve this exact ChatRequest.message for all six middleware LightRAG retrieval queries.
    context.put(InstructionRequest.class, new InstructionRequest(request.message()));
    // Spring MVC serves a completed reply; this bound also cancels an unfinished reactive turn on
    // timeout.
    Msg reply =
        agent.call(new UserMessage(request.message()), context).block(properties.callTimeout());
    if (ObjectUtils.anyNull(reply)) {
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Agent returned no response");
    }
    return new ChatResponse(request.sessionId(), reply.getTextContent());
  }

  /**
   * Shared request contract for every domain. userId and sessionId select memory/conversation
   * namespaces; they are caller-provided labels and do not establish an authenticated identity.
   */
  @Schema(name = "ChatRequest", description = "Input for one synchronous agent turn.")
  public record ChatRequest(
      @Schema(
              description =
                  "Optional user memory namespace. Defaults to HARNESS_USER_ID when omitted. This field is not authentication.",
              example = "user-01",
              requiredMode = Schema.RequiredMode.NOT_REQUIRED)
          @Size(min = 1, max = 100)
          @Pattern(regexp = "[A-Za-z0-9_-]+")
          String userId,
      @Schema(
              description =
                  "Caller-chosen conversation identifier. Reuse it with the same userId for follow-up turns.",
              example = "conversation-01",
              requiredMode = Schema.RequiredMode.REQUIRED)
          @NotBlank
          @Size(max = 100)
          @Pattern(regexp = "[A-Za-z0-9_-]+")
          String sessionId,
      @Schema(
              description =
                  "Natural-language request to the agent. Must contain non-whitespace text.",
              example =
                  "Help me complete a task using the available tools. Ask for any required details.",
              requiredMode = Schema.RequiredMode.REQUIRED)
          @NotBlank
          @Size(max = 16000)
          String message) {}

  /**
   * Completed assistant text tied to the caller's session; no domain-specific response fields are
   * imposed.
   */
  @Schema(name = "ChatResponse", description = "Conversation identifier and the assistant's reply.")
  public record ChatResponse(
      @Schema(
              description = "The sessionId from the request.",
              example = "conversation-01",
              requiredMode = Schema.RequiredMode.REQUIRED)
          String sessionId,
      @Schema(
              description =
                  "Assistant text; may include Markdown. Wording varies by model and tool results.",
              example = "Please provide the task details so I can choose the appropriate tools.",
              requiredMode = Schema.RequiredMode.REQUIRED)
          String reply) {}
}
