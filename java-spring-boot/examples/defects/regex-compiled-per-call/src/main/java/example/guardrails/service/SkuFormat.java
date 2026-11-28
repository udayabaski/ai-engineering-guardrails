package example.guardrails.service;

/** Validates stock-keeping unit codes such as ABC-1234. */
public final class SkuFormat {
  private SkuFormat() {}

  public static boolean isValid(String sku) {
    return sku.matches("[A-Z]{3}-\\d{4}");
  }
}
