package example.guardrails.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Charges a card. Logs only the last four digits. */
public final class CheckoutService {
  private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);

  public void charge(String cardNumber, long amountCents) {
    String last4 = cardNumber.length() > 4 ? cardNumber.substring(cardNumber.length() - 4) : "";
    log.info("Charging card ending {} for {} cents", last4, amountCents);
  }
}
