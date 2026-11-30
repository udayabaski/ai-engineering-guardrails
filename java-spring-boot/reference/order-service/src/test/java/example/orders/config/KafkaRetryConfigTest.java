package example.orders.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListenerContainer;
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
    // A conflict is not an outage: a deadlock or lock timeout gets the quick retries.
    assertThat(KafkaRetryConfig.backOffFor(new CannotAcquireLockException("deadlock"))).isNull();
  }

  /** Fails the record {@code attempts} times through the configured handler. */
  private static int recoveredAfter(Exception failure, int attempts) {
    AtomicInteger recovered = new AtomicInteger();
    DefaultErrorHandler handler =
        KafkaRetryConfig.errorHandler((record, e) -> recovered.incrementAndGet());
    ConsumerRecord<String, String> record =
        new ConsumerRecord<>("payments.events", 0, 0L, "t", "{}");
    Consumer<?, ?> consumer = mock();
    MessageListenerContainer container = mock(); // not running: back-off sleeps are skipped
    for (int i = 1; i <= attempts; i++) {
      if (handler.handleOne(failure, record, consumer, container)) {
        return i;
      }
    }
    return recovered.get() == 0 ? -1 : attempts;
  }

  @Test
  void theHandlerRetriesAnUnreachableDatabaseLongerThanOtherFailures() {
    // Quick retries: the fifth failure (four retries) dead-letters.
    assertThat(recoveredAfter(new IllegalStateException("bug"), 20)).isEqualTo(5);
    // Long back-off: after ten failures (about 2.5 minutes of back-off) it is still retrying.
    assertThat(
            recoveredAfter(
                new RuntimeException(new DataAccessResourceFailureException("connection lost")),
                10))
        .isEqualTo(-1);
  }

  @Test
  void aMessageThatCanNeverSucceedIsDeadLetteredAtOnce() {
    assertThat(recoveredAfter(new RuntimeException(new IllegalArgumentException("no id")), 5))
        .isEqualTo(1);
  }

  @Test
  void aDeadLetterIsCountedOnlyOncePublished() {
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    ConsumerRecord<String, String> record =
        new ConsumerRecord<>("payments.events", 0, 0L, "t", "{}");

    KafkaRetryConfig.counted((r, e) -> {}, meters).accept(record, new IllegalStateException());
    assertThatThrownBy(() ->
            KafkaRetryConfig.counted(
                    (r, e) -> {
                      throw new IllegalStateException("broker down");
                    },
                    meters)
                .accept(record, new IllegalStateException()))
        .hasMessage("broker down");

    assertThat(meters.get(KafkaRetryConfig.DEAD_LETTERED).counter().count()).isEqualTo(1);
    assertThat(meters.get(KafkaRetryConfig.DEAD_LETTER_FAILURES).counter().count()).isEqualTo(1);
  }

  @Test
  void deadLettersGoToTheDeclaredTopic() {
    assertThat(KafkaRetryConfig.deadLetterTopic("payments.events"))
        .isEqualTo("payments.events.DLT");
  }
}
