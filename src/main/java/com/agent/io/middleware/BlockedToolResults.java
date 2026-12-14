package com.agent.io.middleware;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.tool.ToolResultMessageBuilder;
import io.agentscope.core.util.MessageUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Resolves calls blocked before dispatch so the SDK can persist a complete failed turn. */
final class BlockedToolResults {
  private static final Logger log = LoggerFactory.getLogger(BlockedToolResults.class);

  /** Prevents construction of this stateless helper shared by the instruction failure paths. */
  private BlockedToolResults() {}

  /**
   * Appends correlated results only for unresolved calls in this batch. Invoke before delegating to
   * execution; this must never claim that an interrupted or partly executed tool did not run.
   * Existing results and pending permission confirmations are left intact. The SDK persists these
   * messages when the original instruction exception propagates out of the turn.
   */
  static void record(
      Agent agent,
      RuntimeContext context,
      ActingInput input,
      ToolResultState resultState,
      String description) {
    var state = context.getAgentState();
    if (ObjectUtils.anyNull(state)) {
      // Direct middleware callers may have no SDK execution state; recovery remains SDK-owned.
      return;
    }
    var pending = MessageUtils.pendingToolUseIds(state.getContext());
    int recorded = 0;
    for (var call : input.toolCalls()) {
      if (call.getState() == ToolCallState.ASKING || !pending.remove(call.getId())) {
        continue;
      }
      var result = ToolResultBlock.text(description).withState(resultState);
      state
          .contextMutable()
          .add(
              ToolResultMessageBuilder.buildToolResultMsg(
                  result, call, ObjectUtils.anyNull(agent) ? "agent" : agent.getName()));
      recorded++;
    }
    if (recorded > 0) {
      log.info(
          "Blocked tool results recorded: sessionId={} state={} results={}",
          context.getSessionId(),
          resultState,
          recorded);
    }
  }
}
