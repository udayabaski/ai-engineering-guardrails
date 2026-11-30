package example.orders.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.core.JacksonException;

/**
 * Guards the retry classification: a message that can never succeed is dead-lettered at once (no
 * retries holding up its partition); a transient failure is retried.
 */
class KafkaRetryConfigTest {
  private static DefaultErrorHandler handler() {
    KafkaTemplate<String, String> kafka = mock();
    return (DefaultErrorHandler)
        new KafkaRetryConfig().kafkaErrorHandler(kafka, new SimpleMeterRegistry());
  }

  @Test
  void unreadableOrInvalidMessagesAreNotRetried() {
    for (Class<? extends Exception> fatal :
        List.of(
            JacksonException.class,
            IllegalArgumentException.class,
            InvalidDataAccessApiUsageException.class)) {
      // removeClassification returns the previous classification: false means "not retryable".
      assertThat(handler().removeClassification(fatal)).as(fatal.getSimpleName()).isFalse();
    }
  }

  @Test
  void transientFailuresAreRetried() {
    assertThat(handler().removeClassification(TransientDataAccessResourceException.class)).isNull();
  }

  @Test
  void anUnavailableDatabaseIsRetriedLonger() {
    var backOff =
        KafkaRetryConfig.backOffFor(
            new RuntimeException(new TransientDataAccessResourceException("connection refused")));
    assertThat(backOff)
        .isInstanceOfSatisfying(
            ExponentialBackOff.class,
            exponential -> assertThat(exponential.getMaxElapsedTime()).isEqualTo(300_000));
    assertThat(KafkaRetryConfig.backOffFor(new CannotCreateTransactionException("down")))
        .isInstanceOf(ExponentialBackOff.class);
  }

  @Test
  void otherFailuresGetTheQuickRetries() {
    assertThat(KafkaRetryConfig.backOffFor(new IllegalStateException("bug"))).isNull();
  }

  @Test
  void deadLettersGoToTheDeclaredTopic() {
    assertThat(KafkaRetryConfig.deadLetterTopic("payments.events"))
        .isEqualTo("payments.events.DLT");
  }
}
