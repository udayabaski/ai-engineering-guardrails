package example.guardrails.service;

import java.util.List;

/** Sums order quantities. */
public final class QuantityTotals {
  private QuantityTotals() {}

  public static int totalQuantity(List<Integer> lineQuantities) {
    int total = 0;
    for (int quantity : lineQuantities) {
      total += quantity;
    }
    return total;
  }
}
