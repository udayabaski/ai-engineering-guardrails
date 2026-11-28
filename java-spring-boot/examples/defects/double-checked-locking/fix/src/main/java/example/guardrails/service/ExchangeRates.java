package example.guardrails.service;

import java.math.BigDecimal;
import java.util.Map;

/** Exchange rates, loaded on first use. */
public final class ExchangeRates {
  private ExchangeRates() {}

  public static Map<String, BigDecimal> get() {
    return Holder.RATES;
  }

  /** Class initialization is lazy and safely published by the JVM. */
  private static final class Holder {
    static final Map<String, BigDecimal> RATES =
        Map.of("EUR", new BigDecimal("1.00"), "USD", new BigDecimal("1.08"));
  }
}
