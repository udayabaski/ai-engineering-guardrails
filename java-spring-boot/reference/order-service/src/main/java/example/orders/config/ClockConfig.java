package example.orders.config;

import java.time.Clock;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The application clock, at the database's precision. PostgreSQL stores timestamps in microseconds,
 * while Linux clocks report nanoseconds: an instant kept in memory would differ from the same
 * instant read back, so an idempotent replay would not return an identical response.
 */
@Configuration(proxyBeanMethods = false)
public class ClockConfig {
  @Bean
  Clock clock() {
    return databasePrecision(Clock.systemUTC());
  }

  static Clock databasePrecision(Clock source) {
    return Clock.tick(source, Duration.ofNanos(1_000));
  }
}
