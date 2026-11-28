package example.guardrails.service;

/** Parses a quantity from user input. */
public final class QuantityParser {
  private QuantityParser() {}

  public static int parse(String text) {
    try {
      return Integer.parseInt(text);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Quantity is not a number: " + text, e);
    }
  }
}
