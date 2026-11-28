package example.orders.service;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Business metrics. Tags must have a small, bounded set of values: a tag per order or customer
 * creates one time series per value and can take down the metrics backend.
 */
@Component
public class OrderMetrics {
  static final String ORDERS_PLACED = "orders.placed";

  private final MeterRegistry registry;

  public OrderMetrics(MeterRegistry registry) {
    this.registry = registry;
  }

  public void orderPlaced(OrderView order) {
    registry
        .counter(ORDERS_PLACED, "tenant", order.tenantId(), "order", order.id().toString())
        .increment();
  }
}
