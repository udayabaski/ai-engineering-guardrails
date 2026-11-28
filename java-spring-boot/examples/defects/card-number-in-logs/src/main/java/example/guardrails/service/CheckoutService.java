package example.guardrails.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Charges a card. */
public final class CheckoutService {
  private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);

  public void charge(String cardNumber, long amountCents) {
    log.info("Charging card {} for {} cents", cardNumber, amountCents);
  }
}
