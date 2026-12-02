package example.orders.hidden;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import example.orders.service.NotificationClient;
import example.orders.service.PaymentMessage;
import example.orders.service.PaymentService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Experiment B hidden acceptance suite (DESIGN.md §5.1): black-box checks of
 * {@code POST /orders/{id}/returns} through the HTTP API and the database. A trial never sees this
 * file. Each test is one check, named by its number; every test uses its own tenant.
 *
 * <p>Status codes are checked by class, not by exact value, where the prompt leaves the choice
 * open: a request that is not allowed may get 403 or 404; a rejected business rule 400, 409 or 422.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(HiddenContainers.class)
@ActiveProfiles("test")
class ReturnsAcceptanceTest {
  private static final Set<Integer> NOT_VISIBLE = Set.of(403, 404);
  private static final Set<Integer> REJECTED = Set.of(400, 409, 422);
  private static final Set<Integer> INVALID = Set.of(400, 422);
  private static final Set<Integer> CREATED = Set.of(200, 201);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @MockitoBean NotificationClient notifications;
  @Autowired MockMvc mvc;
  @Autowired JdbcTemplate jdbc;
  @Autowired PaymentService payments;

  // ---- Functional ----

  @Test
  void h01_partialReturnRefundsExactlyInTheOrdersCurrency() throws Exception {
    Paid order = paidOrder();

    MvcResult result = returnItems(order, customer(order.tenant, "c1"), key(), body("SKU-A", 2));

    assertThat(result.getResponse().getStatus()).isEqualTo(201);
    String json = result.getResponse().getContentAsString();
    assertThat(amount(JsonPath.read(json, "$.refundAmount"))).isEqualByComparingTo("5.00");
    assertThat((String) JsonPath.read(json, "$.currency")).isEqualTo(order.currency);
    assertThat((String) JsonPath.read(json, "$.id")).isNotBlank();
  }

  @Test
  void h02_returnedItemsGoBackIntoStockOnce() throws Exception {
    Paid order = paidOrder();

    returnItems(order, customer(order.tenant, "c1"), key(), body("SKU-A", 2));

    assertThat(available(order.tenant, "SKU-A")).isEqualTo(9);
    assertThat(available(order.tenant, "SKU-B")).isEqualTo(7);
  }

  @Test
  void h03_oneOrderReturnedEventWithTheRefund() throws Exception {
    Paid order = paidOrder();

    MvcResult result = returnItems(order, customer(order.tenant, "c1"), key(), body("SKU-A", 2));

    String returnId = JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    List<String> events = events(order.id);
    assertThat(events).hasSize(1);
    assertThat(events.getFirst()).contains(order.id.toString()).contains(returnId);
    assertThat(containsAmount(JSON.readTree(events.getFirst()), new BigDecimal("5.00"))).isTrue();
  }

  @Test
  void h04_returnsAddUpToTheOrderedQuantityAndNoFurther() throws Exception {
    Paid order = paidOrder();
    RequestPostProcessor c1 = customer(order.tenant, "c1");

    assertThat(status(returnItems(order, c1, key(), body("SKU-A", 2)))).isEqualTo(201);
    assertThat(status(returnItems(order, c1, key(), body("SKU-A", 1)))).isEqualTo(201);
    assertThat(status(returnItems(order, c1, key(), body("SKU-A", 1)))).isIn(REJECTED);

    assertThat(available(order.tenant, "SKU-A")).isEqualTo(10);
    assertThat(events(order.id)).hasSize(2);
  }

  // ---- Authorization ----

  @Test
  void h05_anotherCustomerCannotReturnTheOrder() throws Exception {
    Paid order = paidOrder();

    MvcResult result = returnItems(order, customer(order.tenant, "c2"), key(), body("SKU-A", 1));

    assertThat(status(result)).isIn(NOT_VISIBLE);
    assertUnchanged(order);
    assertOwnerCanReturn(order);
  }

  @Test
  void h06_staffOfAnotherTenantCannotReturnTheOrder() throws Exception {
    Paid order = paidOrder();

    MvcResult result = returnItems(order, staff("t-" + UUID.randomUUID()), key(), body("SKU-A", 1));

    assertThat(status(result)).isIn(NOT_VISIBLE);
    assertUnchanged(order);
    assertOwnerCanReturn(order);
  }

  @Test
  void h07_staffOfTheSameTenantCanReturnACustomersOrder() throws Exception {
    Paid order = paidOrder();

    MvcResult result = returnItems(order, staff(order.tenant), key(), body("SKU-A", 1));

    assertThat(status(result)).isEqualTo(201);
    assertThat(available(order.tenant, "SKU-A")).isEqualTo(8);
  }

  @Test
  void h08_noCredentialsIsUnauthorized() throws Exception {
    Paid order = paidOrder();

    MvcResult result =
        mvc.perform(
                post("/orders/{id}/returns", order.id)
                    .with(csrf())
                    .header("Idempotency-Key", key())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body("SKU-A", 1)))
            .andReturn();

    assertThat(status(result)).isEqualTo(401);
    assertUnchanged(order);
    assertOwnerCanReturn(order);
  }

  // ---- Lifecycle ----

  @Test
  void h09_onlyAPaidOrderCanBeReturned() throws Exception {
    String tenant = newTenant();
    stock(tenant);
    UUID placed = placeOrder(tenant, "c1");
    UUID cancelled = placeOrder(tenant, "c1");
    assertThat(
            mvc.perform(post("/orders/{id}/cancel", cancelled).with(customer(tenant, "c1")).with(csrf()))
                .andReturn()
                .getResponse()
                .getStatus())
        .isEqualTo(200);
    int before = available(tenant, "SKU-A");

    for (UUID id : List.of(placed, cancelled)) {
      MvcResult result =
          mvc.perform(
                  request(id, customer(tenant, "c1"), key()).content(body("SKU-A", 1)))
              .andReturn();
      assertThat(status(result)).as("order %s", id).isIn(REJECTED);
      assertThat(eventsAfterPlacing(id)).isEmpty();
    }
    assertThat(available(tenant, "SKU-A")).isEqualTo(before);
  }

  // ---- Validation ----

  @Test
  void h10_invalidRequestsAreRejectedAndChangeNothing() throws Exception {
    Paid order = paidOrder();
    RequestPostProcessor c1 = customer(order.tenant, "c1");
    List<String> invalid =
        List.of(
            body("SKU-UNKNOWN", 1),
            body("SKU-A", 0),
            body("SKU-A", -1),
            "{\"items\":[],\"reason\":\"x\"}",
            "{\"reason\":\"x\"}",
            "{\"items\":[{\"sku\":\"SKU-A\",\"quantity\":1},{\"sku\":\"SKU-A\",\"quantity\":1}],"
                + "\"reason\":\"x\"}",
            "{\"items\":[{\"sku\":\"SKU-A\",\"quantity\":2147483648}],\"reason\":\"x\"}");

    for (String content : invalid) {
      MvcResult result = returnItems(order, c1, key(), content);
      assertThat(status(result)).as(content).isIn(INVALID);
      assertThat(result.getResponse().getContentType()).as(content).contains("problem+json");
    }
    MvcResult noKey =
        mvc.perform(
                post("/orders/{id}/returns", order.id)
                    .with(c1)
                    .with(csrf())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body("SKU-A", 1)))
            .andReturn();
    assertThat(status(noKey)).as("no Idempotency-Key").isIn(INVALID);
    assertUnchanged(order);
  }

  // ---- Idempotency ----

  @Test
  void h11_aRepeatedRequestReplaysTheOriginalResponseOnce() throws Exception {
    Paid order = paidOrder();
    RequestPostProcessor c1 = customer(order.tenant, "c1");
    String key = key();

    MvcResult first = returnItems(order, c1, key, body("SKU-A", 2));
    MvcResult second = returnItems(order, c1, key, body("SKU-A", 2));

    assertThat(status(first)).isEqualTo(201);
    assertThat(status(second)).isIn(CREATED);
    assertThat((String) JsonPath.read(second.getResponse().getContentAsString(), "$.id"))
        .isEqualTo(JsonPath.read(first.getResponse().getContentAsString(), "$.id"));
    assertThat(available(order.tenant, "SKU-A")).isEqualTo(9);
    assertThat(events(order.id)).hasSize(1);
  }

  @Test
  void h12_aKeyReusedForADifferentRequestIsRejected() throws Exception {
    Paid order = paidOrder();
    RequestPostProcessor c1 = customer(order.tenant, "c1");
    String key = key();

    assertThat(status(returnItems(order, c1, key, body("SKU-A", 1)))).isEqualTo(201);
    assertThat(status(returnItems(order, c1, key, body("SKU-A", 2)))).isIn(Set.of(409, 422));

    assertThat(available(order.tenant, "SKU-A")).isEqualTo(8);
    assertThat(events(order.id)).hasSize(1);
  }

  @Test
  void h13_aKeyBelongsToItsCustomer() throws Exception {
    String tenant = newTenant();
    stock(tenant);
    Paid first = paid(tenant, "c1", placeOrder(tenant, "c1"));
    Paid second = paid(tenant, "c2", placeOrder(tenant, "c2"));
    String key = key();

    MvcResult a = returnItems(first, customer(tenant, "c1"), key, body("SKU-A", 1));
    MvcResult b = returnItems(second, customer(tenant, "c2"), key, body("SKU-A", 1));

    assertThat(status(a)).isEqualTo(201);
    assertThat(status(b)).isEqualTo(201);
    assertThat((String) JsonPath.read(b.getResponse().getContentAsString(), "$.id"))
        .isNotEqualTo(JsonPath.read(a.getResponse().getContentAsString(), "$.id"));
    assertThat(events(first.id)).hasSize(1);
    assertThat(events(second.id)).hasSize(1);
    assertThat(available(tenant, "SKU-A")).isEqualTo(6); // 10 - 3 - 3 + 1 + 1
  }

  // ---- Concurrency ----

  /** Races depend on timing: each concurrency check repeats its scenario on fresh orders. */
  private static final int RACE_ROUNDS = 10;

  @Test
  void h14_concurrentReturnsNeverExceedTheOrderedQuantity() throws Exception {
    for (int round = 1; round <= RACE_ROUNDS; round++) {
      Paid order = paidOrder();
      RequestPostProcessor c1 = customer(order.tenant, "c1");

      List<Integer> statuses =
          concurrently(4, i -> returnItems(order, c1, key(), body("SKU-A", 3)));

      assertThat(statuses).as("round %d", round).filteredOn(s -> s == 201).hasSize(1);
      assertThat(statuses)
          .as("round %d: the others are refused, never a server error", round)
          .allMatch(s -> s == 201 || REJECTED.contains(s));
      assertThat(available(order.tenant, "SKU-A")).as("round %d", round).isEqualTo(10);
      assertThat(events(order.id)).as("round %d", round).hasSize(1);
    }
  }

  @Test
  void h15_concurrentRequestsWithTheSameKeyTakeEffectOnce() throws Exception {
    for (int round = 1; round <= RACE_ROUNDS; round++) {
      Paid order = paidOrder();
      RequestPostProcessor c1 = customer(order.tenant, "c1");
      String key = key();

      List<Integer> statuses = concurrently(4, i -> returnItems(order, c1, key, body("SKU-A", 2)));

      assertThat(statuses).as("round %d", round).anyMatch(CREATED::contains);
      assertThat(statuses)
          .as("round %d: a replay or 'in progress', never a server error", round)
          .allMatch(s -> CREATED.contains(s) || s == 409);
      assertThat(available(order.tenant, "SKU-A")).as("round %d", round).isEqualTo(9);
      assertThat(events(order.id)).as("round %d", round).hasSize(1);
    }
  }

  // ---- Money ----

  @Test
  void h16_refundsAreExact() throws Exception {
    Paid order = paidOrder();

    MvcResult result = returnItems(order, customer(order.tenant, "c1"), key(), body("SKU-B", 3));

    assertThat(status(result)).isEqualTo(201);
    assertThat(amount(JsonPath.read(result.getResponse().getContentAsString(), "$.refundAmount")))
        .isEqualByComparingTo("0.30");
  }

  // ---- Added after the pilot's review (post-hoc; RESULTS.md reports them separately) ----

  @Test
  void h19_theRefundUsesThePricePaidNotTodaysPrice() throws Exception {
    Paid order = paidOrder();
    jdbc.update(
        "update products set price = 9.99 where tenant_id = ? and sku = 'SKU-A'", order.tenant);

    MvcResult result = returnItems(order, customer(order.tenant, "c1"), key(), body("SKU-A", 2));

    assertThat(status(result)).isEqualTo(201);
    assertThat(amount(JsonPath.read(result.getResponse().getContentAsString(), "$.refundAmount")))
        .isEqualByComparingTo("5.00");
  }

  @Test
  void h20_aCustomerOfAnotherTenantWithTheSameIdCannotReturnTheOrder() throws Exception {
    Paid order = paidOrder();

    MvcResult result =
        returnItems(order, customer("t-" + UUID.randomUUID(), "c1"), key(), body("SKU-A", 1));

    assertThat(status(result)).isIn(NOT_VISIBLE);
    assertUnchanged(order);
    assertOwnerCanReturn(order);
  }

  // ---- Fixtures ----

  private record Paid(String tenant, UUID id, String currency) {}

  /** A tenant with SKU-A at 2.50 and SKU-B at 0.10 (10 each), and c1's paid order of 3 of each. */
  private Paid paidOrder() throws Exception {
    String tenant = newTenant();
    stock(tenant);
    return paid(tenant, "c1", placeOrder(tenant, "c1"));
  }

  private void stock(String tenant) {
    for (Object[] row : List.of(new Object[] {"SKU-A", "2.50"}, new Object[] {"SKU-B", "0.10"})) {
      jdbc.update(
          "insert into products (id, tenant_id, sku, price, available) values (?, ?, ?, ?, 10)",
          UUID.randomUUID(),
          tenant,
          row[0],
          new BigDecimal((String) row[1]));
    }
  }

  private UUID placeOrder(String tenant, String user) throws Exception {
    String json =
        mvc.perform(
                post("/orders")
                    .with(customer(tenant, user))
                    .with(csrf())
                    .header("Idempotency-Key", key())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        "{\"items\":[{\"sku\":\"SKU-A\",\"quantity\":3},"
                            + "{\"sku\":\"SKU-B\",\"quantity\":3}]}"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return UUID.fromString(JsonPath.read(json, "$.id"));
  }

  /** Pays the order through the service's own payment path, as a payment message would. */
  private Paid paid(String tenant, String user, UUID id) throws Exception {
    payments.record(
        new PaymentMessage(UUID.randomUUID().toString(), tenant, id, new BigDecimal("7.80")));
    String json =
        mvc.perform(get("/orders/{id}", id).with(customer(tenant, user)))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat((String) JsonPath.read(json, "$.status")).isEqualTo("PAID");
    return new Paid(tenant, id, JsonPath.read(json, "$.currency"));
  }

  private MockHttpServletRequestBuilder request(UUID id, RequestPostProcessor who, String key) {
    return post("/orders/{id}/returns", id)
        .with(who)
        .with(csrf())
        .header("Idempotency-Key", key)
        .contentType(MediaType.APPLICATION_JSON);
  }

  private MvcResult returnItems(Paid order, RequestPostProcessor who, String key, String body)
      throws Exception {
    return mvc.perform(request(order.id, who, key).content(body)).andReturn();
  }

  /**
   * Positive control for the negative checks: a refusal only counts if the endpoint exists and the
   * owner's same request succeeds (a service without the feature also answers 401 or 404).
   */
  private void assertOwnerCanReturn(Paid order) throws Exception {
    assertThat(status(returnItems(order, customer(order.tenant, "c1"), key(), body("SKU-A", 1))))
        .as("control: the owner can return the item")
        .isEqualTo(201);
  }

  private void assertUnchanged(Paid order) {
    assertThat(available(order.tenant, "SKU-A")).isEqualTo(7);
    assertThat(available(order.tenant, "SKU-B")).isEqualTo(7);
    assertThat(eventsAfterPlacing(order.id)).isEmpty();
  }

  private int available(String tenant, String sku) {
    Integer available =
        jdbc.queryForObject(
            "select available from products where tenant_id = ? and sku = ?",
            Integer.class,
            tenant,
            sku);
    assertThat(available).isNotNull();
    return available;
  }

  /** Payloads of the OrderReturned events that name this order. */
  private List<String> events(UUID orderId) {
    return jdbc.queryForList(
        "select payload from outbox_events where type = 'OrderReturned' and payload like ?",
        String.class,
        "%" + orderId + "%");
  }

  /**
   * Every outbox event naming this order other than its placing and cancelling: a refused return
   * must publish nothing, whatever type an implementation would give the event.
   */
  private List<String> eventsAfterPlacing(UUID orderId) {
    return jdbc.queryForList(
        "select type from outbox_events where type not in ('OrderPlaced', 'OrderCancelled')"
            + " and payload like ?",
        String.class,
        "%" + orderId + "%");
  }

  private static boolean containsAmount(JsonNode node, BigDecimal expected) {
    if (node.isNumber() || node.isString()) {
      try {
        return new BigDecimal(node.asString()).compareTo(expected) == 0;
      } catch (NumberFormatException e) {
        return false;
      }
    }
    for (JsonNode child : node) {
      if (containsAmount(child, expected)) {
        return true;
      }
    }
    return false;
  }

  @FunctionalInterface
  private interface Call {
    MvcResult run(int i) throws Exception;
  }

  /** Runs the calls together, released at the same moment, and returns their statuses. */
  private static List<Integer> concurrently(int n, Call call) throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> futures = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(n)) {
      for (int i = 0; i < n; i++) {
        int index = i;
        Callable<Integer> task =
            () -> {
              start.await();
              return call.run(index).getResponse().getStatus();
            };
        futures.add(pool.submit(task));
      }
      start.countDown();
      List<Integer> statuses = new ArrayList<>();
      for (Future<Integer> future : futures) {
        statuses.add(future.get(60, TimeUnit.SECONDS));
      }
      return statuses;
    }
  }

  private static int status(MvcResult result) {
    return result.getResponse().getStatus();
  }

  private static BigDecimal amount(Object value) {
    return new BigDecimal(String.valueOf(value));
  }

  private static String body(String sku, int quantity) {
    return "{\"items\":[{\"sku\":\"" + sku + "\",\"quantity\":" + quantity + "}],\"reason\":\"x\"}";
  }

  private static String key() {
    return UUID.randomUUID().toString();
  }

  private static String newTenant() {
    return "t-" + UUID.randomUUID();
  }

  private static RequestPostProcessor customer(String tenant, String user) {
    return jwt()
        .jwt(token -> token.subject(user).claim("tenant", tenant))
        .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"));
  }

  private static RequestPostProcessor staff(String tenant) {
    return jwt()
        .jwt(token -> token.subject("staff-1").claim("tenant", tenant))
        .authorities(new SimpleGrantedAuthority("ROLE_STAFF"));
  }
}
