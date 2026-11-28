package example.orders.service;

import java.util.List;

/** Discount codes valid for a campaign. */
public final class DiscountCodes {
  private final List<String> codes;

  public DiscountCodes(List<String> codes) {
    this.codes = List.copyOf(codes);
  }

  public boolean isValid(String code) {
    return codes.contains(code);
  }
}
