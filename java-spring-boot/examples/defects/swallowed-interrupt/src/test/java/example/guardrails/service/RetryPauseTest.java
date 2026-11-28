package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/** An interrupted pause leaves the thread interrupted. */
class RetryPauseTest {
  @Test
  void keepsInterruptFlag() {
    Thread.currentThread().interrupt();
    try {
      assertThat(RetryPause.pause(Duration.ofMillis(10))).isFalse();
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }
}
