package example.guardrails.service;

import java.math.BigDecimal;

/** Discount percentage for a basket. */
public final class DiscountRules {
  private static final BigDecimal HUNDRED = new BigDecimal("100");
  private static final BigDecimal FIVE = new BigDecimal("5");

  private DiscountRules() {}

  public static BigDecimal percent(boolean member, int items, BigDecimal total, boolean promoWeek) {
    boolean large = total.compareTo(HUNDRED) >= 0;
    if (!member) {
      return promoWeek && large ? FIVE : BigDecimal.ZERO;
    }
    if (items < 3) {
      return promoWeek ? FIVE : BigDecimal.ZERO;
    }
    if (large) {
      return new BigDecimal(promoWeek ? "20" : "15");
    }
    return promoWeek ? new BigDecimal("10") : FIVE;
  }
}
