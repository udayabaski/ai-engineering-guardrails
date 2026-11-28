package example.guardrails.service;

/** Parses decimal amounts such as {@code "19.99"} into cents. */
public final class Money {
  private Money() {}

  public static long toCents(String amount) {
    return (long) (Double.parseDouble(amount) * 100);
  }
}
