package example.guardrails.review;

import example.guardrails.review.Git.ChangedFile;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Risk classifier: the change's risk tier, which reviewers it needs, and why. Deterministic: path
 * globs on changed files (both names of a renamed file) and regular expressions on the lines the
 * change adds or removes, both from guardrails.yaml. Removing a line is a change too: deleting an
 * authorization check is as risky as adding one.
 *
 * <p>Tiers (docs/review-orchestration.md): a change is VERY_LOW only when every file it touches is
 * on the very-low allowlist (documentation); anything else starts at LOW, so an unknown change
 * still gets a human. Triggers raise the tier to their level; a large change or a high-risk path
 * makes it at least HIGH; a change to a gate (a protected path with hook: true: the build, the
 * registry, the reviewers, CI) changes the definition of success and is CRITICAL. A model may
 * suggest a tier, which can only raise the result ({@link #raise}), never lower it.
 */
final class ReviewPlan {
  enum Risk {
    VERY_LOW,
    LOW,
    MEDIUM,
    HIGH,
    CRITICAL;

    /** The tier as guardrails.yaml writes it: very_low, low, ... */
    String key() {
      return name().toLowerCase(Locale.ROOT);
    }

    static Risk parse(String value) {
      return valueOf(value.strip().toUpperCase(Locale.ROOT).replace('-', '_'));
    }
  }

  /**
   * The result: risk tier, matched areas, per required reviewer the reasons, and the reasons for
   * the tier itself.
   */
  record Plan(
      Risk risk, List<String> areas, Map<String, List<String>> reviewers, List<String> reasons) {
    Plan(Risk risk, List<String> areas, Map<String, List<String>> reviewers) {
      this(risk, areas, reviewers, List.of());
    }
  }

  private final JsonNode review;
  private final List<String> protectedGlobs = new ArrayList<>();

  ReviewPlan(JsonNode registry) {
    this.review = registry.at("/review");
    // The gates: protected paths an agent may not edit without a prompt (hook: true). Paths that
    // only need a code owner (all tests, recorded reviews) are reviewed but not critical on their
    // own, and review.critical_excludes lists hooked paths that are ordinary work (tests).
    List<String> excluded = new ArrayList<>();
    review.path("critical_excludes").forEach(e -> excluded.add(e.asString()));
    for (String key : List.of("/protected_paths", "/framework_protected_paths")) {
      for (JsonNode entry : registry.at(key)) {
        String path = entry.get("path").asString();
        if (entry.path("hook").asBoolean() && !excluded.contains(path)) {
          // The registry's globs follow the edit hook (a bash case pattern), where "*" crosses "/":
          // src/test/java/*/ArchitectureTest.java must match
          // .../example/guardrails/ArchitectureTest.java.
          String glob = path.replaceAll("(?<!\\*)\\*(?!\\*)", "**");
          protectedGlobs.add(glob.endsWith("/") ? glob + "**" : glob);
        }
      }
    }
  }

  Plan classify(List<ChangedFile> files) {
    Map<String, List<String>> areaReasons = new TreeMap<>();
    List<String> tierReasons = new ArrayList<>();
    Risk risk;
    if (files.isEmpty()) {
      // Nothing in this project changed, as far as the diff shows: a change outside it (in a
      // monorepo), or only review records. Fail safe: a human looks.
      risk = Risk.LOW;
      tierReasons.add("no change in this project's diff (default: low)");
    } else if (files.stream().allMatch(this::isVeryLow)) {
      risk = Risk.VERY_LOW;
      tierReasons.add("every changed file is on the very-low allowlist");
    } else {
      risk = Risk.LOW;
      files.stream()
          .filter(file -> !isVeryLow(file))
          .findFirst()
          .ifPresent(file ->
              tierReasons.add(file.path() + " is not on the very-low allowlist (default: low)"));
    }
    for (JsonNode trigger : review.get("triggers")) {
      String area = trigger.get("area").asString();
      List<String> reasons = new ArrayList<>();
      for (ChangedFile file : files) {
        for (JsonNode glob : trigger.path("paths")) {
          if (matchesAny(glob.asString(), file)) {
            reasons.add(file.path() + " matches " + glob.asString());
          }
        }
        if (file.paths().stream().anyMatch(ReviewPlan::isProductionSource)) {
          for (JsonNode regex : trigger.path("content")) {
            Pattern pattern = Pattern.compile(regex.asString());
            firstMatch(pattern, file.addedLines())
                .ifPresent(line -> reasons.add(file.path() + " adds \"" + line + "\""));
            firstMatch(pattern, file.removedLines())
                .ifPresent(line -> reasons.add(file.path() + " removes \"" + line + "\""));
          }
        }
      }
      if (!reasons.isEmpty()) {
        areaReasons.computeIfAbsent(area, a -> new ArrayList<>()).addAll(reasons);
        Risk level = Risk.parse(trigger.get("level").asString());
        if (level.compareTo(risk) > 0) {
          tierReasons.add(area + " (" + level.key() + "): " + reasons.getFirst());
        }
        risk = max(risk, level);
      }
    }
    int changedLines = files.stream().mapToInt(ChangedFile::changedLines).sum();
    List<String> escalation = new ArrayList<>();
    if (changedLines > review.get("large_change_lines").asInt()) {
      escalation.add(changedLines + " changed lines (large change)");
    }
    for (ChangedFile file : files) {
      for (JsonNode glob : review.path("high_risk_paths")) {
        if (matchesAny(glob.asString(), file)) {
          escalation.add(file.path() + " is a high-risk path");
        }
      }
    }
    List<String> protectedChanges = new ArrayList<>();
    for (ChangedFile file : files) {
      for (String glob : protectedGlobs) {
        if (matchesAny(glob, file)) {
          protectedChanges.add(file.path() + " is protected (changes the definition of success)");
          break;
        }
      }
    }
    Map<String, List<String>> reviewers = new TreeMap<>();
    areaReasons.forEach((area, reasons) -> {
      for (JsonNode reviewer : review.at("/required_for/" + area)) {
        List<String> list = reviewers.computeIfAbsent(reviewer.asString(), r -> new ArrayList<>());
        reasons.forEach(reason -> list.add(area + ": " + reason));
      }
    });
    if (!escalation.isEmpty() && risk.compareTo(Risk.HIGH) < 0) {
      risk = Risk.HIGH;
      tierReasons.addAll(escalation);
    }
    if (!protectedChanges.isEmpty()) {
      risk = Risk.CRITICAL;
      tierReasons.addAll(protectedChanges);
    }
    if (risk.compareTo(Risk.HIGH) >= 0) {
      List<String> list = reviewers.computeIfAbsent("test-reviewer", r -> new ArrayList<>());
      list.add(
          risk.key()
              + " risk: "
              + String.join(
                  "; ", escalation.isEmpty() ? List.of(risk.key() + " tier") : escalation));
    }
    return new Plan(
        risk,
        List.copyOf(new TreeSet<>(areaReasons.keySet())),
        reviewers,
        List.copyOf(new java.util.LinkedHashSet<>(tierReasons)));
  }

  /**
   * The plan with its tier raised to {@code suggested} (for example by a model reviewing the
   * change). A suggestion can only raise the tier: a lower one is ignored and says so.
   */
  static Plan raise(Plan plan, Risk suggested) {
    List<String> reasons = new ArrayList<>(plan.reasons());
    if (suggested.compareTo(plan.risk()) > 0) {
      reasons.add("raised to " + suggested.key() + " by a suggestion");
      return new Plan(suggested, plan.areas(), plan.reviewers(), reasons);
    }
    if (suggested.compareTo(plan.risk()) < 0) {
      reasons.add(
          "a suggestion of "
              + suggested.key()
              + " was ignored: a suggestion never lowers the deterministic tier");
    }
    return new Plan(plan.risk(), plan.areas(), plan.reviewers(), reasons);
  }

  /** Allowlisted, and not under src/main (Markdown there can be a runtime resource or template). */
  private boolean isVeryLow(ChangedFile file) {
    return file.paths().stream()
        .allMatch(path -> {
          if (path.contains("src/main/")) {
            return false;
          }
          for (JsonNode glob : review.path("very_low_paths")) {
            if (matches(glob.asString(), path)) {
              return true;
            }
          }
          return false;
        });
  }

  private static boolean isProductionSource(String path) {
    return path.contains("src/main/") && !path.endsWith(".md");
  }

  private static boolean matchesAny(String glob, ChangedFile file) {
    return file.paths().stream().anyMatch(path -> matches(glob, path));
  }

  private static java.util.Optional<String> firstMatch(Pattern pattern, List<String> lines) {
    return lines.stream()
        .filter(line -> pattern.matcher(line).find())
        .findFirst()
        .map(line -> abbreviate(line.strip()));
  }

  private static boolean matches(String glob, String path) {
    PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + glob);
    return matcher.matches(Path.of(path));
  }

  private static Risk max(Risk a, Risk b) {
    return a.compareTo(b) >= 0 ? a : b;
  }

  private static String abbreviate(String line) {
    return line.length() > 80 ? line.substring(0, 77) + "..." : line;
  }
}
