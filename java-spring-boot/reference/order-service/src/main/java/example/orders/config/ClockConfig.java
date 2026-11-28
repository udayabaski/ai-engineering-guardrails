package example.orders.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** A clock bean, so time-dependent code is testable. */
@Configuration(proxyBeanMethods = false)
public class ClockConfig {
  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }
}
