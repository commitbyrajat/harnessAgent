package com.agent.io.middleware;

import com.agent.io.confirmation.ConfirmationService;
import com.agent.io.confirmation.ConfirmationTool;
import com.agent.io.diagnostics.AgentDiagnostics;
import com.agent.io.instructions.InstructionRequest;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;

/**
 * Checks approvals before instruction collection/review and prevents mixed confirmation batches.
 */
public final class ConfirmationMiddleware implements MiddlewareBase {
  private final ConfirmationService confirmations;

  private record Session(String user, String session) {}

  private final ConcurrentHashMap<Session, Object> running = new ConcurrentHashMap<>();

  public ConfirmationMiddleware(ConfirmationService confirmations) {
    this.confirmations = confirmations;
  }

  @Override
  public int order() {
    return -550;
  }

  /** Interpret replies against memory before the SDK constructs prompts or retrieves guidance. */
  @Override
  public Flux<AgentEvent> onAgent(
      Agent agent,
      RuntimeContext context,
      AgentInput input,
      Function<AgentInput, Flux<AgentEvent>> next) {
    return Flux.defer(() -> {
      var session = new Session(context.getUserId(), context.getSessionId());
      var turn = new Object();
      if (running.putIfAbsent(session, turn) != null) {
        AgentDiagnostics.blocked(
            context,
            "confirmation",
            "SESSION_TURN_RUNNING",
            "A turn is already running for this user/session; this request was not allowed to start another operation.",
            java.util.Map.of());
        return Flux.error(
            new ResponseStatusException(
                HttpStatus.CONFLICT, "A turn is already running in this session"));
      }
      var messages = new ArrayList<>(input.msgs());
      int userIndex = -1;
      for (int index = messages.size() - 1; index >= 0; index--) {
        if (messages.get(index).getRole() == MsgRole.USER) {
          userIndex = index;
          break;
        }
      }
      if (userIndex < 0) {
        AgentDiagnostics.blocked(
            context,
            "confirmation",
            "USER_MESSAGE_MISSING",
            "Agent input contained no user message from which to resolve the task or confirmation.",
            java.util.Map.of());
        running.remove(session, turn);
        return Flux.error(
            new IllegalArgumentException("A user message is required for confirmation context"));
      }
      int latestUser = userIndex;
      String message = messages.get(latestUser).getTextContent();
      return confirmations
          .resolve(context, message)
          .flatMapMany(resolution -> {
            if (!resolution.shouldRun()) {
              Msg reply = confirmations.recordReply(context, message, resolution.reply());
              return Flux.<AgentEvent>just(new AgentResultEvent(reply));
            }
            context.put(InstructionRequest.class, new InstructionRequest(resolution.message()));
            if (!message.equals(resolution.message())) {
              messages.set(latestUser, new UserMessage(resolution.message()));
            }
            return next.apply(new AgentInput(messages));
          })
          .doOnComplete(() -> finish(context, session, turn, true))
          .doOnError(error -> finish(context, session, turn, false))
          .doOnCancel(() -> finish(context, session, turn, false))
          .doFinally(signal -> running.remove(session, turn));
    });
  }

  private void finish(RuntimeContext context, Session session, Object turn, boolean success) {
    try {
      confirmations.finish(context, success);
    } finally {
      running.remove(session, turn);
    }
  }

  @Override
  public Flux<AgentEvent> onActing(
      Agent agent,
      RuntimeContext context,
      ActingInput input,
      Function<ActingInput, Flux<AgentEvent>> next) {
    return Flux.defer(() -> {
      try {
        confirmations.assertCanAct(context);
        if (input.toolCalls().size() > 1
            && input.toolCalls().stream()
                .anyMatch(call -> ConfirmationTool.NAME.equals(call.getName()))) {
          throw new ResponseStatusException(
              HttpStatus.CONFLICT,
              "Request confirmation in a separate batch before executing the operation.");
        }
      } catch (RuntimeException error) {
        AgentDiagnostics.blocked(
            context,
            "confirmation",
            "CONFIRMATION_DISPATCH_BLOCKED",
            error instanceof ResponseStatusException status && status.getReason() != null
                ? status.getReason()
                : "The confirmation guard failed before tool dispatch.",
            java.util.Map.of(
                "proposedTools", input.toolCalls().stream().map(call -> call.getName()).toList()));
        BlockedToolResults.record(
            agent,
            context,
            input,
            ToolResultState.DENIED,
            "Tool batch blocked by human confirmation; no tool was dispatched.");
        return Flux.error(error);
      }
      return next.apply(input);
    });
  }
}
