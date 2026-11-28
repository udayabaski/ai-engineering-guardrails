package example.guardrails.service.pricing;

import example.guardrails.service.tax.TaxTable;
import java.math.BigDecimal;

/** Gross prices. */
public final class PriceCalculator {
  private PriceCalculator() {}

  public static BigDecimal gross(BigDecimal net) {
    return net.add(TaxTable.tax(net));
  }
}
