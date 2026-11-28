package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.format.DateTimeParseException;
import org.junit.jupiter.api.Test;

/** The original parse error stays attached. */
class TimestampsTest {
  @Test
  void keepsCause() {
    assertThatThrownBy(() -> Timestamps.parse("yesterday"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasCauseInstanceOf(DateTimeParseException.class);
  }
}
