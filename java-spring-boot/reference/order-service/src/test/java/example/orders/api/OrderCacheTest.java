package example.orders.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.redis.testcontainers.RedisContainer;
import example.orders.IntegrationTest;
import example.orders.config.CacheErrorPolicy;
import example.orders.persistence.OrderStatus;
import example.orders.persistence.PaymentRepository;
import example.orders.service.OrderReader;
import example.orders.service.OrderView;
import example.orders.service.PaymentMessage;
import example.orders.service.PaymentService;
import io.lettuce.core.RedisCommandTimeoutException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.ServletException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * Read-your-writes on the order cache, and what a Redis outage does to reads, cancels and payments.
 */
class OrderCacheTest extends IntegrationTest {
  @Autowired RedisContainer redis;
  @Autowired CacheManager caches;
  @Autowired CacheErrorPolicy cachePolicy;
  @Autowired MeterRegistry meters;
  @Autowired PaymentService payments;
  @Autowired PaymentRepository paymentRows;
  @Autowired KafkaTemplate<String, String> kafka;
  @Autowired ConsumerFactory<String, String> consumers;

  private Cache orderCache() {
    return Objects.requireNonNull(caches.getCache(OrderReader.CACHE));
  }

  /**
   * Guards immediate eviction: the eviction reaches Redis before the cancel returns. With Redis
   * paused, an immediate eviction fails the request; an asynchronous one would let it return while
   * the stale entry is still cached, and the caller's next read could return PLACED.
   */
  @Test
  void theEvictionIsDoneBeforeTheCancelReturns() throws Throwable {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 1);
    mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")))
        .andExpect(jsonPath("$.status").value("PLACED"));

    whileRedisIsPaused(() ->
        assertThatThrownBy(() ->
                mvc.perform(
                    post("/orders/{id}/cancel", id).with(customer(tenant, "alice")).with(csrf())))
            .isInstanceOf(ServletException.class)
            .hasRootCauseInstanceOf(RedisCommandTimeoutException.class));
    // The cancel committed before the eviction failed: the request failed, the change did not.
    assertThat(orders.findById(id).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
    assertThat(available(tenant, "A")).isEqualTo(5);

    mvc.perform(post("/orders/{id}/cancel", id).with(customer(tenant, "alice")).with(csrf()))
        .andExpect(status().isOk());
    mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")))
        .andExpect(jsonPath("$.status").value("CANCELLED"));
    assertThat(available(tenant, "A")).isEqualTo(5);
  }

  /**
   * Guards degraded reads: with Redis down, orders are still read, from the database, and after the
   * first failure reads skip Redis, so they do not each wait for the Redis timeout.
   */
  @Test
  void readsFallBackToTheDatabaseWhileRedisIsDown() throws Throwable {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 1);
    double errorsBefore = cacheErrors("get");

    whileRedisIsPaused(() -> {
      readAsAlice(tenant, id); // waits for the Redis timeout once, then reads the database
      long start = System.nanoTime();
      for (int i = 0; i < 5; i++) {
        readAsAlice(tenant, id);
      }
      // Each read would otherwise wait for the 500 ms test timeout, twice (get, then put).
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
    });
    assertThat(cacheErrors("get")).isEqualTo(errorsBefore + 1);
    await().atMost(Duration.ofSeconds(10)).until(() -> !cachePolicy.bypassing());
  }

  private void readAsAlice(String tenant, UUID id) throws Exception {
    mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PLACED"));
  }

  private double cacheErrors(String operation) {
    var counter = meters.find("orders.cache.errors").tag("operation", operation).counter();
    return counter == null ? 0 : counter.count();
  }

  /**
   * Guards recovery after a failed eviction on payment: the payment committed but the cached order
   * stayed PLACED; the redelivered message must evict it, although it is not recorded again.
   */
  @Test
  void aRedeliveredPaymentClearsAStaleEntry() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 1);
    readAsAlice(tenant, id);
    String key = tenant + ":" + id;
    OrderView placed = orderCache().get(key, OrderView.class);
    assertThat(placed).isNotNull();
    PaymentMessage message =
        new PaymentMessage(UUID.randomUUID().toString(), tenant, id, new BigDecimal("1.00"));
    assertThat(payments.record(message)).isTrue();

    await().atMost(Duration.ofSeconds(10)).until(() -> orderCache().get(key) == null);

    orderCache().put(key, placed); // what a failed eviction leaves behind
    assertThat(payments.record(message)).isFalse();

    // Payments evict in the background: shortly after, not before record() returns.
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() ->
            mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")))
                .andExpect(jsonPath("$.status").value("PAID")));
  }

  /**
   * Guards payments during a Redis outage: they keep being recorded at full speed (the consumer
   * never waits for Redis, and no message fails), and once Redis is back the pending evictions are
   * done. Ten payments, each of which would wait for a 500 ms eviction timeout if it were evicted
   * on the consumer thread, are all recorded within 3 s.
   */
  @Test
  void paymentsKeepFlowingDuringARedisOutageAndTheCacheIsClearedAfterIt() throws Throwable {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 20);
    List<UUID> paid = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      paid.add(placeOrder(tenant, "alice", "A", 1));
    }
    readAsAlice(tenant, paid.getFirst()); // cached as PLACED
    double deadLettered = counter("orders.messages.dead.lettered", "topic", "payments.events");
    double failures = counter("orders.cache.eviction.failures");

    whileRedisIsPaused(() -> {
      paid.forEach(id -> sendPayment(tenant, id));
      await()
          .atMost(Duration.ofSeconds(3))
          .until(() -> paid.stream().allMatch(id -> paymentRows.countByOrderId(id) == 1));
      await()
          .atMost(Duration.ofSeconds(5))
          .until(() -> counter("orders.cache.eviction.failures") > failures);
    });
    assertThat(counter("orders.messages.dead.lettered", "topic", "payments.events"))
        .as("no payment failed")
        .isEqualTo(deadLettered);

    await()
        .atMost(Duration.ofSeconds(60))
        .until(() -> meters.get("orders.cache.evictions.pending").gauge().value() == 0);
    mvc.perform(get("/orders/{id}", paid.getFirst()).with(customer(tenant, "alice")))
        .andExpect(jsonPath("$.status").value("PAID"));
  }

  /**
   * Guards the partition against a message that can never succeed: it goes to the dead-letter topic
   * at once, without retries, and the payment behind it is recorded within seconds.
   */
  @Test
  void anUnreadablePaymentIsDeadLetteredWithoutHoldingUpTheNextOne() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 1);
    double deadLettered = counter("orders.messages.dead.lettered", "topic", "payments.events");

    kafka.send("payments.events", tenant, "{not json").join();
    sendPayment(tenant, id);

    await().atMost(Duration.ofSeconds(10)).until(() -> paymentRows.countByOrderId(id) == 1);
    assertThat(counter("orders.messages.dead.lettered", "topic", "payments.events"))
        .isEqualTo(deadLettered + 1);
    assertThat(deadLetterValues(tenant)).containsExactly("{not json");
  }

  /** The values of the records with this key on payments.events.DLT. */
  private List<String> deadLetterValues(String key) {
    try (Consumer<String, String> consumer =
        consumers.createConsumer("dlt-check-" + UUID.randomUUID(), "")) {
      List<TopicPartition> partitions =
          consumer.partitionsFor("payments.events.DLT").stream()
              .map(info -> new TopicPartition(info.topic(), info.partition()))
              .toList();
      consumer.assign(partitions);
      consumer.seekToBeginning(partitions);
      List<String> values = new ArrayList<>();
      long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (values.isEmpty() && System.nanoTime() < deadline) {
        for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
          if (key.equals(record.key())) {
            values.add(record.value());
          }
        }
      }
      return values;
    }
  }

  /**
   * Guards evictions while reads bypass Redis: a cancel inside the bypass window still evicts, so
   * the stale order is not served once the window ends.
   */
  @Test
  void aCancelDuringTheReadBypassStillEvicts() throws Throwable {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 1);
    readAsAlice(tenant, id); // cached as PLACED
    whileRedisIsPaused(() -> readAsAlice(tenant, id)); // a failed read starts the bypass
    assertThat(cachePolicy.bypassing()).isTrue();

    mvc.perform(post("/orders/{id}/cancel", id).with(customer(tenant, "alice")).with(csrf()))
        .andExpect(status().isOk());
    assertThat(cachePolicy.bypassing()).as("cancelled inside the bypass window").isTrue();

    await().atMost(Duration.ofSeconds(10)).until(() -> !cachePolicy.bypassing());
    mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")))
        .andExpect(jsonPath("$.status").value("CANCELLED"));
  }

  private void sendPayment(String tenant, UUID orderId) {
    String payload =
        "{\"messageId\":\""
            + UUID.randomUUID()
            + "\",\"tenantId\":\""
            + tenant
            + "\",\"orderId\":\""
            + orderId
            + "\",\"amount\":1.00}";
    // Keyed by tenant: the messages of a test share a partition and are consumed in order.
    kafka.send("payments.events", tenant, payload).join();
  }

  private double counter(String name, String... tags) {
    var counter = meters.find(name).tags(tags).counter();
    return counter == null ? 0 : counter.count();
  }

  private void whileRedisIsPaused(ThrowingCallable action) throws Throwable {
    var docker = redis.getDockerClient();
    docker.pauseContainerCmd(redis.getContainerId()).exec();
    try {
      action.call();
    } finally {
      docker.unpauseContainerCmd(redis.getContainerId()).exec();
    }
  }

  /**
   * Guards recovery after a failed eviction: a cancel that committed but could not evict leaves the
   * old entry; retrying the cancel must evict it, even though the order is already cancelled.
   */
  @Test
  void retryingACancelClearsAStaleEntry() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 1);
    mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")));
    String key = tenant + ":" + id;
    OrderView placed = orderCache().get(key, OrderView.class);
    assertThat(placed).isNotNull();
    mvc.perform(post("/orders/{id}/cancel", id).with(customer(tenant, "alice")).with(csrf()))
        .andExpect(status().isOk());

    orderCache().put(key, placed); // what a failed eviction leaves behind
    mvc.perform(post("/orders/{id}/cancel", id).with(customer(tenant, "alice")).with(csrf()))
        .andExpect(status().isOk());

    mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")))
        .andExpect(jsonPath("$.status").value("CANCELLED"));
  }
}
