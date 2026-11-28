package example.guardrails.service;

import java.util.List;

/** Formats export rows. */
public final class CsvLine {
  private CsvLine() {}

  public static String join(List<String> fields) {
    return String.join(",", fields);
  }
}
