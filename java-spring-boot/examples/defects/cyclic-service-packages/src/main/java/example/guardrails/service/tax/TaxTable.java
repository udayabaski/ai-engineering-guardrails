package example.guardrails.service.tax;

import example.guardrails.service.pricing.PriceCalculator;
import java.math.BigDecimal;
import java.math.RoundingMode;

/** Tax on a net amount. */
public final class TaxTable {
  private static final BigDecimal RATE = new BigDecimal("0.20");

  private TaxTable() {}

  public static BigDecimal tax(BigDecimal net) {
    return net.multiply(RATE).setScale(PriceCalculator.ROUNDING_STEP.scale(), RoundingMode.HALF_UP);
  }
}
