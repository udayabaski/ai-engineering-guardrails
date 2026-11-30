package example.orders.config;

import example.orders.service.OrderCacheEvictions;
import example.orders.service.OrderReader;
import example.orders.service.OrderView;
import org.springframework.boot.cache.autoconfigure.RedisCacheManagerBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;
import tools.jackson.databind.json.JsonMapper;

/**
 * Redis cache for order reads. Values are JSON of one known type (no Java serialization), entries
 * expire, and the cache is transaction-aware: puts and evictions happen only after the database
 * transaction commits, so a rolled-back change never reaches the cache. Writes are immediate: an
 * eviction has reached Redis before the request that caused it returns, so the caller's next read
 * never sees the old value (the default writer may evict asynchronously, after the response).
 */
@Configuration(proxyBeanMethods = false)
public class CacheConfig {
  @Bean
  RedisCacheManagerBuilderCustomizer orderCache(JsonMapper json, RedisConnectionFactory redis) {
    RedisCacheConfiguration orders =
        RedisCacheConfiguration.defaultCacheConfig()
            .entryTtl(OrderCacheEvictions.TTL)
            .disableCachingNullValues()
            .serializeValuesWith(
                SerializationPair.fromSerializer(
                    new JacksonJsonRedisSerializer<>(json, OrderView.class)));
    RedisCacheWriter immediate = RedisCacheWriter.create(redis, writer -> writer.immediateWrites());
    return builder ->
        builder
            .cacheWriter(immediate)
            .transactionAware()
            .withCacheConfiguration(OrderReader.CACHE, orders);
  }
}
