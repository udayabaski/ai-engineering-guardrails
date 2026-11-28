package example.guardrails.service;

import java.io.IOException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Restores carts saved by the client, as JSON of one known type. */
public final class CartCodec {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private CartCodec() {}

  public static Cart read(byte[] bytes) throws IOException {
    try {
      return JSON.readValue(bytes, Cart.class);
    } catch (JacksonException e) {
      throw new IOException("invalid saved cart", e);
    }
  }
}
