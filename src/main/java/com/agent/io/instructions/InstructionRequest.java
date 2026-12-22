package com.agent.io.instructions;

/**
 * Current-turn retrieval context, stored in RuntimeContext so every instruction hook, including
 * system-prompt construction, can use the task without inspecting conversation history. Ordinary
 * turns contain the exact chat message; approved turns include the persisted task, question, and
 * answer.
 *
 * @param message resolved task context for this turn, not indexed policy
 */
public record InstructionRequest(String message) {}
