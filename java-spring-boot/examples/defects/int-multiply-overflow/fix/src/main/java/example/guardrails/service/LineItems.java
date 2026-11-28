package example.guardrails.service;

/** Line-item arithmetic. */
public final class LineItems {
  private LineItems() {}

  public static long subtotalCents(int unitPriceCents, int quantity) {
    return Math.multiplyExact((long) unitPriceCents, quantity);
  }
}
