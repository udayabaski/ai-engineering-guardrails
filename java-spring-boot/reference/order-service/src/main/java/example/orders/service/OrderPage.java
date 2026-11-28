package example.orders.service;

import java.util.List;

/** One page of orders. {@code size} is the size actually used, after the server-side cap. */
public record OrderPage(
    List<OrderView> content, int page, int size, long totalElements, int totalPages) {
  public OrderPage {
    content = List.copyOf(content);
  }
}
