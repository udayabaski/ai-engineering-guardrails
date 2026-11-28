package example.guardrails.service;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** Exchange rates, loaded on first use. */
public final class ExchangeRates {
  private static @Nullable Map<String, BigDecimal> rates;

  private ExchangeRates() {}

  public static Map<String, BigDecimal> get() {
    if (rates == null) {
      synchronized (ExchangeRates.class) {
        if (rates == null) {
          Map<String, BigDecimal> loaded = new HashMap<>();
          loaded.put("EUR", new BigDecimal("1.00"));
          loaded.put("USD", new BigDecimal("1.08"));
          rates = loaded;
        }
      }
    }
    return Objects.requireNonNull(rates);
  }
}
