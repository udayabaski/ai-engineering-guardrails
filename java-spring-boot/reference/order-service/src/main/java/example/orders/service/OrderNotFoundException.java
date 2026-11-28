package example.orders.service;

import java.util.UUID;

/** The order does not exist, or the caller may not see it (same answer, so ids do not leak). */
public class OrderNotFoundException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public OrderNotFoundException(UUID id) {
    super("order " + id + " not found");
  }
}
