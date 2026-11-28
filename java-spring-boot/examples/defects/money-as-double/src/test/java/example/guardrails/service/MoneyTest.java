package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Exact decimal conversion; binary floating point cannot represent most cent values. */
class MoneyTest {
  @ParameterizedTest
  @CsvSource({"0.29, 29", "19.99, 1999", "1.15, 115", "100, 10000"})
  void convertsExactly(String amount, long cents) {
    assertThat(Money.toCents(amount)).isEqualTo(cents);
  }
}
