package example.guardrails.service;

import org.springframework.stereotype.Service;

@Service
public class PriceService {
  public long subtotal(long unitPriceCents, int quantity) {
    if (unitPriceCents < 0 || quantity < 0) {
      throw new IllegalArgumentException("Price and quantity must be nonnegative");
    }
    return Math.multiplyExact(unitPriceCents, quantity);
  }
}
