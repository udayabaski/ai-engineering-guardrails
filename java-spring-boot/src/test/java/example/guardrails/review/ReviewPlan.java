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

  /**
   * The trigger keys this harness reads. A project's registry can be newer than the harness that
   * reads it (a project pins the platform workflows at a commit, and its own guardrails.yaml moves
   * on): a key the harness does not know would be ignored silently, routing fewer reviewers than
   * the policy asks for, so it is refused instead.
   */
  static final java.util.Set<String> TRIGGER_KEYS =
      java.util.Set.of("area", "level", "paths", "repository_paths", "content");

  private final JsonNode review;
  private final List<String> protectedGlobs = new ArrayList<>();

  ReviewPlan(JsonNode registry) {
    this.review = registry.at("/review");
    int index = 0;
    for (JsonNode trigger : review.path("triggers")) {
      for (var key : trigger.properties()) {
        if (!TRIGGER_KEYS.contains(key.getKey())) {
          throw new IllegalArgumentException(
              "guardrails.yaml: review.triggers["
                  + index
                  + "] ("
                  + trigger.path("area").asString("?")
                  + ") has the key "
                  + key.getKey()
                  + ", which this review harness does not know; move the pinned guardrails"
                  + " commit to one that has it, or remove the key");
        }
      }
      index++;
    }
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

  /**
   * Whether a file outside this project, by its path from the repository root, is one of the gates:
   * the repository root plays the part a generated project's root does, so its {@code
   * .github/workflows/}, rulesets and CODEOWNERS (and, in the framework, {@code scripts/}) are
   * protected like the project's own.
   */
  boolean isGate(String pathFromRoot) {
    return protectedGlobs.stream().anyMatch(glob -> matches(glob, pathFromRoot));
  }

  /**
   * The tier, areas and reviewers of a change. Paths starting with {@code ../} are outside this
   * project (a monorepo): a gate there makes the change critical, and any other file keeps it from
   * being very low. Such a file selects an area only through a trigger's {@code repository_paths},
   * matched by its path from the repository root (the root's CI); the other triggers describe this
   * project's own code. A file renamed across the boundary is judged by each name on its side: its
   * inside name selects areas, and its outside name can be a gate or match repository_paths.
   */
  Plan classify(List<ChangedFile> files) {
    List<ChangedFile> inside =
        files.stream().map(ReviewPlan::insideView).flatMap(java.util.Optional::stream).toList();
    Map<String, List<String>> areaReasons = new TreeMap<>();
    List<String> tierReasons = new ArrayList<>();
    Risk risk;
    if (files.isEmpty()) {
      // Nothing changed, as far as the diff shows, but review records. Fail safe: a human looks.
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
      for (ChangedFile file : inside) {
        for (JsonNode glob : trigger.path("paths")) {
          if (matchesAny(glob.asString(), file)) {
            reasons.add(file.path() + " matches " + glob.asString());
          }
        }
      }
      // A file outside this project selects an area only through repository_paths, by its path
      // from the repository root (a monorepo's root CI is this project's CI too).
      for (ChangedFile file : files) {
        for (JsonNode glob : trigger.path("repository_paths")) {
          if (file.paths().stream()
              .filter(ReviewPlan::isOutside)
              .anyMatch(p -> matches(glob.asString(), fromRoot(p)))) {
            reasons.add(file.path() + " matches " + glob.asString() + " from the repository root");
          }
        }
      }
      for (ChangedFile file : inside) {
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
    int changedLines = inside.stream().mapToInt(ChangedFile::changedLines).sum();
    List<String> escalation = new ArrayList<>();
    if (changedLines > review.get("large_change_lines").asInt()) {
      escalation.add(changedLines + " changed lines (large change)");
    }
    for (ChangedFile file : inside) {
      for (JsonNode glob : review.path("high_risk_paths")) {
        if (matchesAny(glob.asString(), file)) {
          escalation.add(file.path() + " is a high-risk path");
        }
      }
    }
    List<String> protectedChanges = new ArrayList<>();
    for (ChangedFile file : files) {
      for (String glob : protectedGlobs) {
        if (file.paths().stream().anyMatch(p -> matches(glob, isOutside(p) ? fromRoot(p) : p))) {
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
          // Outside the project nothing is very low: another project's Markdown can be its agent
          // instructions (AGENTS.md, CLAUDE.md), which this registry does not know as gates.
          if (isOutside(path) || path.contains("src/main/")) {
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

  /** A path outside this project: it climbs out of it. */
  private static boolean isOutside(String path) {
    return path.startsWith("../");
  }

  /**
   * The file as this project's triggers see it: by its names inside the project only (a file
   * renamed across the boundary keeps its inside name), or nothing when both names are outside.
   */
  private static java.util.Optional<ChangedFile> insideView(ChangedFile file) {
    boolean now = !isOutside(file.path());
    boolean before = !isOutside(file.previousPath());
    if (now && before) {
      return java.util.Optional.of(file);
    }
    if (!now && !before) {
      return java.util.Optional.empty();
    }
    String name = now ? file.path() : file.previousPath();
    return java.util.Optional.of(
        new ChangedFile(name, name, file.addedLines(), file.removedLines(), file.changedLines()));
  }

  /**
   * An outside path from the repository root. Git never names a file with a ".." component, so the
   * leading ones are exactly the climb from the project to the root.
   */
  private static String fromRoot(String path) {
    String p = path;
    while (p.startsWith("../")) {
      p = p.substring(3);
    }
    return p;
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
