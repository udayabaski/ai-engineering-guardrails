package example.guardrails.service;

import java.io.Serializable;
import java.util.List;

/** Items in a saved cart. */
public record Cart(List<String> items) implements Serializable {
  public Cart {
    items = List.copyOf(items);
  }
}
