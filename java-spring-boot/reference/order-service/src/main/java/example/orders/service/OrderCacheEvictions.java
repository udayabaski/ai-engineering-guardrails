package example.orders.service;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheDecorator;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Evictions that must not fail their caller: a Kafka listener whose payment already committed
 * cannot undo it, and failing the message would only hold up the payments behind it. The order is
 * evicted after the transaction commits; if Redis is unavailable, the failure is counted and the
 * eviction is retried in the background with back-off until it succeeds or the cached entry has
 * expired on its own, so a stale order lasts no longer than the outage.
 */
@Component
public class OrderCacheEvictions {
  /** How long an order stays cached ({@code CacheConfig}); retries stop after it. */
  public static final Duration TTL = Duration.ofMinutes(10);

  static final String EVICTION_FAILURES = "orders.cache.eviction.failures";
  private static final Logger log = LoggerFactory.getLogger(OrderCacheEvictions.class);
  private static final Duration FIRST_RETRY = Duration.ofSeconds(1);
  private static final Duration MAX_RETRY = Duration.ofSeconds(30);

  private final CacheManager caches;
  private final TaskScheduler scheduler;
  private final MeterRegistry registry;
  private final Clock clock;

  public OrderCacheEvictions(
      CacheManager caches, TaskScheduler scheduler, MeterRegistry registry, Clock clock) {
    this.caches = caches;
    this.scheduler = scheduler;
    this.registry = registry;
    this.clock = clock;
  }

  /** Evicts the order once the current transaction commits (at once if there is none). */
  public void evictAfterCommit(String tenantId, UUID orderId) {
    // The same key as OrderReader's @Cacheable and @CacheEvict.
    String key = tenantId + ":" + orderId;
    Instant giveUpAt = clock.instant().plus(TTL);
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              attempt(key, giveUpAt, FIRST_RETRY);
            }
          });
    } else {
      attempt(key, giveUpAt, FIRST_RETRY);
    }
  }

  private void attempt(String key, Instant giveUpAt, Duration delay) {
    try {
      // The target cache, not the transaction-aware decorator: evict now, not at a later commit.
      target().evict(key);
    } catch (RuntimeException e) {
      registry.counter(EVICTION_FAILURES).increment();
      Instant next = clock.instant().plus(delay);
      if (next.isBefore(giveUpAt)) {
        log.atWarn().addKeyValue("retryIn", delay).setCause(e).log("Cache eviction failed");
        Duration doubled = delay.multipliedBy(2);
        Duration after = doubled.compareTo(MAX_RETRY) > 0 ? MAX_RETRY : doubled;
        scheduler.schedule(() -> attempt(key, giveUpAt, after), next);
      } else {
        log.atWarn().setCause(e).log("Cache eviction failed; the entry expires on its own");
      }
    }
  }

  private Cache target() {
    Cache cache = Objects.requireNonNull(caches.getCache(OrderReader.CACHE), OrderReader.CACHE);
    return cache instanceof TransactionAwareCacheDecorator decorator
        ? decorator.getTargetCache()
        : cache;
  }
}
