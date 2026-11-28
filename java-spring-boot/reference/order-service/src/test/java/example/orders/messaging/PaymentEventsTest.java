package example.orders.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import example.orders.IntegrationTest;
import example.orders.persistence.OrderStatus;
import example.orders.persistence.PaymentRepository;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;

/** Guards idempotent consumption: a redelivered payment message is recorded once. */
class PaymentEventsTest extends IntegrationTest {
  @Autowired KafkaTemplate<String, String> kafka;
  @Autowired PaymentRepository payments;

  private void send(String messageId, String tenant, UUID orderId) {
    String payload =
        "{\"messageId\":\""
            + messageId
            + "\",\"tenantId\":\""
            + tenant
            + "\",\"orderId\":\""
            + orderId
            + "\",\"amount\":1.00}";
    // One key for all messages of the test: one partition, so they are consumed in order.
    kafka.send("payments.events", tenant, payload).join();
  }

  @Test
  void aDuplicateDeliveryIsRecordedOnce() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID paid = placeOrder(tenant, "alice", "A", 1);
    UUID sentinel = placeOrder(tenant, "alice", "A", 1);
    String messageId = UUID.randomUUID().toString();

    send(messageId, tenant, paid);
    send(messageId, tenant, paid);
    send(UUID.randomUUID().toString(), tenant, sentinel);

    // The sentinel is consumed after both copies of the first message.
    await().atMost(Duration.ofSeconds(30)).until(() -> payments.countByOrderId(sentinel) == 1);
    assertThat(payments.countByOrderId(paid)).isEqualTo(1);
    assertThat(orders.findById(paid).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
  }
}
