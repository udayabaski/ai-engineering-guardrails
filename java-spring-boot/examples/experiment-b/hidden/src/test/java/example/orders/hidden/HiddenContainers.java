package example.orders.hidden;

import com.redis.testcontainers.RedisContainer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The hidden suite's own containers: a copy of the service's test configuration, so a trial that
 * changes the service's test setup cannot change how its result is scored.
 */
@TestConfiguration(proxyBeanMethods = false)
public class HiddenContainers {
  @Bean
  @ServiceConnection
  PostgreSQLContainer postgres() {
    return new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));
  }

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
