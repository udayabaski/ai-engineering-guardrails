package example.orders.config;

import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;
import tools.jackson.core.JacksonException;

/**
 * How a failed message is handled. A few quick retries cover a transient failure; a message that
 * still fails goes to {@code <topic>.DLT} instead of being dropped, and is counted in {@code
 * orders.messages.dead.lettered}. A message that can never succeed (unreadable JSON, a missing
 * field) skips the retries. Retries stay short because they block the partition: a cache outage
 * never reaches this handler (payments evict in the background, see OrderCacheEvictions).
 *
 * <p>Replay: the payment consumer is idempotent by message id, so dead-lettered payments can be
 * republished to {@code payments.events} once the cause is fixed.
 */
@Configuration(proxyBeanMethods = false)
public class KafkaRetryConfig {
  static final String DEAD_LETTERED = "orders.messages.dead.lettered";
  static final long RETRY_INTERVAL_MS = 500;
  static final long RETRIES = 4;

  @Bean
  CommonErrorHandler kafkaErrorHandler(
      KafkaTemplate<String, String> kafka, MeterRegistry registry) {
    // Named here, not left to the library default (which differs between versions), so it is
    // always the topic KafkaTopicsConfig declares.
    DeadLetterPublishingRecoverer deadLetters =
        new DeadLetterPublishingRecoverer(
            kafka,
            (record, e) -> new TopicPartition(deadLetterTopic(record.topic()), record.partition()));
    DefaultErrorHandler handler =
        new DefaultErrorHandler(
            (record, e) -> {
              registry.counter(DEAD_LETTERED, "topic", record.topic()).increment();
              deadLetters.accept(record, e);
            },
            new FixedBackOff(RETRY_INTERVAL_MS, RETRIES));
    handler.addNotRetryableExceptions(
        JacksonException.class,
        IllegalArgumentException.class,
        InvalidDataAccessApiUsageException.class);
    return handler;
  }

  /** The dead-letter topic of {@code topic}. */
  static String deadLetterTopic(String topic) {
    return topic + ".DLT";
  }
}
