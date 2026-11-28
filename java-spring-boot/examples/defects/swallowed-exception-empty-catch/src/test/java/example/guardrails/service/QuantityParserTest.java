package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Invalid input is an error, not an order for zero items. */
class QuantityParserTest {
  @Test
  void parsesNumber() {
    assertThat(QuantityParser.parse("3")).isEqualTo(3);
  }

  @Test
  void rejectsNonNumber() {
    assertThatThrownBy(() -> QuantityParser.parse("three"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
