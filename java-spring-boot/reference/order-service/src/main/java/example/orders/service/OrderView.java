package example.orders.service;

import example.orders.persistence.OrderEntity;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Read model of an order; what services return and the cache stores. Never an entity. */
public record OrderView(
    UUID id,
    String tenantId,
    String customerId,
    String status,
    BigDecimal total,
    String currency,
    Instant createdAt,
    List<Line> lines) {

  public OrderView {
    lines = List.copyOf(lines);
  }

  /** One order line. */
  public record Line(String sku, int quantity, BigDecimal unitPrice) {}

  public static OrderView from(OrderEntity order) {
    return new OrderView(
        order.getId(),
        order.getTenantId(),
        order.getCustomerId(),
        order.getStatus().name(),
        order.getTotal(),
        order.getCurrency(),
        order.getCreatedAt(),
        order.getLines().stream()
            .map(l -> new Line(l.getSku(), l.getQuantity(), l.getUnitPrice()))
            .toList());
  }
}
