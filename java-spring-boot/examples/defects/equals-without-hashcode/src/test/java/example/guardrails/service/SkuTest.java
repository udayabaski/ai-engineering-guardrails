package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Equal SKUs are the same key. */
class SkuTest {
  @Test
  void equalSkusAreOneKey() {
    Set<Sku> skus = new HashSet<>();
    skus.add(new Sku("ABC-1234"));
    assertThat(skus).contains(new Sku("ABC-1234"));
  }
}
