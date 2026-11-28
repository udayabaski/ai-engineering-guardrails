package example.guardrails.service;

import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Service;

/** Reserves stock. Singleton bean: called concurrently by request threads. */
@Service
public class Inventory {
  private final AtomicInteger available = new AtomicInteger();

  public void restock(int quantity) {
    available.addAndGet(quantity);
  }

  public boolean reserve() {
    return available.getAndUpdate(n -> n > 0 ? n - 1 : n) > 0;
  }
}
