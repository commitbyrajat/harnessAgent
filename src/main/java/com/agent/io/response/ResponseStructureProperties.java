package com.agent.io.response;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** One trusted deployment profile; never selected from prompt text or an unverified caller ID. */
@Validated
@ConfigurationProperties(prefix = "harness.response-structure")
public record ResponseStructureProperties(
    @NotBlank String profile,
    String version,
    @Pattern(regexp = "|[a-fA-F0-9]{64}") String sha256,
    @NotNull Duration formattingTimeout,
    @Min(1) int maxOutputCharacters,
    boolean strictJsonSchema) {

  public static ResponseStructureProperties defaults() {
    return new ResponseStructureProperties("default", "", "", Duration.ofSeconds(15), 20000, false);
  }

  @AssertTrue(message = "formatting-timeout must be positive")
  public boolean isFormattingTimeoutPositive() {
    return formattingTimeout != null
        && !formattingTimeout.isNegative()
        && !formattingTimeout.isZero();
  }
}
