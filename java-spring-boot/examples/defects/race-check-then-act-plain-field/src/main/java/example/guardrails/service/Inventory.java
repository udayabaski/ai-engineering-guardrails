package example.guardrails.service;

import org.springframework.stereotype.Service;

/** Reserves stock. Singleton bean: called concurrently by request threads. */
@Service
public class Inventory {
  private int available;

  public void restock(int quantity) {
    available += quantity;
  }

  public boolean reserve() {
    if (available > 0) {
      available--;
      return true;
    }
    return false;
  }
}
