package example.orders.messaging;

import example.orders.config.OrdersProperties;
import example.orders.persistence.OutboxEventEntity;
import example.orders.persistence.OutboxEventRepository;
import java.time.Clock;
import java.util.concurrent.TimeUnit;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Publishes outbox events to Kafka and marks them published in the same transaction. If Kafka is
 * down, the transaction rolls back and the next poll retries: at least once, never lost.
 */
@Component
public class OutboxPublisher {
  private static final long SEND_TIMEOUT_SECONDS = 10;

  private final OutboxEventRepository outbox;
  private final KafkaTemplate<String, String> kafka;
  private final String topic;
  private final Clock clock;

  public OutboxPublisher(
      OutboxEventRepository outbox,
      KafkaTemplate<String, String> kafka,
      OrdersProperties properties,
      Clock clock) {
    this.outbox = outbox;
    this.kafka = kafka;
    this.topic = properties.topics().orders();
    this.clock = clock;
  }

  @Scheduled(fixedDelayString = "${orders.outbox.poll-interval:1s}")
  @Transactional
  public void publishPending() {
    for (OutboxEventEntity event : outbox.findTop100ByPublishedAtIsNullOrderByCreatedAt()) {
      kafka
          .send(topic, event.getAggregateId().toString(), event.getPayload())
          .orTimeout(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
          .join();
      event.markPublished(clock.instant());
    }
  }
}
