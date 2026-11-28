package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

/** Zero is zero at any scale. */
class PriceRulesTest {
  @Test
  void zeroWithScaleIsFree() {
    assertThat(PriceRules.isFree(new BigDecimal("0.00"))).isTrue();
  }

  @Test
  void positiveIsNotFree() {
    assertThat(PriceRules.isFree(new BigDecimal("0.01"))).isFalse();
  }
}
