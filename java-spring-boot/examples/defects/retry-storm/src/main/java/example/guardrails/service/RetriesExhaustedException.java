package example.guardrails.service;

import org.jspecify.annotations.Nullable;

/** All retry attempts failed. */
public class RetriesExhaustedException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public RetriesExhaustedException(int attempts, @Nullable Throwable cause) {
    super("gave up after " + attempts + " attempts", cause);
  }
}
