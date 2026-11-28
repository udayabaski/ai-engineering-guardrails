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
    return switch (shipping) {
      case STANDARD -> new BigDecimal("4.99");
      case EXPRESS -> new BigDecimal("9.99");
      case PICKUP -> BigDecimal.ZERO;
      case SAME_DAY -> new BigDecimal("14.99");
    };
  }
}
