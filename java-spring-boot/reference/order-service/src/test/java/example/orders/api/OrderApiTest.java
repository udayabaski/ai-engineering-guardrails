package example.orders.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import example.orders.IntegrationTest;
import jakarta.servlet.ServletException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** The orders API, end to end, against real PostgreSQL, Redis and Kafka. */
class OrderApiTest extends IntegrationTest {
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
   * Guards the unique key under concurrency: two simultaneous requests with one key place one order
   * and reserve stock once. The request that loses the race fails; it never places a second order.
   */
  @Test
  void simultaneousRequestsWithTheSameKeyPlaceOneOrder() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 10);
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      List<Future<Integer>> calls = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        calls.add(
            pool.submit(() -> {
              start.await();
              try {
                return place(customer(tenant, "alice"), "k1", items("A", 2))
                    .andReturn()
                    .getResponse()
                    .getStatus();
              } catch (ServletException e) {
                return -1;
              }
            }));
      }
      start.countDown();
      List<Integer> statuses = new ArrayList<>();
      for (var call : calls) {
        statuses.add(call.get(30, TimeUnit.SECONDS));
      }
      assertThat(statuses).contains(201);
    }
    assertThat(available(tenant, "A")).isEqualTo(8);
    assertThat(orders.findAll()).filteredOn(o -> o.getTenantId().equals(tenant)).hasSize(1);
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

    place(customer(tenant, "alice"), "k1", body).andExpect(status().isConflict());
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
