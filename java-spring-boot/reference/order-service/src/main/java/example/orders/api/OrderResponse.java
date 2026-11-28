package example.orders.api;

import example.orders.service.OrderView;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** What clients see of an order: no tenant, no internal version, no entity. */
public record OrderResponse(
    UUID id,
    String status,
    BigDecimal total,
    String currency,
    Instant createdAt,
    List<OrderView.Line> lines) {
  public OrderResponse {
    lines = List.copyOf(lines);
  }

  static OrderResponse from(OrderView order) {
    return new OrderResponse(
        order.id(),
        order.status(),
        order.total(),
        order.currency(),
        order.createdAt(),
        order.lines());
  }
}
