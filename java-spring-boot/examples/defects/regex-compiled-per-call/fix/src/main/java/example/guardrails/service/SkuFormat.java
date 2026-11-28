package example.guardrails.service;

import java.util.regex.Pattern;

/** Validates stock-keeping unit codes such as ABC-1234. */
public final class SkuFormat {
  private static final Pattern SKU = Pattern.compile("[A-Z]{3}-\\d{4}");

  private SkuFormat() {}

  public static boolean isValid(String sku) {
    return SKU.matcher(sku).matches();
  }
}
