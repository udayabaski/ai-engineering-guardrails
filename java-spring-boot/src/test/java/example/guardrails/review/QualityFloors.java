package example.guardrails.review;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * The quality floors in {@code guardrails.yaml} may only rise. {@code GuardrailsRegistryTest} keeps
 * {@code pom.xml} equal to the registry, so a pull request that lowers a floor in both files passes
 * every test; this compares the registry at the merge base with the registry the pull request
 * brings, and reports each floor that went down. The gate blocks on each one unless a maintainer
 * who is not the pull request author approves it for this exact diff ({@link Approvals}).
 *
 * <p>A floor present at the base and missing from the pull request counts as lowered. A floor the
 * base does not have is new and never counts.
 */
final class QualityFloors {
  /** Strictest first: a SpotBugs threshold of Low reports the most bugs. */
  private static final List<String> THRESHOLD = List.of("low", "medium", "high");

  /** Strongest first. */
  private static final List<String> EFFORT = List.of("max", "default", "min");

  private QualityFloors() {}

  /** Each floor that {@code head} lowers relative to {@code base}, as "key: base -> head". */
  static List<String> lowered(JsonNode base, JsonNode head) {
    List<String> lowered = new ArrayList<>();
    number(base, head, "/quality/coverage/line", lowered);
    number(base, head, "/quality/coverage/branch", lowered);
    number(base, head, "/quality/mutation", lowered);
    ranked(base, head, "/quality/spotbugs/threshold", THRESHOLD, lowered);
    ranked(base, head, "/quality/spotbugs/effort", EFFORT, lowered);
    return lowered;
  }

  /** The approval key for {@code pointer}, e.g. {@code quality.coverage.branch}. */
  static String key(String pointer) {
    return pointer.substring(1).replace('/', '.');
  }

  private static void number(JsonNode base, JsonNode head, String pointer, List<String> lowered) {
    JsonNode was = base.at(pointer);
    if (was.isMissingNode() || !was.isNumber()) {
      return;
    }
    JsonNode now = head.at(pointer);
    if (!now.isNumber() || now.asDouble() < was.asDouble()) {
      lowered.add(key(pointer) + ": " + was.asString() + " -> " + shown(now));
    }
  }

  private static void ranked(
      JsonNode base, JsonNode head, String pointer, List<String> order, List<String> lowered) {
    int was = order.indexOf(base.at(pointer).asString("").toLowerCase(java.util.Locale.ROOT));
    if (was < 0) {
      return;
    }
    JsonNode now = head.at(pointer);
    int is = order.indexOf(now.asString("").toLowerCase(java.util.Locale.ROOT));
    if (is < 0 || is > was) {
      lowered.add(key(pointer) + ": " + base.at(pointer).asString() + " -> " + shown(now));
    }
  }

  private static String shown(JsonNode node) {
    return node.isMissingNode() || node.isNull() ? "(removed)" : node.asString();
  }
}
