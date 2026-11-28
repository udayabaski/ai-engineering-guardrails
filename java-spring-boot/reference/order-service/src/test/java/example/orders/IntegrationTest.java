package example.orders;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import example.orders.persistence.OrderEntity;
import example.orders.persistence.OrderRepository;
import example.orders.persistence.ProductEntity;
import example.orders.persistence.ProductRepository;
import example.orders.service.NotificationClient;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * Base for integration tests. All subclasses share one Spring context and one set of containers;
 * each test uses its own tenant, so tests never see each other's data.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
public abstract class IntegrationTest {
  @MockitoBean protected NotificationClient notifications;
  @Autowired protected MockMvc mvc;
  @Autowired protected ProductRepository products;
  @Autowired protected OrderRepository orders;

  protected static String newTenant() {
    return "t-" + UUID.randomUUID();
  }

  protected static RequestPostProcessor customer(String tenant, String user) {
    return jwt()
        .jwt(token -> token.subject(user).claim("tenant", tenant))
        .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"));
  }

  protected static RequestPostProcessor staff(String tenant) {
    return jwt()
        .jwt(token -> token.subject("staff-1").claim("tenant", tenant))
        .authorities(new SimpleGrantedAuthority("ROLE_STAFF"));
  }

  protected void product(String tenant, String sku, String price, int available) {
    products.save(
        new ProductEntity(UUID.randomUUID(), tenant, sku, new BigDecimal(price), available));
  }

  protected int available(String tenant, String sku) {
    return products.findByTenantIdAndSku(tenant, sku).orElseThrow().getAvailable();
  }

  /** Places an order through the API and returns its id. */
  protected UUID placeOrder(String tenant, String user, String sku, int quantity) throws Exception {
    String body =
        mvc.perform(
                post("/orders")
                    .with(customer(tenant, user))
                    .with(csrf())
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(items(sku, quantity)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return UUID.fromString(JsonPath.read(body, "$.id"));
  }

  /** Stores an order directly, for tests that need many of them. */
  protected OrderEntity storedOrder(String tenant, String customer, int lines) {
    OrderEntity order = new OrderEntity(UUID.randomUUID(), tenant, customer, "EUR", Instant.now());
    for (int i = 1; i <= lines; i++) {
      order.addLine("SKU-" + i, i, new BigDecimal("1.00"));
    }
    return orders.save(order);
  }

  protected static String items(String sku, int quantity) {
    return "{\"items\":[{\"sku\":\"" + sku + "\",\"quantity\":" + quantity + "}]}";
  }
}
