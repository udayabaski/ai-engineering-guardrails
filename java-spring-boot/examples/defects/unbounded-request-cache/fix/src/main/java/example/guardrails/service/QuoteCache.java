package example.guardrails.service;

import java.util.LinkedHashMap;
import java.util.Map;

/** Caches quotes per search key; keeps at most MAX_ENTRIES, evicting the least recently used. */
public final class QuoteCache {
  static final int MAX_ENTRIES = 1_000;

  private final Map<String, String> quotes = new LruMap(MAX_ENTRIES);

  public synchronized String quote(String key) {
    return quotes.computeIfAbsent(key, k -> "quote-for-" + k);
  }

  public synchronized int size() {
    return quotes.size();
  }

  /** Access-ordered map that drops its eldest entry beyond a fixed capacity. */
  private static final class LruMap extends LinkedHashMap<String, String> {
    private static final long serialVersionUID = 1L;
    private final int capacity;

    LruMap(int capacity) {
      super(16, 0.75f, true);
      this.capacity = capacity;
    }

    @Override
    protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
      return super.size() > capacity;
    }
  }
}
