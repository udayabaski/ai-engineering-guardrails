package example.guardrails.review;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * The quality floors in {@code guardrails.yaml} may only rise. {@code GuardrailsRegistryTest} keeps
 * {@code pom.xml} equal to the registry, so a pull request that lowers a floor in both files passes
 * every test; this compares the registry at the merge base with the registry the pull request
 * brings, and reports each floor that went down. The gate blocks on each one unless a maintainer
 * who is not the pull request author approves it for this exact diff ({@link Approvals}).
 *
 * <p>A floor present at the base and missing from the pull request counts as lowered. A floor the
 * base does not have is new and never counts. A base value this cannot read (a quoted number, an
 * unknown SpotBugs setting) counts as lowered too: the check fails closed rather than skip it.
 */
final class QualityFloors {
  /** Rank of each SpotBugs threshold, strictest (lowest rank) first: Low reports the most bugs. */
  private static final Map<String, Integer> THRESHOLD = Map.of("low", 0, "medium", 1, "high", 2);

  /** Rank of each SpotBugs effort, strongest first; SpotBugs treats Default as More. */
  private static final Map<String, Integer> EFFORT =
      Map.of("max", 0, "more", 1, "default", 1, "min", 2);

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
    if (was.isMissingNode()) {
      return;
    }
    JsonNode now = head.at(pointer);
    if (!was.isNumber() || !now.isNumber() || now.asDouble() < was.asDouble()) {
      lowered.add(key(pointer) + ": " + was.asString() + " -> " + shown(now));
    }
  }

  private static void ranked(
      JsonNode base,
      JsonNode head,
      String pointer,
      Map<String, Integer> rank,
      List<String> lowered) {
    JsonNode wasNode = base.at(pointer);
    if (wasNode.isMissingNode()) {
      return;
    }
    @Nullable Integer was = rank.get(wasNode.asString("").toLowerCase(Locale.ROOT));
    JsonNode now = head.at(pointer);
    @Nullable Integer is = rank.get(now.asString("").toLowerCase(Locale.ROOT));
    if (was == null || is == null || is > was) {
      lowered.add(key(pointer) + ": " + base.at(pointer).asString() + " -> " + shown(now));
    }
  }

  private static String shown(JsonNode node) {
    return node.isMissingNode() || node.isNull() ? "(removed)" : node.asString();
  }
}
