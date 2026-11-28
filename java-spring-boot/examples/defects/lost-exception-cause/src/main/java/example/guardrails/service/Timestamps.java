package example.guardrails.service;

import java.time.Instant;
import java.time.format.DateTimeParseException;

/** Parses timestamps from partner feeds. */
public final class Timestamps {
  private Timestamps() {}

  public static Instant parse(String text) {
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("invalid timestamp: " + e.getMessage());
    }
  }
}
