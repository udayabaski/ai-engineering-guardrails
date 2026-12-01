package example.orders.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import example.orders.IntegrationTest;
import example.orders.persistence.IdempotencyKeyEntity;
import example.orders.persistence.IdempotencyKeyRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The orders API, end to end, against real PostgreSQL, Redis and Kafka. */
class OrderApiTest extends IntegrationTest {
  @Autowired PostgreSQLContainer postgres;
  @Autowired IdempotencyKeyRepository idempotencyKeys;

  private ResultActions place(RequestPostProcessor who, String key, String body) throws Exception {
    return mvc.perform(
        post("/orders")
            .with(who)
            .with(csrf())
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body));
  }

  @Test
  void placesAnOrderAndReservesStock() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "2.50", 10);

    place(customer(tenant, "alice"), "k1", items("A", 4))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("PLACED"))
        .andExpect(jsonPath("$.total").value(10.0))
        .andExpect(jsonPath("$.currency").value("EUR"));
    assertThat(available(tenant, "A")).isEqualTo(6);
  }

  @Test
  void replayingTheSameKeyReturnsTheSameOrderAndReservesOnce() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 10);
    String first =
        place(customer(tenant, "alice"), "k1", items("A", 2))
            .andReturn()
            .getResponse()
            .getContentAsString();
    String second =
        place(customer(tenant, "alice"), "k1", items("A", 2))
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(second).isEqualTo(first);
    assertThat(available(tenant, "A")).isEqualTo(8);
  }

  @Test
  void reusingAKeyForADifferentRequestIsRejected() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 10);
    place(customer(tenant, "alice"), "k1", items("A", 1)).andExpect(status().isCreated());

    place(customer(tenant, "alice"), "k1", items("A", 2))
        .andExpect(status().isUnprocessableContent());
  }

  /**
   * Guards object-level authorization on replay: another customer of the same tenant who sends the
   * same key and body places their own order and never receives the first customer's.
   */
  @Test
  void anotherCustomersKeyIsANewOrderNotAReplay() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 10);
    String alices = orderId(place(customer(tenant, "alice"), "k1", items("A", 2)));

    String bobs = orderId(place(customer(tenant, "bob"), "k1", items("A", 2)));
    assertThat(bobs).isNotEqualTo(alices);
    assertThat(available(tenant, "A")).isEqualTo(6);
    mvc.perform(get("/orders/{id}", bobs).with(customer(tenant, "bob"))).andExpect(status().isOk());
  }

  /** Guards tenant isolation on replay: the same customer id and key in another tenant is new. */
  @Test
  void theSameKeyInAnotherTenantIsANewOrder() throws Exception {
    String first = newTenant();
    String second = newTenant();
    product(first, "A", "1.00", 10);
    product(second, "A", "1.00", 10);
    String firstOrder = orderId(place(customer(first, "alice"), "k1", items("A", 2)));

    String secondOrder = orderId(place(customer(second, "alice"), "k1", items("A", 2)));
    assertThat(secondOrder).isNotEqualTo(firstOrder);
    assertThat(available(first, "A")).isEqualTo(8);
    assertThat(available(second, "A")).isEqualTo(8);
  }

  /**
   * Guards the unique key under concurrency. The test holds the product row lock, so the first
   * request waits for stock while holding its key, and the second waits for the key. Once the lock
   * is released, the first places the order and the second replays it: both 201, one order, stock
   * reserved once.
   */
  @Test
  void simultaneousRequestsWithTheSameKeyPlaceOneOrder() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 10);
    List<MockHttpServletResponse> responses = sameKeyRace(tenant, "A", 2);

    assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsExactly(201, 201);
    assertThat(JsonPath.<String>read(responses.get(1).getContentAsString(), "$.id"))
        .isEqualTo(JsonPath.<String>read(responses.get(0).getContentAsString(), "$.id"));
    assertThat(available(tenant, "A")).isEqualTo(8);
    assertThat(orders.findAll()).filteredOn(o -> o.getTenantId().equals(tenant)).hasSize(1);
  }

  /**
   * Guards a retry that races the request it repeats for the last units: it must replay the order,
   * not fail as out of stock (which is final, so a client would give up on an order that exists).
   */
  @Test
  void aRetryRacingForTheLastUnitsReplaysTheOrder() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 2);
    List<MockHttpServletResponse> responses = sameKeyRace(tenant, "A", 2);

    assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsExactly(201, 201);
    assertThat(available(tenant, "A")).isZero();
  }

  /**
   * Guards the wait for a key: a request queued behind another with the same key gives up after the
   * bound with a retryable 409 instead of holding a pooled connection indefinitely.
   */
  @Test
  void aRequestWaitingTooLongForItsKeyGets409() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    MockHttpServletResponse response;
    // The pool is closed after the holder: whatever the request does, the lock is released first,
    // so a request that would wait forever cannot hang the test.
    try (var pool = Executors.newSingleThreadExecutor();
        Connection holder =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        PreparedStatement lock =
            holder.prepareStatement("select pg_advisory_lock(hashtextextended(?, 0))")) {
      lock.setString(1, tenant + "|alice|k1"); // what another request for the key holds
      lock.executeQuery().close();

      Future<MockHttpServletResponse> request =
          pool.submit(() ->
              place(customer(tenant, "alice"), "k1", items("A", 1)).andReturn().getResponse());
      response = request.get(10, TimeUnit.SECONDS); // the bound is 2 s
    }
    assertThat(response.getStatus()).isEqualTo(409);
    assertThat(response.getContentAsString()).contains(ApiExceptionHandler.KEY_IN_USE.toString());
    assertThat(response.getHeader("Retry-After")).isEqualTo("1");
    assertThat(available(tenant, "A")).isEqualTo(5);
  }

  /**
   * Guards the key-wait bound: it applies to the wait for the key only. Once a request has its key,
   * it waits for stock as long as it takes, so a stock row held longer than the 2 s key bound does
   * not fail the order.
   */
  @Test
  void theKeyWaitBoundDoesNotLimitTheWaitForStock() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    MockHttpServletResponse response;
    try (var pool = Executors.newSingleThreadExecutor();
        Connection holder =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
      holder.setAutoCommit(false);
      try (PreparedStatement select =
          holder.prepareStatement("select id from products where tenant_id = ? for update")) {
        select.setString(1, tenant);
        select.executeQuery().close();
      }
      Future<MockHttpServletResponse> request =
          pool.submit(() ->
              place(customer(tenant, "alice"), "k1", items("A", 1)).andReturn().getResponse());
      awaitRequestsWaitingOnTheProductLock(1);
      Thread.sleep(Duration.ofSeconds(3)); // longer than the 2 s key bound
      holder.commit();
      response = request.get(10, TimeUnit.SECONDS);
    }
    assertThat(response.getStatus()).isEqualTo(201);
    assertThat(available(tenant, "A")).isEqualTo(4);
  }

  /** Two requests from alice with key k1 for {@code quantity} of {@code sku}, made to overlap. */
  private List<MockHttpServletResponse> sameKeyRace(String tenant, String sku, int quantity)
      throws Exception {
    List<MockHttpServletResponse> responses = new ArrayList<>();
    // The lock connection is closed (rolled back) before the pool waits for the requests.
    try (var pool = Executors.newFixedThreadPool(2);
        Connection lock =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
      lock.setAutoCommit(false);
      try (PreparedStatement select =
          lock.prepareStatement("select id from products where tenant_id = ? for update")) {
        select.setString(1, tenant);
        select.executeQuery().close();
      }
      List<Future<MockHttpServletResponse>> calls = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        calls.add(
            pool.submit(() ->
                place(customer(tenant, "alice"), "k1", items(sku, quantity))
                    .andReturn()
                    .getResponse()));
        awaitRequestsWaitingOnTheProductLock(i + 1);
      }
      lock.commit();
      for (var call : calls) {
        responses.add(call.get(30, TimeUnit.SECONDS));
      }
    }
    return responses;
  }

  /**
   * Waits until {@code sessions} requests are blocked on a product row or on an idempotency key
   * held by another request. Polls on its own connection: pg_stat_activity is a snapshot taken once
   * per transaction, so it must not be read inside the lock's transaction.
   */
  private void awaitRequestsWaitingOnTheProductLock(int sessions) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    try (Connection monitor =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        PreparedStatement waiting =
            monitor.prepareStatement(
                "select count(*) from pg_stat_activity where wait_event_type = 'Lock'"
                    + " and (query like 'update products %' or query like '%pg_advisory_xact_lock%')")) {
      while (System.nanoTime() < deadline) {
        try (ResultSet rows = waiting.executeQuery()) {
          rows.next();
          if (rows.getInt(1) >= sessions) {
            return;
          }
        }
        Thread.sleep(Duration.ofMillis(20));
      }
    }
    throw new AssertionError(sessions + " requests never reached the product row lock");
  }

  /**
   * Guards the ownership check on replay, independently of the key lookup: a key row that points at
   * another customer's order (inconsistent data, or a future lookup that is no longer scoped by
   * customer) replays as not found, never as that customer's order.
   */
  @Test
  void aReplayNeverReturnsAnotherCustomersOrder() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID alices = placeOrder(tenant, "alice", "A", 1);
    String hash =
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest("Ax1".getBytes(StandardCharsets.UTF_8)));
    idempotencyKeys.save(
        new IdempotencyKeyEntity(
            UUID.randomUUID(), tenant, "bob", "k-bob", hash, alices, Instant.now()));

    place(customer(tenant, "bob"), "k-bob", items("A", 1)).andExpect(status().isNotFound());
  }

  /**
   * Guards lock ordering: two orders for the same products listed in opposite order must not
   * deadlock. The test holds product A's row lock, so the first request waits for A while the
   * second, if it locked B first, would hold B and wait for A; releasing A would then deadlock.
   */
  @Test
  void ordersForTheSameProductsInOppositeOrderDoNotDeadlock() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 10);
    product(tenant, "B", "1.00", 10);
    String ab = "{\"items\":[{\"sku\":\"A\",\"quantity\":1},{\"sku\":\"B\",\"quantity\":1}]}";
    String ba = "{\"items\":[{\"sku\":\"B\",\"quantity\":1},{\"sku\":\"A\",\"quantity\":1}]}";
    List<Integer> statuses = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(2);
        Connection lock =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
      lock.setAutoCommit(false);
      try (PreparedStatement select =
          lock.prepareStatement(
              "select id from products where tenant_id = ? and sku = 'A' for update")) {
        select.setString(1, tenant);
        select.executeQuery().close();
      }
      Future<Integer> first =
          pool.submit(() ->
              place(customer(tenant, "alice"), "k-ab", ab).andReturn().getResponse().getStatus());
      awaitRequestsWaitingOnTheProductLock(1);
      Future<Integer> second =
          pool.submit(() ->
              place(customer(tenant, "bob"), "k-ba", ba).andReturn().getResponse().getStatus());
      awaitRequestsWaitingOnTheProductLock(2);
      lock.commit();
      statuses.add(first.get(30, TimeUnit.SECONDS));
      statuses.add(second.get(30, TimeUnit.SECONDS));
    }
    assertThat(statuses).containsExactly(201, 201);
    assertThat(available(tenant, "A")).isEqualTo(8);
    assertThat(available(tenant, "B")).isEqualTo(8);
  }

  /**
   * Guards lock ordering between cancel and place: an order for [A, B] is placed while an order
   * listed as [B, A] is cancelled. The test holds A's row lock; the order waits for A first, then
   * the cancel. A cancel that released B first would hold B, so once A is released the order would
   * take A and wait for B while the cancel waits for A: a deadlock.
   */
  @Test
  void aCancelAndAnOrderForTheSameProductsDoNotDeadlock() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 10);
    product(tenant, "B", "1.00", 10);
    String ba = "{\"items\":[{\"sku\":\"B\",\"quantity\":1},{\"sku\":\"A\",\"quantity\":1}]}";
    String ab = "{\"items\":[{\"sku\":\"A\",\"quantity\":1},{\"sku\":\"B\",\"quantity\":1}]}";
    String cancelled = orderId(place(customer(tenant, "alice"), "k-ba", ba));

    List<Integer> statuses =
        whileProductIsLocked(
            tenant,
            "A",
            () -> place(customer(tenant, "bob"), "k-ab", ab).andReturn().getResponse().getStatus(),
            () ->
                mvc.perform(
                        post("/orders/{id}/cancel", cancelled)
                            .with(customer(tenant, "alice"))
                            .with(csrf()))
                    .andReturn()
                    .getResponse()
                    .getStatus());

    assertThat(statuses).containsExactly(201, 200);
    assertThat(available(tenant, "A")).isEqualTo(9);
    assertThat(available(tenant, "B")).isEqualTo(9);
  }

  /**
   * Guards lock ordering between an inventory import and an order: an order for [A, B] waits for A
   * first, then "B, A" is imported. An import that locked B first would deadlock like the cancel
   * above.
   */
  @Test
  void anImportAndAnOrderForTheSameProductsDoNotDeadlock() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 10);
    product(tenant, "B", "1.00", 10);
    String ab = "{\"items\":[{\"sku\":\"A\",\"quantity\":1},{\"sku\":\"B\",\"quantity\":1}]}";

    List<Integer> statuses =
        whileProductIsLocked(
            tenant,
            "A",
            () -> place(customer(tenant, "bob"), "k-ab", ab).andReturn().getResponse().getStatus(),
            () ->
                mvc.perform(
                        post("/admin/inventory")
                            .with(staff(tenant))
                            .with(csrf())
                            .contentType("text/csv")
                            .content("B,1.00,50\nA,1.00,50\n"))
                    .andReturn()
                    .getResponse()
                    .getStatus());

    assertThat(statuses).containsExactly(201, 200);
  }

  /**
   * Holds {@code sku}'s row lock, starts each request in turn once the previous one is waiting for
   * a product lock, then releases the lock and returns the statuses in request order.
   */
  @SafeVarargs
  private List<Integer> whileProductIsLocked(
      String tenant, String sku, Callable<Integer>... requests) throws Exception {
    List<Integer> statuses = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(requests.length);
        Connection lock =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
      lock.setAutoCommit(false);
      try (PreparedStatement select =
          lock.prepareStatement(
              "select id from products where tenant_id = ? and sku = ? for update")) {
        select.setString(1, tenant);
        select.setString(2, sku);
        select.executeQuery().close();
      }
      List<Future<Integer>> calls = new ArrayList<>();
      for (int i = 0; i < requests.length; i++) {
        calls.add(pool.submit(requests[i]));
        awaitRequestsWaitingOnTheProductLock(i + 1);
      }
      lock.commit();
      for (var call : calls) {
        statuses.add(call.get(30, TimeUnit.SECONDS));
      }
    }
    return statuses;
  }

  private static String orderId(ResultActions placed) throws Exception {
    return JsonPath.read(
        placed.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(),
        "$.id");
  }

  /** Guards the transaction boundary: a failing item must undo the reservations before it. */
  @Test
  void aFailedItemReservesNothing() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    product(tenant, "B", "1.00", 0);
    String body = "{\"items\":[{\"sku\":\"A\",\"quantity\":1},{\"sku\":\"B\",\"quantity\":1}]}";

    place(customer(tenant, "alice"), "k1", body)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.type").value(ApiExceptionHandler.OUT_OF_STOCK.toString()));
    assertThat(available(tenant, "A")).isEqualTo(5);
    assertThat(orders.findAll()).noneMatch(o -> o.getTenantId().equals(tenant));
  }

  @Test
  void unknownProductIsRejected() throws Exception {
    place(customer(newTenant(), "alice"), "k1", items("NOPE", 1))
        .andExpect(status().isUnprocessableContent());
  }

  @Test
  void invalidRequestsAreRejected() throws Exception {
    String tenant = newTenant();
    place(customer(tenant, "alice"), "k1", "{\"items\":[]}").andExpect(status().isBadRequest());
    place(customer(tenant, "alice"), "k2", items("A", 0)).andExpect(status().isBadRequest());
    place(customer(tenant, "alice"), " ", items("A", 1)).andExpect(status().isBadRequest());
  }

  /** Guards object-level authorization (IDOR). */
  @Test
  void aCustomerCannotReadOrCancelAnotherCustomersOrder() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 1);

    mvc.perform(get("/orders/{id}", id).with(customer(tenant, "bob")))
        .andExpect(status().isNotFound());
    mvc.perform(post("/orders/{id}/cancel", id).with(customer(tenant, "bob")).with(csrf()))
        .andExpect(status().isNotFound());
    mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice"))).andExpect(status().isOk());
  }

  /** Guards tenant isolation. */
  @Test
  void staffOfAnotherTenantCannotSeeTheOrder() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 1);

    mvc.perform(get("/orders/{id}", id).with(staff(newTenant()))).andExpect(status().isNotFound());
    mvc.perform(get("/orders/{id}", id).with(staff(tenant))).andExpect(status().isOk());
  }

  /** Guards entity exposure: internal fields never appear in responses. */
  @Test
  void responsesDoNotExposeInternalFields() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 1);

    mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")))
        .andExpect(jsonPath("$.id").value(id.toString()))
        .andExpect(jsonPath("$.tenantId").doesNotExist())
        .andExpect(jsonPath("$.customerId").doesNotExist())
        .andExpect(jsonPath("$.version").doesNotExist())
        .andExpect(jsonPath("$.lines[0].sku").value("A"))
        .andExpect(jsonPath("$.lines[0].order").doesNotExist());
  }

  /** Guards cache invalidation: a cancelled order is never served stale from Redis. */
  @Test
  void cancellingReleasesStockAndIsVisibleImmediately() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    UUID id = placeOrder(tenant, "alice", "A", 2);
    mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")))
        .andExpect(jsonPath("$.status").value("PLACED"));

    mvc.perform(post("/orders/{id}/cancel", id).with(customer(tenant, "alice")).with(csrf()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"));
    mvc.perform(get("/orders/{id}", id).with(customer(tenant, "alice")))
        .andExpect(jsonPath("$.status").value("CANCELLED"));
    assertThat(available(tenant, "A")).isEqualTo(5);
  }

  /** Guards pagination: the server caps the page size whatever the client asks for. */
  @Test
  void listsArePagedAndCapped() throws Exception {
    String tenant = newTenant();
    for (int i = 0; i < 105; i++) {
      storedOrder(tenant, "c-" + (i % 3), 1);
    }

    mvc.perform(get("/orders").param("size", "500").with(staff(tenant)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content.length()").value(100))
        .andExpect(jsonPath("$.size").value(100))
        .andExpect(jsonPath("$.totalElements").value(105));
    mvc.perform(get("/orders").param("size", "0").with(staff(tenant)))
        .andExpect(status().isBadRequest());
  }

  @Test
  void customersListOnlyTheirOwnOrders() throws Exception {
    String tenant = newTenant();
    storedOrder(tenant, "alice", 1);
    storedOrder(tenant, "alice", 1);
    storedOrder(tenant, "bob", 1);

    mvc.perform(get("/orders").with(customer(tenant, "alice")))
        .andExpect(jsonPath("$.totalElements").value(2));
  }

  @Test
  void endpointsRequireTheRightRole() throws Exception {
    String tenant = newTenant();
    mvc.perform(get("/orders")).andExpect(status().isUnauthorized());
    mvc.perform(get("/orders/stats").with(customer(tenant, "alice")))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/admin/inventory")
                .with(customer(tenant, "alice"))
                .with(csrf())
                .contentType("text/csv")
                .content("A,1.00,1"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/orders")
                .with(staff(tenant))
                .with(csrf())
                .header("Idempotency-Key", "k")
                .contentType(MediaType.APPLICATION_JSON)
                .content(items("A", 1)))
        .andExpect(status().isForbidden());
    mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    mvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
    mvc.perform(get("/actuator/env").with(staff(tenant))).andExpect(status().isNotFound());
  }

  @Test
  void aTokenWithoutTenantIsRejected() throws Exception {
    mvc.perform(get("/orders").with(customer(" ", "alice"))).andExpect(status().isForbidden());
  }

  /** Guards connection handling: the report returns every connection to the (small) pool. */
  @Test
  void statsCanBeReadRepeatedlyWithoutExhaustingThePool() throws Exception {
    String tenant = newTenant();
    storedOrder(tenant, "alice", 1);
    for (int i = 0; i < 12; i++) {
      mvc.perform(get("/orders/stats").with(staff(tenant)))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.PLACED").value(1));
    }
  }
}
