package example.orders.service;

/** An Idempotency-Key was reused with a different request. */
public class IdempotencyConflictException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public IdempotencyConflictException(String key) {
    super("idempotency key reused with a different request: " + key);
  }
}
