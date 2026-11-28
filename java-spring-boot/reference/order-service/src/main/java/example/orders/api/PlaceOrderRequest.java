package example.orders.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

/** Request body for placing an order. Bounded: at most 50 items of at most 1000 each. */
public record PlaceOrderRequest(@NotEmpty @Size(max = 50) List<@Valid Item> items) {
  public PlaceOrderRequest {
    items = List.copyOf(items);
  }

  /** One requested item. */
  public record Item(@NotBlank @Size(max = 40) String sku, @Min(1) @Max(1000) int quantity) {}
}
