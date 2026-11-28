package example.orders.service;

/** A requested SKU does not exist for the tenant. */
public class UnknownProductException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public UnknownProductException(String sku) {
    super("unknown product " + sku);
  }
}
