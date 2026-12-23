package com.agent.io.web;

import com.agent.io.instructions.InstructionRetrievalException;
import com.agent.io.instructions.InstructionReviewException;
import com.agent.io.response.ResponseStructureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps instruction-stage failures to safe, domain-neutral RFC Problem Details responses. */
@RestControllerAdvice
class InstructionErrorHandler {
  @ExceptionHandler(ResponseStructureException.class)
  ProblemDetail responseStructureFailed(ResponseStructureException error) {
    var problem =
        ProblemDetail.forStatusAndDetail(
            error.postExecution() ? HttpStatus.BAD_GATEWAY : HttpStatus.SERVICE_UNAVAILABLE,
            error.postExecution()
                ? "The response could not be delivered in the required structure. Actions may already have completed; do not repeat them automatically."
                : "The required response contract is unavailable or invalid. No action was started.");
    problem.setProperty("code", error.code());
    problem.setProperty("actionsMayHaveExecuted", error.postExecution());
    return problem;
  }

  /** Reports an explicit policy rejection as 422 and a failed/invalid model review as 502. */
  @ExceptionHandler(InstructionReviewException.class)
  ProblemDetail instructionReviewFailed(InstructionReviewException error) {
    return ProblemDetail.forStatusAndDetail(
        error.rejected() ? HttpStatus.UNPROCESSABLE_CONTENT : HttpStatus.BAD_GATEWAY,
        error.getMessage());
  }

  /**
   * Reports missing/unusable guidance as 503. Earlier steps may have completed; this is not a
   * rollback. Use fixed public wording rather than exposing upstream bodies, prompts, or connection
   * details.
   */
  @ExceptionHandler(InstructionRetrievalException.class)
  ProblemDetail instructionsUnavailable(InstructionRetrievalException error) {
    return ProblemDetail.forStatusAndDetail(
        HttpStatus.SERVICE_UNAVAILABLE,
        "Required agent instructions could not be retrieved from GraphRAG. Retry when the service and indexed documents are available.");
  }
}
