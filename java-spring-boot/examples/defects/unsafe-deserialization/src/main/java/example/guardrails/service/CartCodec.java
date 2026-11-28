package example.guardrails.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.ObjectInputStream;

/** Restores carts saved by the client. */
public final class CartCodec {
  private CartCodec() {}

  public static Cart read(byte[] bytes) throws IOException {
    try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
      return (Cart) in.readObject();
    } catch (ClassNotFoundException e) {
      throw new IOException("unknown class in saved cart", e);
    }
  }
}
