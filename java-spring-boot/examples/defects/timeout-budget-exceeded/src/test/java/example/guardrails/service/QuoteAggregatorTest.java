package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/** The whole aggregation stays within its budget even when every source is slow. */
class QuoteAggregatorTest {
  private static final QuoteSource SLOW =
      (sku, timeout) -> {
        try {
          Thread.sleep(timeout);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        throw new TimeoutException("no answer within " + timeout);
      };

  @Test
  void slowSourcesCannotExceedTheBudget() {
    long started = System.nanoTime();
    assertThat(QuoteAggregator.quotes("sku-1", List.of(SLOW, SLOW, SLOW))).isEmpty();
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(QuoteAggregator.BUDGET.plusMillis(500));
  }
}
