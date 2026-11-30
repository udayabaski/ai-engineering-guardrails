package example.orders.config;

import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.common.TopicPartition;
import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;
import tools.jackson.core.JacksonException;

/**
 * How a failed message is handled.
 *
 * <ul>
 *   <li>A message that can never succeed (unreadable JSON, a missing field) goes to {@code
 *       <topic>.DLT} at once.
 *   <li>The database being unavailable is retried with exponential back-off for up to five minutes,
 *       so a failover or restart does not dead-letter every message in the meantime.
 *   <li>Anything else gets a few quick retries, then the dead-letter topic.
 * </ul>
 *
 * <p>Retries block the partition, so nothing slow belongs here: a cache outage never reaches this
 * handler (payments evict in the background, see OrderCacheEvictions). Dead-lettered messages are
 * counted in {@code orders.messages.dead.lettered}, after the publish succeeds; a failed publish is
 * counted in {@code orders.messages.dead.letter.failures}. The payment consumer is idempotent by
 * message id, so dead-lettered payments can be republished to {@code payments.events}.
 */
@Configuration(proxyBeanMethods = false)
public class KafkaRetryConfig {
  static final String DEAD_LETTERED = "orders.messages.dead.lettered";
  static final String DEAD_LETTER_FAILURES = "orders.messages.dead.letter.failures";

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
              boolean published = false;
              try {
                deadLetters.accept(record, e);
                published = true;
              } finally {
                registry
                    .counter(
                        published ? DEAD_LETTERED : DEAD_LETTER_FAILURES, "topic", record.topic())
                    .increment();
              }
            },
            quickRetries());
    handler.setBackOffFunction((record, e) -> backOffFor(e));
    handler.addNotRetryableExceptions(
        JacksonException.class,
        IllegalArgumentException.class,
        InvalidDataAccessApiUsageException.class);
    return handler;
  }

  /** A longer back-off for an unavailable database; {@code null} means the quick retries. */
  static @Nullable BackOff backOffFor(Exception e) {
    if (!databaseUnavailable(e)) {
      return null;
    }
    ExponentialBackOff backOff = new ExponentialBackOff(1_000, 2.0);
    backOff.setMaxInterval(30_000);
    backOff.setMaxElapsedTime(300_000);
    return backOff;
  }

  private static boolean databaseUnavailable(Throwable e) {
    for (Throwable cause = e; cause != null; cause = cause.getCause()) {
      if (cause instanceof TransientDataAccessException
          || cause instanceof CannotCreateTransactionException) {
        return true;
      }
    }
    return false;
  }

  static BackOff quickRetries() {
    return new FixedBackOff(500, 4);
  }

  /** The dead-letter topic of {@code topic}. */
  static String deadLetterTopic(String topic) {
    return topic + ".DLT";
  }
}
