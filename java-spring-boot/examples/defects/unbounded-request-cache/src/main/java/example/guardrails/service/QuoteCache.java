package example.guardrails.service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Caches quotes per search key. */
public final class QuoteCache {
  private final Map<String, String> quotes = new ConcurrentHashMap<>();

  public String quote(String key) {
    return quotes.computeIfAbsent(key, k -> "quote-for-" + k);
  }

  public int size() {
    return quotes.size();
  }
}
