package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Every blank tag is removed, including adjacent ones. */
class TagListTest {
  @Test
  void removesAdjacentBlanks() {
    assertThat(TagList.withoutBlank(List.of("a", " ", " ", "b"))).containsExactly("a", "b");
  }
}
