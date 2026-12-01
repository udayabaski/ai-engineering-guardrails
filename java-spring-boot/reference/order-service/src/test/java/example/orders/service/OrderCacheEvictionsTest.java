package example.orders.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.awaitility.Awaitility.await;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.cache.support.SimpleCacheManager;

/**
 * Guards the background evictions: the caller never waits for Redis, a pending key is evicted once,
 * an outage costs one probe per back-off interval (not one per key), and every key is either
 * evicted when Redis is back or dropped when its cached entry would have expired anyway.
 */
class OrderCacheEvictionsTest {
  /**
   * A cache whose evictions fail (or hang) while it is "down", and that records what it evicted.
   */
  static final class FlakyCache extends ConcurrentMapCache {
    volatile boolean down;
    volatile Duration hang = Duration.ZERO;
    volatile boolean errorOnce;
    final AtomicInteger attempts = new AtomicInteger();
    final Set<Object> evicted = ConcurrentHashMap.newKeySet();

    FlakyCache() {
      super(OrderReader.CACHE);
    }

    @Override
    public void evict(Object key) {
      attempts.incrementAndGet();
      if (errorOnce) {
        errorOnce = false;
        throw new AssertionError("an unexpected error, not a RuntimeException");
      }
      if (!hang.isZero()) {
        try {
          Thread.sleep(hang);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      if (down) {
        throw new IllegalStateException("Redis unavailable");
      }
      evicted.add(key);
    }
  }

  /** A clock the test moves forward. */
  static final class MovableClock extends Clock {
    volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private final FlakyCache cache = new FlakyCache();
  private final MovableClock clock = new MovableClock();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final OrderCacheEvictions evictions = evictions();

  private OrderCacheEvictions evictions() {
    SimpleCacheManager manager = new SimpleCacheManager();
    manager.setCaches(List.of(cache));
    manager.afterPropertiesSet();
    // A short retry after an unexpected failure, so the test does not wait the production 30 s.
    return new OrderCacheEvictions(manager, meters, clock, Duration.ofMillis(100));
  }

  @AfterEach
  void stop() {
    evictions.destroy();
  }

  private double count(String name, String... tags) {
    var counter = meters.find(name).tags(tags).counter();
    return counter == null ? 0 : counter.count();
  }

  @Test
  void theCallerNeverWaitsForRedis() {
    cache.hang = Duration.ofSeconds(2);
    long start = System.nanoTime();
    for (int i = 0; i < 10; i++) {
      evictions.evictAfterCommit("t", UUID.randomUUID());
    }
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(500));
  }

  @Test
  void pendingKeysAreEvictedOnceRedisIsBack() {
    cache.down = true;
    UUID order = UUID.randomUUID();
    evictions.evictAfterCommit("t", order);
    evictions.evictAfterCommit("t", order); // a redelivery: still one pending key
    evictions.evictAfterCommit("t", UUID.randomUUID());
    await().atMost(Duration.ofSeconds(5)).until(() -> count(OrderCacheEvictions.FAILURES) >= 1);
    assertThat(evictions.pending()).isEqualTo(2);

    cache.down = false;
    await().atMost(Duration.ofSeconds(10)).until(() -> evictions.pending() == 0);
    assertThat(cache.evicted).hasSize(2).contains("t:" + order);
  }

  @Test
  void anOutageCostsOneProbePerBackOffNotOnePerKey() throws InterruptedException {
    cache.down = true;
    for (int i = 0; i < 50; i++) {
      evictions.evictAfterCommit("t", UUID.randomUUID());
    }
    await().atMost(Duration.ofSeconds(5)).until(() -> cache.attempts.get() >= 1);
    Thread.sleep(Duration.ofMillis(500)); // inside the first back-off interval (1 s)
    assertThat(cache.attempts.get()).isEqualTo(1);
    assertThat(evictions.pending()).isEqualTo(50);
  }

  @Test
  void aKeyIsDroppedOnceItsCachedEntryWouldHaveExpired() {
    cache.down = true;
    evictions.evictAfterCommit("t", UUID.randomUUID());
    await().atMost(Duration.ofSeconds(5)).until(() -> cache.attempts.get() >= 1);

    clock.now = clock.now.plus(OrderCacheEvictions.TTL).plusSeconds(1);
    await().atMost(Duration.ofSeconds(5)).until(() -> evictions.pending() == 0);
    assertThat(count(OrderCacheEvictions.DROPPED, "reason", "expired")).isEqualTo(1);
  }

  @Test
  void anUnexpectedErrorDoesNotStopEvictions() {
    cache.errorOnce = true;
    evictions.evictAfterCommit("t", UUID.randomUUID());
    await().atMost(Duration.ofSeconds(5)).until(() -> cache.attempts.get() >= 1);

    UUID later = UUID.randomUUID();
    evictions.evictAfterCommit("t", later);
    await().atMost(Duration.ofSeconds(5)).until(() -> evictions.pending() == 0);
    assertThat(cache.evicted).contains("t:" + later);
  }

  @Test
  void keysArrivingDuringAnOutageDoNotCauseExtraProbes() throws InterruptedException {
    cache.down = true;
    evictions.evictAfterCommit("t", UUID.randomUUID());
    await().atMost(Duration.ofSeconds(5)).until(() -> cache.attempts.get() >= 1);
    long until = System.nanoTime() + Duration.ofMillis(600).toNanos();
    while (System.nanoTime() < until) { // inside the first back-off interval (1 s)
      evictions.evictAfterCommit("t", UUID.randomUUID());
      Thread.sleep(Duration.ofMillis(5));
    }
    assertThat(cache.attempts.get()).isEqualTo(1);
  }

  @Test
  void everyExpiredKeyIsDroppedEvenWhileRedisIsDown() {
    cache.down = true;
    for (int i = 0; i < 20; i++) {
      evictions.evictAfterCommit("t", UUID.randomUUID());
    }
    await().atMost(Duration.ofSeconds(5)).until(() -> cache.attempts.get() >= 1);
    clock.now = clock.now.plus(OrderCacheEvictions.TTL).plusSeconds(1);
    UUID live = UUID.randomUUID();
    evictions.evictAfterCommit("t", live); // still needed: not expired

    await().atMost(Duration.ofSeconds(10)).until(() -> evictions.pending() == 1);
    assertThat(count(OrderCacheEvictions.DROPPED, "reason", "expired")).isEqualTo(20);
  }

  @Test
  void theQueueIsBounded() {
    cache.down = true;
    for (int i = 0; i <= OrderCacheEvictions.MAX_PENDING; i++) {
      evictions.evictAfterCommit("t", UUID.randomUUID());
    }
    assertThat(evictions.pending()).isLessThanOrEqualTo(OrderCacheEvictions.MAX_PENDING);
    assertThat(count(OrderCacheEvictions.DROPPED, "reason", "full")).isGreaterThanOrEqualTo(1);
  }

  @Test
  void itNeverThrowsEvenAfterShutdown() {
    evictions.destroy();
    assertThatNoException().isThrownBy(() -> evictions.evictAfterCommit("t", UUID.randomUUID()));
    assertThat(count(OrderCacheEvictions.DROPPED, "reason", "shutdown")).isEqualTo(1);
  }
}
