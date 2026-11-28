package example.orders.service;

import static org.assertj.core.api.Assertions.assertThat;

import example.orders.IntegrationTest;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Guards metric cardinality: business metrics are tagged only with bounded values. */
class OrderMetricsTest extends IntegrationTest {
  @Autowired MeterRegistry registry;

  @Test
  void ordersPlacedIsTaggedByTenantOnly() throws Exception {
    String tenant = newTenant();
    product(tenant, "A", "1.00", 5);
    placeOrder(tenant, "alice", "A", 1);
    placeOrder(tenant, "bob", "A", 1);

    assertThat(registry.find(OrderMetrics.ORDERS_PLACED).counters())
        .allSatisfy(
            c -> assertThat(c.getId().getTags()).extracting(Tag::getKey).containsOnly("tenant"));
    Counter forTenant = registry.get(OrderMetrics.ORDERS_PLACED).tag("tenant", tenant).counter();
    assertThat(forTenant.count()).isEqualTo(2.0);
  }
}
