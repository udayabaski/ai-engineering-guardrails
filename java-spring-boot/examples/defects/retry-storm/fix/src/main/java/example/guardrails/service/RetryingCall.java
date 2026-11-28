package example.guardrails.service;

import java.time.Duration;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/** Calls a flaky dependency: at most three attempts, with exponential backoff between them. */
public final class RetryingCall {
  private static final int MAX_ATTEMPTS = 3;
  private static final Duration FIRST_BACKOFF = Duration.ofMillis(20);

  private RetryingCall() {}

  public static <T> T call(Supplier<T> action) {
    @Nullable IllegalStateException last = null;
    for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
      try {
        return action.get();
      } catch (IllegalStateException e) {
        last = e;
        if (attempt < MAX_ATTEMPTS) {
          pause(FIRST_BACKOFF.multipliedBy(1L << (attempt - 1)), attempt);
        }
      }
    }
    throw new RetriesExhaustedException(MAX_ATTEMPTS, last);
  }

  private static void pause(Duration backoff, int attempt) {
    try {
      Thread.sleep(backoff);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RetriesExhaustedException(attempt, e); // interrupted: stop retrying, keep the reason
    }
  }
}
