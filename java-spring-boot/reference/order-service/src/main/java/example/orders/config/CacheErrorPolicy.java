package example.orders.config;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.cache.interceptor.CacheOperationInvocationContext;
import org.springframework.cache.interceptor.CacheResolver;
import org.springframework.cache.interceptor.CacheableOperation;
import org.springframework.cache.interceptor.SimpleCacheErrorHandler;
import org.springframework.cache.support.NoOpCache;
import org.springframework.context.annotation.Configuration;

/**
 * What a Redis failure does to a request.
 *
 * <ul>
 *   <li>A failed read or put is a cache miss: the order is read from the database, so a Redis
 *       outage does not take reads down.
 *   <li>After such a failure, cached reads skip Redis for {@code orders.cache.bypass-for} (30 s by
 *       default), so during an outage only one read per window waits for the Redis timeout.
 *   <li>Evictions never skip Redis. A cancel evicts inside the transaction-aware cache, after
 *       commit, so its failure does not reach this error handler: the request fails after the
 *       change committed, and retrying the cancel (which always evicts) clears the stale order.
 *       Payments evict through OrderCacheEvictions instead, which never fails the message and
 *       retries in the background.
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class CacheErrorPolicy implements CachingConfigurer {
  static final String CACHE_ERRORS = "orders.cache.errors";
  private static final Logger log = LoggerFactory.getLogger(CacheErrorPolicy.class);

  private final MeterRegistry registry;
  private final ObjectProvider<CacheManager> caches;
  private final Clock clock;
  private final Duration bypassFor;
  private volatile Instant bypassUntil = Instant.MIN;

  public CacheErrorPolicy(
      MeterRegistry registry,
      ObjectProvider<CacheManager> caches,
      Clock clock,
      @Value("${orders.cache.bypass-for:30s}") Duration bypassFor) {
    this.registry = registry;
    this.caches = caches;
    this.clock = clock;
    this.bypassFor = bypassFor;
  }

  /** Whether cached reads currently skip Redis after a recent failure. */
  public boolean bypassing() {
    return clock.instant().isBefore(bypassUntil);
  }

  @Override
  public CacheResolver cacheResolver() {
    return new CacheResolver() {
      @Override
      public Collection<? extends Cache> resolveCaches(CacheOperationInvocationContext<?> context) {
        boolean skip = bypassing() && context.getOperation() instanceof CacheableOperation;
        return context.getOperation().getCacheNames().stream()
            .map(name ->
                skip
                    ? new NoOpCache(name)
                    : Objects.requireNonNull(caches.getObject().getCache(name), name))
            .toList();
      }
    };
  }

  @Override
  public CacheErrorHandler errorHandler() {
    // Only get and put degrade; anything else is rethrown by SimpleCacheErrorHandler.
    return new SimpleCacheErrorHandler() {
      @Override
      public void handleCacheGetError(RuntimeException e, Cache cache, Object key) {
        degrade("get", cache, e);
      }

      @Override
      public void handleCachePutError(
          RuntimeException e, Cache cache, Object key, @Nullable Object value) {
        degrade("put", cache, e);
      }
    };
  }

  private void degrade(String operation, Cache cache, RuntimeException e) {
    registry.counter(CACHE_ERRORS, "operation", operation).increment();
    bypassUntil = clock.instant().plus(bypassFor);
    log.atWarn()
        .addKeyValue("cache", cache.getName())
        .addKeyValue("operation", operation)
        .addKeyValue("bypassFor", bypassFor)
        .setCause(e)
        .log("Cache unavailable; reading from the database");
  }
}
