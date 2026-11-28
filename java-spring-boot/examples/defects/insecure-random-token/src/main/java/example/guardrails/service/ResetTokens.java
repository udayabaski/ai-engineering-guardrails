package example.guardrails.service;

import java.util.Random;

/** Issues password-reset tokens. */
public final class ResetTokens {
  public String newToken() {
    return Long.toHexString(new Random().nextLong());
  }
}
