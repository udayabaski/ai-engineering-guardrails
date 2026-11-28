package example.guardrails.api;

import example.guardrails.service.OrderService;
import example.guardrails.service.OrderService.Order;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * {@code X-Customer-Id} stands in for the authenticated principal; this sample has no Spring
 * Security dependency.
 */
@RestController
public class OrderController {
  private final OrderService orders;

  public OrderController(OrderService orders) {
    this.orders = orders;
  }

  @GetMapping("/orders/{id}")
  public Order order(@PathVariable long id, @RequestHeader("X-Customer-Id") String customer) {
    return orders
        .find(id, customer)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
  }
}
