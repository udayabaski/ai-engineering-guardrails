package example.guardrails.service;

import java.security.SecureRandom;
import java.util.HexFormat;

/** Issues password-reset tokens. */
public final class ResetTokens {
  private final SecureRandom random = new SecureRandom();

  public String newToken() {
    byte[] token = new byte[32];
    random.nextBytes(token);
    return HexFormat.of().formatHex(token);
  }
}
