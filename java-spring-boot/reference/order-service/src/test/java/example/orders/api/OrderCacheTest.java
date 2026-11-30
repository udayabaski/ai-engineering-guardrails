package example.orders.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.redis.testcontainers.RedisContainer;
import example.orders.IntegrationTest;
import example.orders.persistence.OrderStatus;
import example.orders.service.OrderReader;
import example.orders.service.OrderView;
import io.lettuce.core.RedisCommandTimeoutException;
import jakarta.servlet.ServletException;
import java.util.Objects;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;

/** Read-your-writes on the order cache, decided by behavior that does not depend on timing. */
class OrderCacheTest extends IntegrationTest {
  @Autowired RedisContainer redis;
  @Autowired CacheManager caches;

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

  /** Guards degraded reads: with Redis down, an order is still read, from the database. */
  @Test
  void readsFallBackToTheDatabaseWhileRedisIsDown() throws Throwable {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 1);

    whileRedisIsPaused(() ->
        mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("PLACED")));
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
