package com.agent.io.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.agent.io.response.ResponseStructureException;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ResponseStructureErrorTest {
  @Test
  void distinguishesPreflightFailureFromFailureAfterCanonicalReplyWithoutExposingPayloads() {
    for (boolean postExecution : new boolean[] {false, true}) {
      var error =
          new ResponseStructureException(
              "RESPONSE_VALIDATION_FAILED",
              "private-contract-description",
              postExecution,
              Map.of("private", "value"),
              null);
      var problem = new InstructionErrorHandler().responseStructureFailed(error);
      assertEquals(postExecution ? 502 : 503, problem.getStatus());
      assertEquals(postExecution, problem.getProperties().get("actionsMayHaveExecuted"));
      assertFalse(problem.getDetail().contains("private"));
    }
  }
}
