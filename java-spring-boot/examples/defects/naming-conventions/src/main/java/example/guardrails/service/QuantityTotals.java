package example.guardrails.service;

import java.util.List;

/** Sums order quantities. */
public final class QuantityTotals {
  private QuantityTotals() {}

  public static int total_quantity(List<Integer> line_quantities) {
    int Total = 0;
    for (int quantity : line_quantities) {
      Total += quantity;
    }
    return Total;
  }
}
