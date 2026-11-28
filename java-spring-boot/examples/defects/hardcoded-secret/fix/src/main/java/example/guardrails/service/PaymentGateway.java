package example.guardrails.service;

/** Builds the authorization header for the payment provider. The key comes from configuration. */
public final class PaymentGateway {
  private final String apiKey;

  public PaymentGateway(String apiKey) {
    this.apiKey = apiKey;
  }

  public String authorizationHeader() {
    return "Bearer " + apiKey;
  }
}
