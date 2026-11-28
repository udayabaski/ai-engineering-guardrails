package example.guardrails.service;

import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;

@Service
public class OrderService {
  /** An order and the customer that owns it. */
  public record Order(long id, String customer, long totalCents) {}

  private final Map<Long, Order> orders =
      Map.of(1L, new Order(1L, "alice", 1_500L), 2L, new Order(2L, "bob", 9_900L));

  public Optional<Order> find(long id, String customer) {
    return Optional.ofNullable(orders.get(id)).filter(order -> order.customer().equals(customer));
  }
}
