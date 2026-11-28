package example.guardrails.service;

import java.time.Duration;

/** Pause between retries. */
public final class RetryPause {
  private RetryPause() {}

  /** Returns false if the pause was cut short; the interrupt stays visible to the caller. */
  public static boolean pause(Duration delay) {
    try {
      Thread.sleep(delay);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
