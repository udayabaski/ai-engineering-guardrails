package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

/** Every delivery option has its fee. */
class ShippingFeesTest {
  @Test
  void sameDayIsCharged() {
    assertThat(ShippingFees.fee(ShippingFees.Shipping.SAME_DAY)).isEqualByComparingTo("14.99");
  }

  @Test
  void pickupIsFree() {
    assertThat(ShippingFees.fee(ShippingFees.Shipping.PICKUP)).isEqualByComparingTo("0");
  }
}
