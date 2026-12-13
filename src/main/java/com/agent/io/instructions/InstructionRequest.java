package com.agent.io.instructions;

/**
 * Current-turn retrieval context, stored in RuntimeContext so every instruction hook, including
 * system-prompt construction, can use the original chat message without inspecting conversation
 * history.
 *
 * @param message exact ChatRequest.message supplied for this turn; task context, not indexed policy
 */
public record InstructionRequest(String message) {}
