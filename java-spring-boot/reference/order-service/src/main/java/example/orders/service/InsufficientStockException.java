package example.orders.service;

/** Not enough stock for a requested item. */
public class InsufficientStockException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public InsufficientStockException(String sku) {
    super("insufficient stock for " + sku);
  }
}
