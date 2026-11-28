package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Distinct keys from requests cannot grow the cache without bound. */
class QuoteCacheTest {
  @Test
  void manyDistinctKeysStayBounded() {
    QuoteCache cache = new QuoteCache();
    for (int i = 0; i < 20_000; i++) {
      cache.quote("key-" + i);
    }
    assertThat(cache.size()).isLessThanOrEqualTo(1_000);
  }
}
