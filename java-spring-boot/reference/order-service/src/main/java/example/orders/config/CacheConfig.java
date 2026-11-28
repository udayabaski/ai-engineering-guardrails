package example.orders.config;

import example.orders.service.OrderReader;
import example.orders.service.OrderView;
import java.time.Duration;
import org.springframework.boot.cache.autoconfigure.RedisCacheManagerBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;
import tools.jackson.databind.json.JsonMapper;

/**
 * Redis cache for order reads. Values are JSON of one known type (no Java serialization), entries
 * expire, and the cache is transaction-aware: puts and evictions happen only after the database
 * transaction commits, so a rolled-back change never reaches the cache.
 */
@Configuration(proxyBeanMethods = false)
public class CacheConfig {
  @Bean
  RedisCacheManagerBuilderCustomizer orderCache(JsonMapper json) {
    RedisCacheConfiguration orders =
        RedisCacheConfiguration.defaultCacheConfig()
            .entryTtl(Duration.ofMinutes(10))
            .disableCachingNullValues()
            .serializeValuesWith(
                SerializationPair.fromSerializer(
                    new JacksonJsonRedisSerializer<>(json, OrderView.class)));
    return builder -> builder.transactionAware().withCacheConfiguration(OrderReader.CACHE, orders);
  }
}
