package example.guardrails.service;

import java.math.BigDecimal;

/** Shipping fee per delivery option. */
public final class ShippingFees {
  /** Delivery options. */
  public enum Shipping {
    STANDARD,
    EXPRESS,
    PICKUP,
    SAME_DAY
  }

  private ShippingFees() {}

  public static BigDecimal fee(Shipping shipping) {
    switch (shipping) {
      case STANDARD:
        return new BigDecimal("4.99");
      case EXPRESS:
        return new BigDecimal("9.99");
      case PICKUP:
        return BigDecimal.ZERO;
    }
    return BigDecimal.ZERO;
  }
}
