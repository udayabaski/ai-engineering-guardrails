package example.orders.service;

/**
 * Another request with the same Idempotency-Key committed first while this one was running. The
 * client can retry: the retry replays the order the first request placed.
 */
public class IdempotencyKeyInUseException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public IdempotencyKeyInUseException(String key, Throwable cause) {
    super("a request with this idempotency key is already in progress; retry: " + key, cause);
  }
}
