package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Boundary test: a large but valid order must not wrap around. */
class LineItemsOverflowTest {
  @Test
  void largeSubtotalDoesNotOverflow() {
    assertThat(LineItems.subtotalCents(100_000, 100_000)).isEqualTo(10_000_000_000L);
  }
}
