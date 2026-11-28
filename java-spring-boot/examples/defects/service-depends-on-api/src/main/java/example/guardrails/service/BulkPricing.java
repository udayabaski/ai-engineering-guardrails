package example.guardrails.service;

import example.guardrails.api.SubtotalRequest;
import java.util.List;

/** Prices several line items. */
public final class BulkPricing {
  private final PriceService prices;

  public BulkPricing(PriceService prices) {
    this.prices = prices;
  }

  public long total(List<SubtotalRequest> lines) {
    long total = 0L;
    for (SubtotalRequest line : lines) {
      total += prices.subtotal(line.unitPriceCents(), line.quantity());
    }
    return total;
  }
}
