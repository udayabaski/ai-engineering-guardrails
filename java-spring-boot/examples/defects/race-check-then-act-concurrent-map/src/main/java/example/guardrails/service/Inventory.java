package example.guardrails.service;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.stereotype.Service;

/** Reserves stock. Singleton bean: called concurrently by request threads. */
@Service
public class Inventory {
  private final ConcurrentMap<String, Integer> stock = new ConcurrentHashMap<>();

  public void restock(String sku, int quantity) {
    stock.merge(sku, quantity, Integer::sum);
  }

  public boolean reserve(String sku) {
    Integer available = stock.get(sku);
    if (available != null && available > 0) {
      stock.put(sku, available - 1);
      return true;
    }
    return false;
  }
}
