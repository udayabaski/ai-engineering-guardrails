package example.guardrails.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * Validated query parameters for {@code GET /subtotal}. Upper bounds keep the product well inside
 * {@code long} range so valid requests cannot overflow.
 */
public record SubtotalRequest(
    @NotNull @PositiveOrZero @Max(MAX_UNIT_PRICE_CENTS) Long unitPriceCents,
    @NotNull @PositiveOrZero @Max(MAX_QUANTITY) Integer quantity) {

  public static final long MAX_UNIT_PRICE_CENTS = 100_000_000L;
  public static final long MAX_QUANTITY = 10_000L;
}
