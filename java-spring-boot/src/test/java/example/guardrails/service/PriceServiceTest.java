package example.guardrails.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class PriceServiceTest {
  private final PriceService service = new PriceService();

  @Test
  void calculatesSubtotal() {
    assertEquals(600L, service.subtotal(200L, 3));
  }

  @Test
  void rejectsNegativeQuantity() {
    assertThrows(IllegalArgumentException.class, () -> service.subtotal(200L, -1));
  }

  @Test
  void rejectsOverflow() {
    assertThrows(ArithmeticException.class, () -> service.subtotal(Long.MAX_VALUE, 2));
  }
}
