package example.guardrails.service;

import java.math.BigDecimal;
import java.util.List;

/** An invoice: amounts are BigDecimal, lines are copied, equality ignores scale. */
public record Invoice(String number, BigDecimal total, List<String> lines) {
  public Invoice {
    lines = List.copyOf(lines);
  }

  public boolean isFree() {
    return total.signum() == 0;
  }

  public boolean sameTotal(Invoice other) {
    return total.compareTo(other.total) == 0;
  }
}
