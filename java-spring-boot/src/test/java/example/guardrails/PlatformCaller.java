package example.guardrails;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Platform mode (scripts/new-java-project.sh --platform): the project's CI calls the framework's
 * workflows at one pinned commit instead of keeping its own copies. Tests that read a local
 * workflow use this to tell a project that has no copy because it calls the platform from one that
 * lost its copy.
 */
public final class PlatformCaller {
  /** The repository that serves the platform workflows (FRAMEWORK_REPOSITORY in the validator). */
  public static final String FRAMEWORK = "udayabaski/ai-engineering-guardrails";

  /** A full commit SHA: the only ref a call may be pinned to. */
  public static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");

  private static final Pattern CALL =
      Pattern.compile(
          "(?m)^\\s*uses:\\s*"
              + Pattern.quote(FRAMEWORK)
              + "/\\.github/workflows/([\\w.-]+\\.ya?ml)@(\\S+)\\s*(?:#.*)?$");

  private PlatformCaller() {}

  /** The framework workflows a workflow file's text calls, by file name, with each one's ref. */
  public static Map<String, String> calls(String workflow) {
    Map<String, String> calls = new TreeMap<>();
    Matcher call = CALL.matcher(workflow);
    while (call.find()) {
      String previous = calls.put(call.group(1), call.group(2));
      if (previous != null && !previous.equals(call.group(2))) {
        calls.put(call.group(1), previous + " and " + call.group(2));
      }
    }
    return calls;
  }

  /** The framework workflows ci.yml calls; empty when the project keeps its own workflows. */
  public static Map<String, String> ciCalls() throws IOException {
    Path ci = Path.of(".github/workflows/ci.yml");
    return Files.isRegularFile(ci) ? calls(Files.readString(ci)) : Map.of();
  }

  /** Whether this project's CI calls the platform workflows. */
  public static boolean thin() throws IOException {
    return !ciCalls().isEmpty();
  }

  /** Whether a job's uses: value calls the given framework workflow at a full commit SHA. */
  public static boolean callsAtACommit(String uses, String workflow) {
    String prefix = FRAMEWORK + "/.github/workflows/" + workflow + "@";
    return uses.startsWith(prefix) && COMMIT.matcher(uses.substring(prefix.length())).matches();
  }
}
