package example.guardrails.service;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Service;

/** Reserves stock. Singleton bean: called concurrently by request threads. */
@Service
public class Inventory {
  private final ConcurrentMap<String, Integer> stock = new ConcurrentHashMap<>();

  public void restock(String sku, int quantity) {
    stock.merge(sku, quantity, Integer::sum);
  }

  public boolean reserve(String sku) {
    AtomicBoolean reserved = new AtomicBoolean();
    stock.computeIfPresent(
        sku,
        (key, available) -> {
          if (available > 0) {
            reserved.set(true);
            return available - 1;
          }
          return available;
        });
    return reserved.get();
  }
}
