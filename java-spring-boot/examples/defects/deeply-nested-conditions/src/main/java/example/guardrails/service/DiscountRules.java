package example.guardrails.service;

import java.math.BigDecimal;

/** Discount percentage for a basket. */
public final class DiscountRules {
  private static final BigDecimal HUNDRED = new BigDecimal("100");

  private DiscountRules() {}

  public static BigDecimal percent(boolean member, int items, BigDecimal total, boolean promoWeek) {
    if (member) {
      if (items >= 3) {
        if (total.compareTo(HUNDRED) >= 0) {
          if (promoWeek) {
            return new BigDecimal("20");
          } else {
            return new BigDecimal("15");
          }
        } else {
          if (promoWeek) {
            return new BigDecimal("10");
          }
          return new BigDecimal("5");
        }
      } else {
        if (promoWeek) {
          return new BigDecimal("5");
        }
      }
    } else {
      if (promoWeek) {
        if (total.compareTo(HUNDRED) >= 0) {
          return new BigDecimal("5");
        }
      }
    }
    return BigDecimal.ZERO;
  }
}
