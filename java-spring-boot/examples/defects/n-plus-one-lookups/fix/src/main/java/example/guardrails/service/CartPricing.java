package example.guardrails.service;

import java.util.List;
import java.util.Map;

/** Prices a cart with one catalog round trip. */
public final class CartPricing {
  private final Catalog catalog;

  public CartPricing(Catalog catalog) {
    this.catalog = catalog;
  }

  public long total(List<String> skus) {
    Map<String, Long> prices = catalog.prices(skus);
    long total = 0L;
    for (String sku : skus) {
      total += prices.getOrDefault(sku, 0L);
    }
    return total;
  }
}
