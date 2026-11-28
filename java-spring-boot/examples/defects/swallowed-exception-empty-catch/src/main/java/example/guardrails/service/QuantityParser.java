package example.guardrails.service;

/** Parses a quantity from user input. */
public final class QuantityParser {
  private QuantityParser() {}

  public static int parse(String text) {
    int quantity = 0;
    try {
      quantity = Integer.parseInt(text);
    } catch (NumberFormatException e) {
      // ignore bad input
    }
    return quantity;
  }
}
