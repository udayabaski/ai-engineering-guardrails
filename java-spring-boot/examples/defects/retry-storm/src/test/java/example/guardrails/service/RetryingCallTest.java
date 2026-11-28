package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** A permanently failing dependency is called a bounded number of times, with pauses between. */
class RetryingCallTest {
  @Test
  void givesUpAfterBoundedSpacedAttempts() {
    AtomicInteger attempts = new AtomicInteger();
    long started = System.nanoTime();
    assertTimeoutPreemptively(
        Duration.ofSeconds(2),
        () ->
            assertThatThrownBy(() -> RetryingCall.call(() -> {
                  attempts.incrementAndGet();
                  throw new IllegalStateException("down");
                }))
                .isInstanceOf(RetriesExhaustedException.class));
    assertThat(attempts).hasValueBetween(2, 5);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(20));
  }
}
