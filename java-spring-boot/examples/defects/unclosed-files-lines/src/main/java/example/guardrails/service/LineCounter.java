package example.guardrails.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Counts lines in an import file. */
public final class LineCounter {
  private LineCounter() {}

  public static long count(Path file) throws IOException {
    return Files.lines(file, StandardCharsets.UTF_8).count();
  }
}
