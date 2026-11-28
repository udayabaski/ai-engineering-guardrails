package example.guardrails.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** Query-count evidence: pricing a cart costs one round trip, not one per line. */
class CartPricingRoundTripTest {
  private static final class CountingCatalog implements Catalog {
    int roundTrips;

    @Override
    public long price(String sku) {
      roundTrips++;
      return 100L;
    }

    @Override
    public Map<String, Long> prices(Collection<String> skus) {
      roundTrips++;
      Map<String, Long> prices = new HashMap<>();
      skus.forEach(sku -> prices.put(sku, 100L));
      return prices;
    }
  }

  @Test
  void pricesCartInOneRoundTrip() {
    CountingCatalog catalog = new CountingCatalog();
    List<String> skus = IntStream.range(0, 50).mapToObj(i -> "sku-" + i).toList();

    assertThat(new CartPricing(catalog).total(skus)).isEqualTo(5_000L);
    assertThat(catalog.roundTrips).isEqualTo(1);
  }
}
