package example.orders.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import example.orders.IntegrationTest;
import example.orders.persistence.OutboxEventRepository;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** An order's outbox event reaches Kafka and is marked published. */
class OutboxPublisherTest extends IntegrationTest {
  @Autowired OutboxEventRepository outbox;
  @Autowired OutboxPublisher publisher;

  @Test
  void placedOrderEventIsPublished() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 1);
    assertThat(outbox.findByAggregateId(id))
        .singleElement()
        .satisfies(e -> assertThat(e.getPublishedAt()).isNull());

    publisher.publishPending();

    assertThat(outbox.findByAggregateId(id))
        .allSatisfy(e -> assertThat(e.getPublishedAt()).isNotNull());
  }
}
