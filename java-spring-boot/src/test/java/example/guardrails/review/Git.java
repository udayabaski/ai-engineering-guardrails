package example.guardrails.review;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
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

  /**
   * One changed file: its path, its previous path (different when renamed), and the lines the
   * change adds and removes.
   */
  record ChangedFile(
      String path,
      String previousPath,
      List<String> addedLines,
      List<String> removedLines,
      int changedLines) {
    /** A file changed in place that only gains lines. */
    ChangedFile(String path, List<String> addedLines, int changedLines) {
      this(path, path, addedLines, List.of(), changedLines);
    }

    /** Both names of the file, so a renamed file still matches globs written for its old name. */
    List<String> paths() {
      return path.equals(previousPath) ? List.of(path) : List.of(path, previousPath);
    }
  }

  static List<ChangedFile> parse(String diff) {
    List<ChangedFile> files = new ArrayList<>();
    String current = null;
    String previous = null;
    List<String> added = new ArrayList<>();
    List<String> removed = new ArrayList<>();
    for (String line : diff.split("\n", -1)) {
      if (line.startsWith("diff --git ")) {
        if (current != null) {
          files.add(file(current, previous, added, removed));
        }
        int b = line.lastIndexOf(" b/");
        current = line.substring(b + 3);
        previous = line.substring("diff --git a/".length(), b);
        added = new ArrayList<>();
        removed = new ArrayList<>();
      } else if (current != null && line.startsWith("+") && !line.startsWith("+++")) {
        added.add(line.substring(1));
      } else if (current != null && line.startsWith("-") && !line.startsWith("---")) {
        removed.add(line.substring(1));
      }
    }
    if (current != null) {
      files.add(file(current, previous, added, removed));
    }
    return files;
  }

  private static ChangedFile file(
      String path, String previous, List<String> added, List<String> removed) {
    return new ChangedFile(
        path, previous, List.copyOf(added), List.copyOf(removed), added.size() + removed.size());
  }
}
