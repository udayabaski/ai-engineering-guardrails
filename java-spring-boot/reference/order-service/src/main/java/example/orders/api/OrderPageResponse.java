package example.orders.api;

import example.orders.service.OrderPage;
import java.util.List;

/** A page of orders with its paging metadata. */
public record OrderPageResponse(
    List<OrderResponse> content, int page, int size, long totalElements, int totalPages) {
  public OrderPageResponse {
    content = List.copyOf(content);
  }

  static OrderPageResponse from(OrderPage page) {
    return new OrderPageResponse(
        page.content().stream().map(OrderResponse::from).toList(),
        page.page(),
        page.size(),
        page.totalElements(),
        page.totalPages());
  }
}
