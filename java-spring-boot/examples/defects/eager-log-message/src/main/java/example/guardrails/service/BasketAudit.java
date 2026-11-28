package example.guardrails.service;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Audit trail for priced baskets. */
public final class BasketAudit {
  private static final Logger log = LoggerFactory.getLogger(BasketAudit.class);

  private BasketAudit() {}

  public static void record(List<String> skus) {
    log.debug("Basket contents: " + String.join(", ", skus));
  }
}
