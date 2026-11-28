package example.guardrails.service;

import java.time.Duration;

/** Pause between retries. */
public final class RetryPause {
  private RetryPause() {}

  /** Returns false if the pause was cut short. */
  public static boolean pause(Duration delay) {
    try {
      Thread.sleep(delay);
      return true;
    } catch (InterruptedException e) {
      return false;
    }
  }
}
