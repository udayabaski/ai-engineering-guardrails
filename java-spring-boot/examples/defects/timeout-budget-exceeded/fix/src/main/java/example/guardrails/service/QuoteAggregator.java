package example.guardrails.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Collects quotes for a SKU within the request's one-second budget, shared by all sources. */
public final class QuoteAggregator {
  static final Duration BUDGET = Duration.ofSeconds(1);
  private static final Logger log = LoggerFactory.getLogger(QuoteAggregator.class);

  private QuoteAggregator() {}

  public static List<String> quotes(String sku, List<QuoteSource> sources) {
    long deadline = System.nanoTime() + BUDGET.toNanos();
    List<String> quotes = new ArrayList<>();
    for (QuoteSource source : sources) {
      Duration remaining = Duration.ofNanos(deadline - System.nanoTime());
      if (remaining.isNegative() || remaining.isZero()) {
        break;
      }
      try {
        quotes.add(source.quote(sku, remaining));
      } catch (TimeoutException e) {
        log.debug("Quote source skipped after its timeout", e);
      }
    }
    return quotes;
  }
}
