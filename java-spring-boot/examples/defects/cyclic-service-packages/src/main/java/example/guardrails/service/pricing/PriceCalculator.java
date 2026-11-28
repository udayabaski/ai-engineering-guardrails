package example.guardrails.service.pricing;

import example.guardrails.service.tax.TaxTable;
import java.math.BigDecimal;

/** Gross prices. */
public final class PriceCalculator {
  public static final BigDecimal ROUNDING_STEP = new BigDecimal("0.01");

  private PriceCalculator() {}

  public static BigDecimal gross(BigDecimal net) {
    return net.add(TaxTable.tax(net));
  }
}
