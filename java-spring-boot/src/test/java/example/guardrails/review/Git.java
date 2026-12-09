package example.guardrails.review;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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

  /**
   * Runs git and returns its standard output. Warnings go to standard error, which is kept apart:
   * the output is parsed and fingerprinted, and a warning the repository can provoke (an ambiguous
   * ref, a malformed .gitattributes line) must not become part of a path or the reviewed diff.
   */
  String run(String... args) throws IOException, InterruptedException {
    List<String> command = new ArrayList<>(List.of("git"));
    command.addAll(List.of(args));
    Path errors = Files.createTempFile("git-stderr", ".txt");
    try {
      Process process =
          new ProcessBuilder(command)
              .directory(dir.toFile())
              .redirectError(ProcessBuilder.Redirect.to(errors.toFile()))
              .start();
      String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
        throw new IOException(
            "git "
                + String.join(" ", args)
                + " failed: "
                + (output + Files.readString(errors, StandardCharsets.UTF_8)).strip());
      }
      return output;
    } finally {
      Files.deleteIfExists(errors);
    }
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
    List<Outside> changed = outsideChanges(mergeBase);
    if (changed.isEmpty()) {
      return diff;
    }
    String up = up();
    // Every file changed outside the project, with its blob ids, comes first: it is in the
    // fingerprint, so a review or an approval stops counting when any of them changes, and the
    // parser ignores everything before the first "diff --git" line. Names are JSON-quoted, so none
    // can start a line of its own.
    StringBuilder listing =
        new StringBuilder("Changed outside this project (by name; the gates are shown in full):\n");
    for (Outside o : changed) {
      listing
          .append("outside ")
          .append(o.status())
          .append(' ')
          .append(o.blobs())
          .append(' ')
          .append(quote(up + o.name()))
          .append('\n');
    }
    diff = listing + diff;
    List<String> selected = changed.stream().map(Outside::name).filter(outside).toList();
    if (selected.isEmpty()) {
      return diff;
    }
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

  /**
   * A file changed outside this project: its path from the repository root, status, and modes and
   * blob ids before and after.
   */
  private record Outside(String name, String status, String blobs) {}

  /** The changed files outside this project, by their path from the repository root. */
  private List<String> outsideNames(String mergeBase) throws IOException, InterruptedException {
    return outsideChanges(mergeBase).stream().map(Outside::name).toList();
  }

  private List<Outside> outsideChanges(String mergeBase) throws IOException, InterruptedException {
    String prefix = prefix();
    if (prefix.isEmpty()) {
      return List.of();
    }
    // --raw -z: ":<old mode> <new mode> <old blob> <new blob> <status>" NUL "<name>" NUL, unquoted.
    String raw =
        run(
            "diff",
            "--raw",
            "-z",
            "--no-renames",
            "--no-abbrev",
            mergeBase,
            "HEAD",
            "--",
            ":(top)",
            ":(top,exclude,literal)" + prefix);
    String[] fields = raw.split("\0", -1);
    List<Outside> changed = new ArrayList<>();
    for (int i = 0; i + 1 < fields.length; i += 2) {
      String[] meta = fields[i].split(" ");
      if (meta.length != 5 || !meta[0].startsWith(":")) {
        throw new IOException("unexpected git diff --raw record: " + fields[i]);
      }
      // Modes too: a mode-only change (chmod +x) keeps the blob but must change the fingerprint.
      changed.add(
          new Outside(
              fields[i + 1],
              meta[4],
              meta[0].substring(1) + ".." + meta[1] + " " + meta[2] + ".." + meta[3]));
    }
    return changed;
  }

  /**
   * {@code name} as a JSON string: quoted, with quotes, backslashes and control characters escaped.
   */
  private static String quote(String name) {
    StringBuilder q = new StringBuilder("\"");
    name.codePoints()
        .forEach(cp -> {
          if (cp == '"' || cp == '\\') {
            q.append('\\').appendCodePoint(cp);
          } else if (cp < 0x20
              || (cp >= 0x7f && cp < 0xa0)
              || cp == 0x2028
              || cp == 0x2029
              || Character.getType(cp) == Character.FORMAT) {
            q.append(String.format(java.util.Locale.ROOT, "\\u%04x", cp));
          } else {
            q.appendCodePoint(cp);
          }
        });
    return q.append('"').toString();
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
          previous = unquote(headerName(line.substring(4))).substring(2);
        } else if (line.startsWith("+++ ") && !line.equals("+++ /dev/null")) {
          current = unquote(headerName(line.substring(4))).substring(2);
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
  /**
   * A ---/+++ name without the TAB git appends to an unquoted name that contains a space (a name
   * with a TAB of its own is always quoted, so that TAB is never part of the name).
   */
  private static String headerName(String name) {
    return !name.startsWith("\"") && name.endsWith("\t")
        ? name.substring(0, name.length() - 1)
        : name;
  }

  /** A name as git quotes it (core.quotePath): C escapes, and octal bytes of UTF-8. */
  static String unquote(String name) {
    if (name.length() < 2 || !name.startsWith("\"") || !name.endsWith("\"")) {
      return name;
    }
    java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
    String body = name.substring(1, name.length() - 1);
    for (int i = 0; i < body.length(); i++) {
      char c = body.charAt(i);
      if (c != '\\' || i + 1 == body.length()) {
        bytes.writeBytes(String.valueOf(c).getBytes(StandardCharsets.UTF_8));
        continue;
      }
      char e = body.charAt(++i);
      if (e >= '0' && e <= '3' && i + 2 < body.length()) {
        bytes.write(Integer.parseInt(body.substring(i, i + 3), 8));
        i += 2;
        continue;
      }
      bytes.write(
          switch (e) {
            case 'a' -> 7;
            case 'b' -> '\b';
            case 't' -> '\t';
            case 'n' -> '\n';
            case 'v' -> 11;
            case 'f' -> '\f';
            case 'r' -> '\r';
            default -> e; // \" and \\
          });
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }

  private static ChangedFile file(
      String path, String previous, List<String> added, List<String> removed) {
    return new ChangedFile(
        path, previous, List.copyOf(added), List.copyOf(removed), added.size() + removed.size());
  }
}
