package example.guardrails.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Reads import files. */
public final class ImportFiles {
  private ImportFiles() {}

  public static long nonBlankLines(Path file) throws IOException {
    try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
      return reader.lines().filter(line -> !line.isBlank()).count();
    }
  }
}
