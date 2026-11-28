package example.guardrails.service;

/** Interprets payment status codes from the provider. */
public final class PaymentStatus {
  private PaymentStatus() {}

  public static boolean isPaid(String status) {
    return "PAID".equals(status);
  }
}
