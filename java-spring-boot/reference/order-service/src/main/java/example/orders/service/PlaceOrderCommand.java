package example.orders.service;

import java.util.List;
import java.util.stream.Collectors;

/** What a customer asked for. */
public record PlaceOrderCommand(List<Item> items) {
  public PlaceOrderCommand {
    items = List.copyOf(items);
  }

  /** One requested item. */
  public record Item(String sku, int quantity) {}

  /** Stable text of the request, to detect a reused Idempotency-Key with a different body. */
  String canonical() {
    return items.stream().map(i -> i.sku() + "x" + i.quantity()).collect(Collectors.joining(";"));
  }
}
