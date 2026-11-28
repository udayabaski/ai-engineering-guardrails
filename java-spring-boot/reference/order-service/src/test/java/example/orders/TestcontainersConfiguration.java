package example.orders;

import com.redis.testcontainers.RedisContainer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Real PostgreSQL, Kafka and Redis, wired into Spring Boot by service connections. */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {
  @Bean
  @ServiceConnection
  PostgreSQLContainer postgres() {
    return new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));
  }

  /**
   * The JVM image, not apache/kafka-native: the native image intermittently segfaults during its
   * setup step on arm64 (about one start in ten), which fails the whole test context.
   */
  @Bean
  @ServiceConnection
  KafkaContainer kafka() {
    return new KafkaContainer(DockerImageName.parse("apache/kafka:4.1.0"));
  }

  @Bean
  @ServiceConnection
  RedisContainer redis() {
    return new RedisContainer(DockerImageName.parse("redis:8-alpine"));
  }
}
