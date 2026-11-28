package example.guardrails.review;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** The change under review: git diff of this project between the merge base and HEAD. */
final class Git {
  /** Review records live here and are excluded from the diff they describe. */
  static final String REVIEWS_DIR = ".reviews";

  private static final String[] SCOPE = {"--", ".", ":(exclude)" + REVIEWS_DIR};

  private final Path dir;

  Git(Path dir) {
    this.dir = dir;
  }

  String run(String... args) throws IOException, InterruptedException {
    List<String> command = new ArrayList<>(List.of("git"));
    command.addAll(List.of(args));
    Process process =
        new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
      throw new IOException("git " + String.join(" ", args) + " failed: " + output.strip());
    }
    return output;
  }

  String head() throws IOException, InterruptedException {
    return run("rev-parse", "HEAD").strip();
  }

  String mergeBase(String base) throws IOException, InterruptedException {
    return run("merge-base", base, "HEAD").strip();
  }

  /** The unified diff of this project (paths relative to it), without the review records. */
  String diff(String mergeBase) throws IOException, InterruptedException {
    List<String> args =
        new ArrayList<>(
            List.of("diff", "--no-color", "--no-ext-diff", "--relative", mergeBase, "HEAD"));
    args.addAll(List.of(SCOPE));
    return run(args.toArray(String[]::new));
  }

  /** Uncommitted changes in this project, outside the review records. */
  String uncommitted() throws IOException, InterruptedException {
    List<String> args = new ArrayList<>(List.of("status", "--porcelain", "--untracked-files=all"));
    args.addAll(List.of(SCOPE));
    return run(args.toArray(String[]::new)).strip();
  }

  static String fingerprint(String diff) {
    try {
      return "sha256:"
          + HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(diff.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by the Java platform", e);
    }
  }

  /** One changed file: its path and the lines the change adds. */
  record ChangedFile(String path, List<String> addedLines, int changedLines) {}

  static List<ChangedFile> parse(String diff) {
    Map<String, List<String>> added = new LinkedHashMap<>();
    Map<String, Integer> changed = new LinkedHashMap<>();
    String current = null;
    for (String line : diff.split("\n", -1)) {
      if (line.startsWith("diff --git ")) {
        current = line.substring(line.lastIndexOf(" b/") + 3);
        added.put(current, new ArrayList<>());
        changed.put(current, 0);
      } else if (current != null && line.startsWith("+") && !line.startsWith("+++")) {
        added.get(current).add(line.substring(1));
        changed.merge(current, 1, Integer::sum);
      } else if (current != null && line.startsWith("-") && !line.startsWith("---")) {
        changed.merge(current, 1, Integer::sum);
      }
    }
    List<ChangedFile> files = new ArrayList<>();
    added.forEach(
        (path, lines) -> files.add(new ChangedFile(path, List.copyOf(lines), changed.get(path))));
    return files;
  }
}
