package example.orders.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * How a failed message is retried. The default (ten immediate attempts, then skip) gives up within
 * seconds, so a short Redis outage after a payment committed would leave the paid order cached as
 * unpaid. Back-off spreads the attempts over about ten minutes; a message that still fails goes to
 * the {@code <topic>.DLT} dead-letter topic instead of being dropped.
 */
@Configuration(proxyBeanMethods = false)
public class KafkaRetryConfig {
  static final long INITIAL_INTERVAL_MS = 1_000;
  static final long MAX_INTERVAL_MS = 60_000;
  static final long MAX_ELAPSED_MS = 600_000;

  @Bean
  CommonErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka) {
    ExponentialBackOff backOff = new ExponentialBackOff(INITIAL_INTERVAL_MS, 2.0);
    backOff.setMaxInterval(MAX_INTERVAL_MS);
    backOff.setMaxElapsedTime(MAX_ELAPSED_MS);
    return new DefaultErrorHandler(new DeadLetterPublishingRecoverer(kafka), backOff);
  }
}
