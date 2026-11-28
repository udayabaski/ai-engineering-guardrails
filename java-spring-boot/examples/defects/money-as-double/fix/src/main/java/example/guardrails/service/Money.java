package example.guardrails.service;

import java.math.BigDecimal;

/** Parses decimal amounts such as {@code "19.99"} into cents. */
public final class Money {
  private Money() {}

  public static long toCents(String amount) {
    return new BigDecimal(amount).movePointRight(2).longValueExact();
  }
}
