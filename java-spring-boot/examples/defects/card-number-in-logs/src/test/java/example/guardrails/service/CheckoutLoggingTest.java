package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Card numbers (PAN) must never reach the logs. */
@ExtendWith(OutputCaptureExtension.class)
class CheckoutLoggingTest {
  @Test
  void doesNotLogCardNumber(CapturedOutput output) {
    new CheckoutService().charge("4111111111111111", 1_000L);
    assertThat(output).contains("1111").doesNotContain("4111111111111111");
  }
}
