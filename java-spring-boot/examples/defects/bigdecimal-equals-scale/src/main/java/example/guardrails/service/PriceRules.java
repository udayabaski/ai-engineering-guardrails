package example.guardrails.service;

import java.math.BigDecimal;

/** Business rules about prices. */
public final class PriceRules {
  private PriceRules() {}

  public static boolean isFree(BigDecimal price) {
    return price.equals(BigDecimal.ZERO);
  }
}
