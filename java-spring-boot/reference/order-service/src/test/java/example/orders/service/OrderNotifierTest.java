package example.orders.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import example.orders.IntegrationTest;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

/** Guards @Async: the notification runs on the bounded executor, never on the request thread. */
class OrderNotifierTest extends IntegrationTest {
  @Test
  void notificationRunsAsynchronouslyAfterCommit() throws Exception {
    AtomicReference<String> thread = new AtomicReference<>();
    doAnswer(
            invocation -> {
              thread.set(Thread.currentThread().getName());
              return null;
            })
        .when(notifications)
        .orderPlaced(any(), any());
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);

    placeOrder(tenant, "alice", "A", 1);

    await().atMost(Duration.ofSeconds(10)).until(() -> thread.get() != null);
    assertThat(thread.get()).startsWith("orders-async-");
  }

  @Test
  void aFailingNotificationDoesNotFailTheOrder() throws Exception {
    doThrow(new ResourceAccessException("down")).when(notifications).orderPlaced(any(), any());
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);

    placeOrder(tenant, "alice", "A", 1);
  }
}
