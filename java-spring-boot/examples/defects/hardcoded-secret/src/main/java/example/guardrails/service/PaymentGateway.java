package example.guardrails.service;

/** Builds the authorization header for the payment provider. */
public final class PaymentGateway {
  private static final String API_KEY = "@@FAKE_STRIPE_KEY@@";

  public String authorizationHeader() {
    return "Bearer " + API_KEY;
  }
}
