package example.guardrails.review;

import example.guardrails.review.Git.ChangedFile;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Risk classifier: which reviewers a change needs, and why. Deterministic: path globs on changed
 * files (both names of a renamed file) and regular expressions on the lines the change adds or
 * removes, both from guardrails.yaml. Removing a line is a change too: deleting an authorization
 * check is as risky as adding one. A large change, or any change to a critical path, is high risk
 * on its own, even when no trigger matches.
 */
final class ReviewPlan {
  enum Risk {
    NONE,
    LOW,
    MEDIUM,
    HIGH
  }

  /** The result: risk level, matched areas and, per required reviewer, the reasons. */
  record Plan(Risk risk, List<String> areas, Map<String, List<String>> reviewers) {}

  private final JsonNode review;

  ReviewPlan(JsonNode registry) {
    this.review = registry.at("/review");
  }

  Plan classify(List<ChangedFile> files) {
    Map<String, List<String>> areaReasons = new TreeMap<>();
    Risk risk = Risk.NONE;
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
        risk =
            max(
                risk,
                Risk.valueOf(trigger.get("level").asString().toUpperCase(java.util.Locale.ROOT)));
      }
    }
    int changedLines = files.stream().mapToInt(ChangedFile::changedLines).sum();
    List<String> escalation = new ArrayList<>();
    if (changedLines > review.get("large_change_lines").asInt()) {
      escalation.add(changedLines + " changed lines (large change)");
    }
    for (ChangedFile file : files) {
      for (JsonNode glob : review.path("critical_paths")) {
        if (matchesAny(glob.asString(), file)) {
          escalation.add(file.path() + " is a critical path");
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
    if (!escalation.isEmpty()) {
      risk = Risk.HIGH;
    }
    if (risk == Risk.HIGH) {
      List<String> list = reviewers.computeIfAbsent("test-reviewer", r -> new ArrayList<>());
      list.add(
          "high risk: "
              + String.join("; ", escalation.isEmpty() ? List.of("high-risk area") : escalation));
    }
    return new Plan(risk, List.copyOf(new TreeSet<>(areaReasons.keySet())), reviewers);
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
