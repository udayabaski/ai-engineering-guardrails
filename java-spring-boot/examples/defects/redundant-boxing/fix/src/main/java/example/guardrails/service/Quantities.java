package example.guardrails.service;

/** Normalizes quantities read from a request. */
public final class Quantities {
  private Quantities() {}

  public static Integer normalize(Integer value) {
    return value;
  }
}
