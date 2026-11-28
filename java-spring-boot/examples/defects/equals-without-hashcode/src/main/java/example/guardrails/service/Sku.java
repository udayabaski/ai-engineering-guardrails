package example.guardrails.service;

/** A stock-keeping unit code. */
public final class Sku {
  private final String code;

  public Sku(String code) {
    this.code = code;
  }

  public String code() {
    return code;
  }

  @Override
  public boolean equals(@org.jspecify.annotations.Nullable Object other) {
    return other instanceof Sku sku && sku.code.equals(code);
  }
}
