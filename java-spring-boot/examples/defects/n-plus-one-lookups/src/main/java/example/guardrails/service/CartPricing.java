package example.guardrails.service;

import java.util.List;

/** Prices a cart. */
public final class CartPricing {
  private final Catalog catalog;

  public CartPricing(Catalog catalog) {
    this.catalog = catalog;
  }

  public long total(List<String> skus) {
    long total = 0L;
    for (String sku : skus) {
      total += catalog.price(sku);
    }
    return total;
  }
}
