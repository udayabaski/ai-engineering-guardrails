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
import java.util.Objects;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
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
    await().atMost(Duration.ofSeconds(5)).until(() -> !cachePolicy.bypassing());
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

    orderCache().put(key, placed); // what a failed eviction leaves behind
    assertThat(payments.record(message)).isFalse();

    mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")))
        .andExpect(jsonPath("$.status").value("PAID"));
  }

  /**
   * Guards payment retries through a Redis outage: the payment commits, its eviction fails, and the
   * message is retried with back-off until Redis is back and the eviction succeeds. The outage
   * outlasts Kafka's default retries (ten immediate attempts), which would skip the message and
   * leave the order cached as PLACED.
   */
  @Test
  void aPaymentIsRetriedThroughARedisOutageUntilTheCacheIsCleared() throws Throwable {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 1);
    readAsAlice(tenant, id);
    String key = tenant + ":" + id;
    OrderView placed = orderCache().get(key, OrderView.class);
    assertThat(placed).isNotNull();
    String payload =
        "{\"messageId\":\""
            + UUID.randomUUID()
            + "\",\"tenantId\":\""
            + tenant
            + "\",\"orderId\":\""
            + id
            + "\",\"amount\":1.00}";

    whileRedisIsPaused(() -> {
      kafka.send("payments.events", tenant, payload).join();
      await().atMost(Duration.ofSeconds(30)).until(() -> paymentRows.countByOrderId(id) == 1);
      // Ten immediate attempts of 500 ms each would be over by now.
      Thread.sleep(Duration.ofSeconds(8));
    });
    // Paused, Redis kept the evictions that timed out and runs them now. In a real outage they are
    // lost, so the stale entry is put back once they are done (the get waits behind them).
    orderCache().get(key);
    orderCache().put(key, placed);

    await()
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(() ->
            mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")))
                .andExpect(jsonPath("$.status").value("PAID")));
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
