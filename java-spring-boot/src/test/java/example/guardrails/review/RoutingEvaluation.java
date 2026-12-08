package example.guardrails.review;

import example.guardrails.review.ReviewPlan.Plan;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Routing evaluation (docs/routing-evaluation.md): every seeded defect, opened as a pull request,
 * through the risk classifier. Does the change reach the reviewer that owns the defect, and at
 * which tier? The fix variant and the clean controls show whether the route reacts to the defect or
 * only to where the code lives.
 *
 * <p>Each variant's pull request is the project's source plus the case's files: the defect variant
 * adds or changes {@code src/} of the case, the fix variant {@code fix/src/} plus the case's test,
 * a control its {@code src/}. Order-service cases are classified as a project generated from this
 * template would classify them: with this project's guardrails.yaml, paths relative to the service.
 */
final class RoutingEvaluation {
  /** Layers that run without a reviewer; a failing case test needs one to ask for it. */
  static final List<String> GATES =
      List.of("compile", "pmd", "spotbugs", "archunit", "repo-tests", "gitleaks");

  private static final Set<String> TEST_LAYERS = Set.of("archunit", "repo-tests");
  private static final Set<String> MARKERS = Set.of("not reached", "not run", "not applicable");
  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** Where seeded-defect cases live, relative to this project, and their label in the results. */
  record Suite(String label, String project) {}

  static final List<Suite> SUITES =
      List.of(new Suite("starter", "."), new Suite("order-service", "reference/order-service"));

  /** The classifier's answer for one pull request. */
  record Route(String tier, List<String> reviewers) {
    static Route of(Plan plan) {
      return new Route(
          plan.risk().name().toLowerCase(Locale.ROOT), List.copyOf(plan.reviewers().keySet()));
    }

    boolean reviewed() {
      return !reviewers.isEmpty();
    }
  }

  /** One seeded defect: who owns it, whether a gate catches it, and both variants' routes. */
  record CaseResult(
      String name,
      String suite,
      String split,
      String category,
      String owner,
      boolean gateCaught,
      Route defect,
      Route fix) {
    boolean routedToOwner() {
      return defect.reviewers().contains(owner);
    }
  }

  /** A clean control: correct code that resembles a defect. */
  record ControlResult(String name, String suite, Route route) {}

  record Results(List<CaseResult> cases, List<ControlResult> controls) {}

  private RoutingEvaluation() {}

  /** Runs every case and control of every suite under {@code project} through the classifier. */
  static Results run(Path project, ReviewPlan classifier) throws IOException, InterruptedException {
    List<CaseResult> cases = new ArrayList<>();
    List<ControlResult> controls = new ArrayList<>();
    for (Suite suite : SUITES) {
      Path root = project.resolve(suite.project()).normalize();
      Path defects = root.resolve("examples/defects");
      // The suite and its cases are reached without links, from the project down.
      requireInside(project, defects);
      Path detectionFile = defects.resolve("results.json");
      if (!Files.isRegularFile(detectionFile)) {
        throw new IOException(
            suite.label()
                + " has no "
                + project.relativize(detectionFile)
                + "; run detect_defects.py");
      }
      JsonNode detection = JSON.readTree(Files.readString(detectionFile));
      for (Path dir : caseDirs(defects)) {
        JsonNode meta = JSON.readTree(Files.readString(dir.resolve("case.json")));
        String name = dir.getFileName().toString();
        JsonNode recorded = detection.path("cases").path(name);
        if (recorded.isMissingNode()) {
          throw new IOException(
              suite.label() + "/" + name + " has no detection results; run detect_defects.py");
        }
        requireSource(suite, dir, "src");
        requireSource(suite, dir, "fix/src");
        for (String overlay : List.of("src", "fix/src", "src/test")) {
          requireInside(dir, dir.resolve(overlay));
        }
        List<Path> fix = new ArrayList<>(List.of(dir.resolve("fix/src")));
        fix.add(dir.resolve("src/test"));
        cases.add(
            new CaseResult(
                name,
                suite.label(),
                split(suite.label(), name),
                meta.path("category").asString(""),
                meta.path("reviewer").asString(""),
                gateCaught(meta, recorded.path("defect")),
                route(classifier, root, List.of(dir.resolve("src"))),
                route(classifier, root, fix)));
      }
      Path controlsDir = root.resolve("examples/controls");
      if (Files.isDirectory(controlsDir)) {
        for (Path dir : caseDirs(controlsDir)) {
          requireSource(suite, dir, "src");
          requireInside(dir, dir.resolve("src"));
          controls.add(
              new ControlResult(
                  dir.getFileName().toString(),
                  suite.label(),
                  route(classifier, root, List.of(dir.resolve("src")))));
        }
      }
    }
    return new Results(cases, controls);
  }

  /** A case without its source would be classified as an empty pull request: refuse it. */
  private static void requireSource(Suite suite, Path dir, String source) throws IOException {
    if (!Files.isDirectory(dir.resolve(source))) {
      throw new IOException(
          suite.label() + "/" + dir.getFileName() + " has no " + source + "/ directory");
    }
  }

  private static List<Path> caseDirs(Path dir) throws IOException {
    List<Path> dirs;
    try (Stream<Path> entries = Files.list(dir)) {
      dirs = entries.filter(p -> Files.isRegularFile(p.resolve("case.json"))).sorted().toList();
    }
    for (Path d : dirs) {
      if (Files.isSymbolicLink(d)) {
        throw new IOException(d + " is a symbolic link: a case must be a directory of its own");
      }
    }
    return dirs;
  }

  /**
   * Refuses a path reached through a link anywhere below {@code dir}: an overlay below its case
   * directory ({@code fix} as a link to another directory with a {@code src}), a base file below
   * its project. Either would bring in files from elsewhere.
   */
  static void requireInside(Path caseDir, Path overlay) throws IOException {
    Path current = caseDir;
    for (Path name : caseDir.relativize(overlay)) {
      current = current.resolve(name);
      if (Files.isSymbolicLink(current)) {
        throw new IOException(current + " is a symbolic link; case files must be regular files");
      }
    }
  }

  /**
   * The files of an overlay. Links are refused: a case's files are what the evaluation shows a
   * reviewer (and the recall run sends to a model), so they may not point anywhere else.
   */
  static List<Path> overlayFiles(Path overlay) throws IOException {
    Path root = overlay.toRealPath();
    List<Path> files = new ArrayList<>();
    try (Stream<Path> walk = Files.walk(overlay)) {
      for (Path p : walk.sorted().toList()) {
        if (Files.isSymbolicLink(p)) {
          throw new IOException(p + " is a symbolic link; case files must be regular files");
        }
        if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
          if (!p.toRealPath().startsWith(root)) {
            throw new IOException(p + " is outside " + overlay);
          }
          files.add(p);
        }
      }
    }
    return files;
  }

  /**
   * Half the cases tune the classifier's rules and half only measure them, decided by a hash of the
   * name: nobody picks which cases are held out, and adding a case never moves another one.
   */
  static String split(String suite, String name) {
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256")
              .digest((suite + "/" + name).getBytes(StandardCharsets.UTF_8));
      return (hash[0] & 1) == 0 ? "tune" : "holdout";
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by the Java platform", e);
    }
  }

  /**
   * Whether a deterministic gate identifies the defect, from the recorded detection results: a
   * failing gate test always does, a static finding only when case.json lists it as on target
   * (scripts/detect_defects.py caught_by).
   */
  static boolean gateCaught(JsonNode meta, JsonNode defect) {
    Set<String> onTarget = new java.util.HashSet<>();
    meta.path("on_target").forEach(n -> onTarget.add(n.asString()));
    for (String layer : GATES) {
      for (JsonNode finding : defect.path(layer)) {
        String text = finding.asString();
        if (MARKERS.contains(text)) {
          continue;
        }
        String rule = text.split(" \\(", 2)[0];
        if (TEST_LAYERS.contains(layer) || onTarget.contains(layer + ":" + rule)) {
          return true;
        }
      }
    }
    return false;
  }

  /** The route of a pull request that adds the files under each overlay to the project. */
  static Route route(ReviewPlan classifier, Path project, List<Path> overlays)
      throws IOException, InterruptedException {
    return Route.of(classifier.classify(Git.parse(diff(project, overlays))));
  }

  /**
   * The unified diff, with paths relative to the project, of a pull request that copies each
   * overlay's files over the project ({@code overlay/main/x} replaces {@code src/main/x}).
   */
  static String diff(Path project, List<Path> overlays) throws IOException, InterruptedException {
    StringBuilder out = new StringBuilder();
    for (Path overlay : overlays) {
      if (!Files.isDirectory(overlay)) {
        continue;
      }
      // fix/src and src are both rooted at a project's src/; src/test of a case is at src/test.
      Path srcRoot =
          overlay.getFileName().toString().equals("test") ? overlay.getParent() : overlay;
      for (Path file : overlayFiles(overlay)) {
        String rel = "src/" + srcRoot.relativize(file).toString().replace('\\', '/');
        Path base = project.resolve(rel);
        // The project's own file, reached without links: a linked directory in the project would
        // otherwise put a file from outside it into the diff (and the recall run sends the diff).
        requireInside(project, base);
        boolean exists = Files.isRegularFile(base, LinkOption.NOFOLLOW_LINKS);
        out.append(fileDiff(rel, exists ? base : null, file));
      }
    }
    return out.toString();
  }

  private static String fileDiff(String rel, Path base, Path file)
      throws IOException, InterruptedException {
    List<String> command =
        List.of(
            "git",
            "diff",
            "--no-index",
            "--no-color",
            "--no-ext-diff",
            "--text",
            "--",
            base == null ? "/dev/null" : base.toAbsolutePath().toString(),
            file.toAbsolutePath().toString());
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    // Reading to the end waits for git to exit; local files, no network, so no timeout.
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    // git diff --no-index exits 1 when the files differ, 0 when they are the same.
    if (process.waitFor() > 1) {
      throw new IOException("git diff --no-index failed for " + rel + ": " + output.strip());
    }
    if (!output.contains("\n@@ ")) {
      // No content change (identical, or only the file mode differs): not part of the change.
      return "";
    }
    StringBuilder out = new StringBuilder("diff --git a/" + rel + " b/" + rel + "\n");
    boolean inHunk = false;
    for (String line : output.split("\n", -1)) {
      if (!inHunk && line.startsWith("@@")) {
        inHunk = true;
      }
      if (inHunk) {
        out.append(line).append('\n');
      } else if (line.startsWith("--- ")) {
        out.append(base == null ? "--- /dev/null" : "--- a/" + rel).append('\n');
      } else if (line.startsWith("+++ ")) {
        out.append("+++ b/").append(rel).append('\n');
      }
    }
    return out.toString().replaceAll("\n+$", "\n");
  }

  // ---- Results: JSON (checked for drift) and Markdown (published) ----

  static ObjectNode json(Results results) {
    ObjectNode root = JSON.createObjectNode();
    ObjectNode cases = root.putObject("cases");
    for (CaseResult c : results.cases()) {
      ObjectNode n = cases.putObject(c.suite() + "/" + c.name());
      n.put("split", c.split());
      n.put("category", c.category());
      n.put("owner", c.owner());
      n.put("gate_caught", c.gateCaught());
      n.put("routed_to_owner", c.routedToOwner());
      route(n.putObject("defect"), c.defect());
      route(n.putObject("fix"), c.fix());
    }
    ObjectNode controls = root.putObject("controls");
    for (ControlResult c : results.controls()) {
      route(controls.putObject(c.suite() + "/" + c.name()), c.route());
    }
    return root;
  }

  private static void route(ObjectNode node, Route route) {
    node.put("tier", route.tier());
    route.reviewers().forEach(node.putArray("reviewers")::add);
  }

  /** Counts for one group of cases. */
  record Summary(
      int cases, int routed, int reviewed, int reviewerCalls, Map<String, Integer> tiers) {
    static Summary of(List<CaseResult> cases) {
      Map<String, Integer> tiers = new TreeMap<>(RoutingEvaluation::tierOrder);
      for (ReviewPlan.Risk risk : ReviewPlan.Risk.values()) {
        tiers.put(risk.name().toLowerCase(Locale.ROOT), 0);
      }
      int routed = 0;
      int reviewed = 0;
      int calls = 0;
      for (CaseResult c : cases) {
        tiers.merge(c.defect().tier(), 1, Integer::sum);
        routed += c.routedToOwner() ? 1 : 0;
        reviewed += c.defect().reviewed() ? 1 : 0;
        calls += c.defect().reviewers().size();
      }
      return new Summary(cases.size(), routed, reviewed, calls, tiers);
    }
  }

  private static int tierOrder(String a, String b) {
    return ReviewPlan.Risk.parse(a).compareTo(ReviewPlan.Risk.parse(b));
  }

  static String markdown(Results results, int reviewerCount) {
    List<CaseResult> all = results.cases();
    Map<String, Predicate<CaseResult>> groups = new LinkedHashMap<>();
    groups.put("All cases", c -> true);
    groups.put("Tune split", c -> c.split().equals("tune"));
    groups.put("Held-out split", c -> c.split().equals("holdout"));
    groups.put("**No gate catches it**", c -> !c.gateCaught());
    groups.put("No gate catches it, held out", c -> !c.gateCaught() && c.split().equals("holdout"));
    StringBuilder md = new StringBuilder();
    md.append("# Routing evaluation\n\n")
        .append("Generated by `tools/review/review.sh route-eval --write`; do not edit. ")
        .append(
            "Method and limits: [docs/routing-evaluation.md](../../docs/routing-evaluation.md).")
        .append("\n\nEach seeded defect is opened as a pull request and classified by the risk ")
        .append("classifier (`guardrails.yaml` `review`). **Routed to owner**: the reviewer that ")
        .append("owns the defect (`case.json` `reviewer`) is among the reviewers the change ")
        .append("requires. **Any AI reviewer**: at least one reviewer is required; otherwise the ")
        .append(
            "change gets only the gates and the human approvals of its tier. **No gate catches ")
        .append("it**: no deterministic layer identified the defect in ")
        .append("the detection results ([starter](RESULTS.md), [order service]")
        .append("(../../reference/order-service/examples/defects/RESULTS.md)); for these, ")
        .append("routing is what stands between the defect ")
        .append("and a merge.\n\n");
    md.append("| Group | Cases | Routed to owner | Any AI reviewer |");
    Summary header = Summary.of(all);
    header.tiers().keySet().forEach(t -> md.append(' ').append(t.replace('_', ' ')).append(" |"));
    md.append("\n|---|---:|---:|---:|");
    header.tiers().keySet().forEach(t -> md.append("---:|"));
    md.append('\n');
    groups.forEach((label, filter) -> {
      Summary s = Summary.of(all.stream().filter(filter).toList());
      md.append("| ")
          .append(label)
          .append(" | ")
          .append(s.cases())
          .append(" | ")
          .append(ratio(s.routed(), s.cases()))
          .append(" | ")
          .append(ratio(s.reviewed(), s.cases()))
          .append(" |");
      s.tiers().values().forEach(n -> md.append(' ').append(n).append(" |"));
      md.append('\n');
    });
    long sameTier = all.stream().filter(c -> c.fix().tier().equals(c.defect().tier())).count();
    md.append("\n**Defect or fix:** the fixed version of the same change gets the same tier in ")
        .append(sameTier)
        .append(" of ")
        .append(all.size())
        .append(
            " cases: the route follows where the code lives and which APIs it uses, not whether the code is wrong.\n\n")
        .append("**Reviewer calls:** the defect pull requests ask for ")
        .append(header.reviewerCalls())
        .append(" reviews in all, against ")
        .append(reviewerCount * all.size())
        .append(" if every one of the ")
        .append(reviewerCount)
        .append(" reviewers reviewed every pull request.\n\n");
    md.append("## Clean controls\n\n| Control | Tier | Reviewers |\n|---|---|---|\n");
    for (ControlResult c : results.controls()) {
      md.append("| ")
          .append(c.suite())
          .append('/')
          .append(c.name())
          .append(" | ")
          .append(c.route().tier())
          .append(" | ")
          .append(reviewers(c.route()))
          .append(" |\n");
    }
    md.append("\n## Every case\n\n")
        .append("| Case | Split | Owner | Gate catches it | Defect tier | Reviewers required | ")
        .append("Routed to owner | Fix tier |\n|---|---|---|---|---|---|---|---|\n");
    for (CaseResult c : all) {
      md.append("| ")
          .append(c.suite())
          .append('/')
          .append(c.name())
          .append(" | ")
          .append(c.split())
          .append(" | ")
          .append(c.owner())
          .append(" | ")
          .append(c.gateCaught() ? "yes" : "**no**")
          .append(" | ")
          .append(c.defect().tier())
          .append(" | ")
          .append(reviewers(c.defect()))
          .append(" | ")
          .append(c.routedToOwner() ? "yes" : "**no**")
          .append(" | ")
          .append(c.fix().tier())
          .append(" |\n");
    }
    return md.toString();
  }

  private static String reviewers(Route route) {
    return route.reviewed() ? String.join(", ", route.reviewers()) : "none";
  }

  private static String ratio(int part, int whole) {
    return whole == 0 ? "0" : part + " (" + Math.round(100.0 * part / whole) + "%)";
  }
}
