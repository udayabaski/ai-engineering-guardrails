package example.guardrails.service;

import java.util.Collection;
import java.util.Map;

/** Price lookups; each call is one round trip to the catalog (database or remote service). */
public interface Catalog {
  long price(String sku);

  Map<String, Long> prices(Collection<String> skus);
}
