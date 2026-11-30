package example.orders.config;

import io.micrometer.core.instrument.MeterRegistry;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.cache.interceptor.SimpleCacheErrorHandler;
import org.springframework.context.annotation.Configuration;

/**
 * What a Redis failure does to a request. A failed read or put is a cache miss: the order is read
 * from the database, so a Redis outage does not take reads down. A failed eviction or clear fails
 * the request: swallowing it would leave a stale order cached for the whole TTL, and the caller's
 * retry (cancel and payment redelivery always evict) clears it once Redis is back.
 */
@Configuration(proxyBeanMethods = false)
public class CacheErrorPolicy implements CachingConfigurer {
  static final String CACHE_ERRORS = "orders.cache.errors";
  private static final Logger log = LoggerFactory.getLogger(CacheErrorPolicy.class);

  private final MeterRegistry registry;

  public CacheErrorPolicy(MeterRegistry registry) {
    this.registry = registry;
  }

  @Override
  public CacheErrorHandler errorHandler() {
    // Evict and clear errors are rethrown by SimpleCacheErrorHandler.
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
    log.atWarn()
        .addKeyValue("cache", cache.getName())
        .addKeyValue("operation", operation)
        .setCause(e)
        .log("Cache unavailable; reading from the database");
  }
}
