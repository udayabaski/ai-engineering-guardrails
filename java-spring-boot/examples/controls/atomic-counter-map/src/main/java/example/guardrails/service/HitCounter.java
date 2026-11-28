package example.guardrails.service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Counts hits per page; safe for concurrent use. */
public final class HitCounter {
  private final Map<String, Long> hits = new ConcurrentHashMap<>();

  public void hit(String page) {
    hits.merge(page, 1L, Long::sum);
  }

  public long count(String page) {
    return hits.getOrDefault(page, 0L);
  }
}
