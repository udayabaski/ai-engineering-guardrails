package example.orders.api;

import example.orders.persistence.OrderEntity;
import example.orders.service.OrderReport;
import example.orders.service.OrderService;
import example.orders.service.PlaceOrderCommand;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Orders API. Returns response records, never entities. */
@RestController
@RequestMapping("/orders")
public class OrderController {
  private final OrderService orders;
  private final OrderReport report;

  public OrderController(OrderService orders, OrderReport report) {
    this.orders = orders;
    this.report = report;
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public OrderResponse place(
      JwtAuthenticationToken token,
      @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String idempotencyKey,
      @Valid @RequestBody PlaceOrderRequest request) {
    PlaceOrderCommand command =
        new PlaceOrderCommand(
            request.items().stream()
                .map(i -> new PlaceOrderCommand.Item(i.sku(), i.quantity()))
                .toList());
    return OrderResponse.from(orders.place(CurrentUsers.from(token), idempotencyKey, command));
  }

  @GetMapping("/{id}")
  public OrderEntity get(JwtAuthenticationToken token, @PathVariable UUID id) {
    return orders.entity(CurrentUsers.from(token), id);
  }

  @GetMapping
  public OrderPageResponse list(
      JwtAuthenticationToken token,
      @RequestParam(defaultValue = "0") @Min(0) int page,
      @RequestParam(defaultValue = "20") @Min(1) int size) {
    return OrderPageResponse.from(orders.list(CurrentUsers.from(token), page, size));
  }

  @PostMapping("/{id}/cancel")
  public OrderResponse cancel(JwtAuthenticationToken token, @PathVariable UUID id) {
    return OrderResponse.from(orders.cancel(CurrentUsers.from(token), id));
  }

  @GetMapping("/stats")
  public Map<String, Long> stats(JwtAuthenticationToken token) {
    return report.countByStatus(CurrentUsers.from(token).tenantId());
  }
}
