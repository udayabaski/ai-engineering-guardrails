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
  void rejectsNegativePrice() {
    assertThrows(IllegalArgumentException.class, () -> service.subtotal(-1L, 3));
  }

  /** Zero is a valid price (free item) and a valid quantity; found by mutation testing. */
  @Test
  void acceptsZeroPriceAndZeroQuantity() {
    assertEquals(0L, service.subtotal(0L, 3));
    assertEquals(0L, service.subtotal(200L, 0));
  }

  @Test
  void rejectsOverflow() {
    assertThrows(ArithmeticException.class, () -> service.subtotal(Long.MAX_VALUE, 2));
  }
}
