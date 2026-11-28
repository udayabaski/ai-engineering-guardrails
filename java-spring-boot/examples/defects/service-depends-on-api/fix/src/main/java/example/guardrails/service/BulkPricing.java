package example.guardrails.service;

import java.util.List;

/** Prices several line items. */
public final class BulkPricing {
  /** A line item in service terms; the API layer maps its request DTO to this. */
  public record Line(long unitPriceCents, int quantity) {}

  private final PriceService prices;

  public BulkPricing(PriceService prices) {
    this.prices = prices;
  }

  public long total(List<Line> lines) {
    long total = 0L;
    for (Line line : lines) {
      total += prices.subtotal(line.unitPriceCents(), line.quantity());
    }
    return total;
  }
}
