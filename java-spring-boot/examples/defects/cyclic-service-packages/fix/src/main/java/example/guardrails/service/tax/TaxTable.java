package example.guardrails.service.tax;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Tax on a net amount. */
public final class TaxTable {
  private static final BigDecimal RATE = new BigDecimal("0.20");
  private static final int CENTS = 2;

  private TaxTable() {}

  public static BigDecimal tax(BigDecimal net) {
    return net.multiply(RATE).setScale(CENTS, RoundingMode.HALF_UP);
  }
}
