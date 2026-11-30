package example.orders.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheDecorator;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Evictions that must not hold up their caller: a Kafka listener whose payment already committed
 * cannot undo it, and waiting for Redis would only hold up the payments behind it.
 *
 * <p>The caller never touches Redis. After commit it adds the order's key to a bounded set of
 * pending keys (a key pending twice is evicted once) and returns. One dedicated thread, shared with
 * nothing else, evicts the pending keys. If Redis fails, that thread stops, waits with back-off (1
 * s doubling to 30 s), and then probes with the first key; an outage costs one timeout per back-off
 * interval, not one per key. A key is dropped when the set is full or when its cached entry would
 * have expired anyway (the cache TTL), so a stale order lasts no longer than the outage, and at
 * most the TTL.
 */
@Component
public class OrderCacheEvictions implements DisposableBean {
  /** How long an order stays cached ({@code CacheConfig}); a pending eviction is dropped after. */
  public static final Duration TTL = Duration.ofMinutes(10);

  static final int MAX_PENDING = 10_000;
  static final String FAILURES = "orders.cache.eviction.failures";
  static final String DROPPED = "orders.cache.evictions.dropped";
  static final String PENDING = "orders.cache.evictions.pending";
  private static final Logger log = LoggerFactory.getLogger(OrderCacheEvictions.class);
  private static final Duration FIRST_BACK_OFF = Duration.ofSeconds(1);
  private static final Duration MAX_BACK_OFF = Duration.ofSeconds(30);

  private final CacheManager caches;
  private final MeterRegistry registry;
  private final Clock clock;
  private final Map<String, Instant> pending = new ConcurrentHashMap<>();
  private final AtomicBoolean sweepScheduled = new AtomicBoolean();
  private final ScheduledExecutorService executor =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().name("order-cache-evictions").daemon().factory());
  private final AtomicReference<Duration> backOff = new AtomicReference<>(Duration.ZERO);

  public OrderCacheEvictions(CacheManager caches, MeterRegistry registry, Clock clock) {
    this.caches = caches;
    this.registry = registry;
    this.clock = clock;
    registry.gaugeMapSize(PENDING, Tags.empty(), pending);
  }

  /** Evicts the order once the current transaction commits (at once if there is none). */
  public void evictAfterCommit(String tenantId, UUID orderId) {
    // The same key as OrderReader's @Cacheable and @CacheEvict.
    String key = tenantId + ":" + orderId;
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              markPending(key);
            }
          });
    } else {
      markPending(key);
    }
  }

  /** Keys waiting to be evicted. */
  int pending() {
    return pending.size();
  }

  private void markPending(String key) {
    if (pending.size() >= MAX_PENDING && !pending.containsKey(key)) {
      drop("full");
      return;
    }
    pending.put(key, clock.instant().plus(TTL));
    requestSweep(Duration.ZERO);
  }

  private void requestSweep(Duration delay) {
    if (sweepScheduled.compareAndSet(false, true)) {
      try {
        executor.schedule(this::sweep, delay.toMillis(), TimeUnit.MILLISECONDS);
      } catch (RejectedExecutionException e) {
        // Shutting down: the entries expire on their own.
        sweepScheduled.set(false);
        drop("shutdown");
      }
    }
  }

  /**
   * Runs on the executor thread. The sweep stays "scheduled" while it runs, so keys added meanwhile
   * do not start another sweep: one decision at the end, either the next back-off probe or, after a
   * clean pass, an immediate sweep for any keys added during it.
   */
  private void sweep() {
    for (Map.Entry<String, Instant> entry : List.copyOf(pending.entrySet())) {
      if (entry.getValue().isBefore(clock.instant())) {
        pending.remove(entry.getKey(), entry.getValue());
        drop("expired");
        continue;
      }
      try {
        target().evict(entry.getKey());
        pending.remove(entry.getKey(), entry.getValue());
      } catch (RuntimeException e) {
        registry.counter(FAILURES).increment();
        Duration retryIn = backOff.updateAndGet(OrderCacheEvictions::next);
        log.atWarn()
            .addKeyValue("pending", pending.size())
            .addKeyValue("retryIn", retryIn)
            .setCause(e)
            .log("Cache eviction failed; retrying the pending evictions later");
        sweepScheduled.set(false);
        requestSweep(retryIn);
        return;
      }
    }
    backOff.set(Duration.ZERO);
    sweepScheduled.set(false);
    if (!pending.isEmpty()) {
      requestSweep(Duration.ZERO); // keys added during this sweep
    }
  }

  private static Duration next(Duration backOff) {
    if (backOff.isZero()) {
      return FIRST_BACK_OFF;
    }
    Duration doubled = backOff.multipliedBy(2);
    return doubled.compareTo(MAX_BACK_OFF) > 0 ? MAX_BACK_OFF : doubled;
  }

  private void drop(String reason) {
    registry.counter(DROPPED, "reason", reason).increment();
  }

  private Cache target() {
    Cache cache = Objects.requireNonNull(caches.getCache(OrderReader.CACHE), OrderReader.CACHE);
    // The target cache, not the transaction-aware decorator: evict now, not at a later commit.
    return cache instanceof TransactionAwareCacheDecorator decorator
        ? decorator.getTargetCache()
        : cache;
  }

  @Override
  public void destroy() {
    executor.shutdownNow();
  }
}
