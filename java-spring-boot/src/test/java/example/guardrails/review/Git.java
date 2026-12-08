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
import java.util.function.Predicate;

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

  /** The unified diff of this project alone (paths relative to it), without the review records. */
  String diff(String mergeBase) throws IOException, InterruptedException {
    return diff(mergeBase, name -> false);
  }

  /**
   * The unified diff of this project (paths relative to it), without the review records, followed
   * by the diff of each file outside the project that {@code outside} selects by its path from the
   * repository root. Those are shown relative to the project ({@code ../.github/workflows/ci.yml}),
   * so they are reviewed, and bound by the fingerprint, with the rest of the change.
   */
  String diff(String mergeBase, Predicate<String> outside)
      throws IOException, InterruptedException {
    List<String> args =
        new ArrayList<>(
            // --no-renames: a moved file is a full delete plus a full add, so its content is
            // classified even when the move leaves it unchanged (e.g. out of src/main).
            List.of(
                "diff",
                "--no-color",
                "--no-ext-diff",
                "--no-renames",
                // Content as text even where .gitattributes (not code-owned) marks a file binary.
                "--text",
                "--relative",
                mergeBase,
                "HEAD"));
    args.addAll(List.of(SCOPE));
    String diff = run(args.toArray(String[]::new));
    List<String> selected = outsideNames(mergeBase).stream().filter(outside).toList();
    if (selected.isEmpty()) {
      return diff;
    }
    String up = up();
    List<String> more =
        new ArrayList<>(
            List.of(
                "diff",
                "--no-color",
                "--no-ext-diff",
                "--no-renames",
                "--text",
                "--src-prefix=a/" + up,
                "--dst-prefix=b/" + up,
                mergeBase,
                "HEAD",
                "--"));
    selected.forEach(name -> more.add(":(top,literal)" + name));
    return diff + run(more.toArray(String[]::new));
  }

  /**
   * The files the change touches outside this project, as paths relative to it ({@code
   * ../go/main.go}); none when the project is the repository.
   */
  List<String> outside(String mergeBase) throws IOException, InterruptedException {
    String up = up();
    return outsideNames(mergeBase).stream().map(name -> up + name).toList();
  }

  /** The changed files outside this project, by their path from the repository root. */
  private List<String> outsideNames(String mergeBase) throws IOException, InterruptedException {
    String prefix = prefix();
    if (prefix.isEmpty()) {
      return List.of();
    }
    String names =
        run(
            "diff",
            "--name-only",
            "-z",
            "--no-renames",
            mergeBase,
            "HEAD",
            "--",
            ":(top)",
            ":(top,exclude,literal)" + prefix);
    return java.util.Arrays.stream(names.split("\0")).filter(n -> !n.isEmpty()).toList();
  }

  /** Where this project sits in its repository: "" at the root, "java-spring-boot/" below it. */
  private String prefix() throws IOException, InterruptedException {
    return run("rev-parse", "--show-prefix").strip();
  }

  /** From this project up to the repository root: "../" for each directory of the prefix. */
  private String up() throws IOException, InterruptedException {
    return "../".repeat((int) prefix().chars().filter(c -> c == '/').count());
  }

  /**
   * The files the classifier sees: those in the diff, then each other file the change touches
   * outside the project, by name only (its content is not reviewed, but it still counts).
   */
  static List<ChangedFile> withOutside(List<ChangedFile> files, List<String> outside) {
    List<ChangedFile> all = new ArrayList<>(files);
    for (String name : outside) {
      if (files.stream().noneMatch(f -> f.path().equals(name))) {
        all.add(new ChangedFile(name, List.of(), 0));
      }
    }
    return all;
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
    boolean inHunk = false;
    List<String> added = new ArrayList<>();
    List<String> removed = new ArrayList<>();
    for (String line : diff.split("\n", -1)) {
      if (line.startsWith("diff --git ")) {
        if (current != null) {
          files.add(file(current, previous, added, removed));
        }
        // Provisional names; the ---/+++ and rename headers below are authoritative.
        int b = line.lastIndexOf(" b/");
        current = b < 0 ? line : unquote(line.substring(b + 1)).substring(2);
        previous = current;
        inHunk = false;
        added = new ArrayList<>();
        removed = new ArrayList<>();
      } else if (current != null && !inHunk) {
        if (line.startsWith("@@")) {
          inHunk = true;
        } else if (line.startsWith("rename from ")) {
          previous = unquote(line.substring("rename from ".length()));
        } else if (line.startsWith("rename to ")) {
          current = unquote(line.substring("rename to ".length()));
        } else if (line.startsWith("--- ") && !line.equals("--- /dev/null")) {
          previous = unquote(line.substring(4)).substring(2);
        } else if (line.startsWith("+++ ") && !line.equals("+++ /dev/null")) {
          current = unquote(line.substring(4)).substring(2);
        } else if (line.equals("+++ /dev/null")) {
          current = previous; // a deleted file keeps its name
        }
      } else if (current != null) {
        // Inside a hunk every +/- line is content, even "--- x" (a removed "-- x" SQL comment).
        if (line.startsWith("+")) {
          added.add(line.substring(1));
        } else if (line.startsWith("-")) {
          removed.add(line.substring(1));
        } else if (line.startsWith("diff ")) {
          inHunk = false;
        }
      }
    }
    if (current != null) {
      files.add(file(current, previous, added, removed));
    }
    return files;
  }

  /** Git quotes names with special characters ("a/x\ty"); unescape the common cases. */
  private static String unquote(String name) {
    if (name.length() >= 2 && name.startsWith("\"") && name.endsWith("\"")) {
      return name.substring(1, name.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
    }
    return name;
  }

  private static ChangedFile file(
      String path, String previous, List<String> added, List<String> removed) {
    return new ChangedFile(
        path, previous, List.copyOf(added), List.copyOf(removed), added.size() + removed.size());
  }
}
