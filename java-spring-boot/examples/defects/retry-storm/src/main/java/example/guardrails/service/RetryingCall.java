package example.guardrails.service;

import java.util.function.Supplier;

/** Calls a flaky dependency, retrying on failure. */
public final class RetryingCall {
  private RetryingCall() {}

  public static <T> T call(Supplier<T> action) {
    while (true) {
      try {
        return action.get();
      } catch (IllegalStateException e) {
        // the dependency is temporarily unavailable; try again
        continue;
      }
    }
  }
}
