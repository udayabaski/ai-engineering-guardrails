package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Statuses arrive from parsing, so they are equal strings but not the same instance. */
class PaymentStatusTest {
  @Test
  void recognizesParsedStatus() {
    String parsed = new StringBuilder("PA").append("ID").toString();
    assertThat(PaymentStatus.isPaid(parsed)).isTrue();
  }
}
