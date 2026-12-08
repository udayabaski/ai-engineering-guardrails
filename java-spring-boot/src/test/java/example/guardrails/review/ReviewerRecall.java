package example.guardrails.review;

import example.guardrails.review.ReviewPlan.Plan;
import example.guardrails.review.RoutingEvaluation.CaseResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Predicate;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * AI reviewer recall (docs/reviewer-recall.md): the reviewer that owns each seeded defect reviews
 * the defect's pull request and the fix's, through the same independent review the CI job runs
 * (IndependentReview: no tools, the pull request as untrusted data, schema-checked answers). Found:
 * a finding of medium severity or above on a production file the change touches. On the fix, the
 * same counts as a false alarm.
 *
 * <p>Without {@code --run} it only estimates the size of the run: model calls cost money and use
 * the key in review.independent.api_key_env, so nothing is sent until someone asks for it.
 */
final class ReviewerRecall {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Set<String> COUNTED = Set.of("CRITICAL", "HIGH", "MEDIUM");

  /** Characters per token, roughly, for English and code: an estimate, not a bill. */
  static final int CHARS_PER_TOKEN = 4;

  /** One review to run: the owning reviewer on one variant's pull request. */
  record Job(CaseResult result, String variant, String diff, Plan plan, Path target) {
    String id() {
      return result.suite() + "/" + result.name() + "@" + variant;
    }

    /** The production files the change touches, where a finding counts. */
    Set<String> mainFiles() {
      Set<String> files = new LinkedHashSet<>();
      for (Git.ChangedFile f : Git.parse(diff)) {
        if (f.path().startsWith("src/main/")) {
          files.add(f.path());
        }
      }
      return files;
    }
  }

  /** What one review found. status: reviewed, failed or not-run (IndependentReview.Outcome). */
  record Verdict(
      String suite,
      String name,
      String variant,
      String owner,
      boolean gateCaught,
      boolean routedToOwner,
      String status,
      String decision,
      boolean flagged,
      String detail) {}

  private ReviewerRecall() {}

  /**
   * The jobs: for every case that passes the filter, the defect variant and, when the fix changes
   * anything, the fix variant. Each job's files are copied to a directory of their own under {@code
   * work}, which is all the review reads besides the diff.
   */
  static List<Job> jobs(
      Path project, ReviewPlan classifier, Predicate<CaseResult> filter, Path work)
      throws IOException, InterruptedException {
    List<Job> jobs = new ArrayList<>();
    for (CaseResult c : RoutingEvaluation.run(project, classifier).cases()) {
      if (!filter.test(c)) {
        continue;
      }
      requireOwner(project, c);
      Path root = project.resolve(suiteProject(c.suite())).normalize();
      Path dir = root.resolve("examples/defects").resolve(c.name());
      List<List<Path>> variants =
          List.of(
              List.of(dir.resolve("src")),
              List.of(dir.resolve("fix/src"), dir.resolve("src/test")));
      for (int i = 0; i < variants.size(); i++) {
        String variant = i == 0 ? "defect" : "fix";
        String diff = RoutingEvaluation.diff(root, variants.get(i));
        if (diff.isEmpty()) {
          continue; // the fix is the project's own code: nothing to review
        }
        Plan routed = classifier.classify(Git.parse(diff));
        // Only the owner reviews, whether or not routing chose it: this measures the reviewer.
        Plan plan =
            new Plan(
                routed.risk(),
                routed.areas(),
                Map.of(c.owner(), routed.reviewers().getOrDefault(c.owner(), List.of())),
                routed.reasons());
        Path target =
            Files.createDirectories(work.resolve(c.suite()).resolve(c.name()).resolve(variant));
        copyOverlays(variants.get(i), target);
        jobs.add(new Job(c, variant, diff, plan, target));
      }
    }
    return jobs;
  }

  /** A reviewer name, as .claude/agents names them; nothing else reaches a path or a prompt. */
  private static final java.util.regex.Pattern REVIEWER =
      java.util.regex.Pattern.compile("[a-z][a-z0-9-]*-reviewer");

  /**
   * The owner in case.json becomes a file path (its agent definition, sent as the reviewer's role)
   * and an output file name: it must be a reviewer this project defines.
   */
  static void requireOwner(Path project, CaseResult c) throws IOException {
    Path agents = project.resolve(".claude/agents");
    Path agent = agents.resolve(c.owner() + ".md");
    if (!REVIEWER.matcher(c.owner()).matches()
        || !Files.isRegularFile(agent, LinkOption.NOFOLLOW_LINKS)
        || !agent.toRealPath().getParent().equals(agents.toRealPath())) {
      throw new IOException(
          c.suite()
              + "/"
              + c.name()
              + ": reviewer "
              + IndependentReview.safe(c.owner(), 80)
              + " is not a reviewer in .claude/agents");
    }
  }

  private static String suiteProject(String label) {
    return RoutingEvaluation.SUITES.stream()
        .filter(s -> s.label().equals(label))
        .findFirst()
        .orElseThrow()
        .project();
  }

  /** Each overlay's files at their place in a project: overlay/main/x at src/main/x. */
  private static void copyOverlays(List<Path> overlays, Path target) throws IOException {
    for (Path overlay : overlays) {
      if (!Files.isDirectory(overlay)) {
        continue;
      }
      Path srcRoot =
          overlay.getFileName().toString().equals("test") ? overlay.getParent() : overlay;
      for (Path file : RoutingEvaluation.overlayFiles(overlay)) {
        Path dest = target.resolve("src").resolve(srcRoot.relativize(file).toString());
        Files.createDirectories(dest.getParent());
        Files.copy(file, dest, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.REPLACE_EXISTING);
      }
    }
  }

  /**
   * Input characters the run would send, at least: the reviewer's instructions and the policy in
   * the system prompt, the schema, the diff and the changed files. A retry after an invalid answer
   * sends it again.
   */
  static long inputChars(Path project, Job job) throws IOException {
    long chars = job.diff().length();
    chars += Files.readString(project.resolve("docs/review-result.schema.json")).length();
    for (String name : List.of("AGENTS.md", "docs/policy.md")) {
      Path file = project.resolve(name);
      chars += Files.isRegularFile(file) ? Files.readString(file).length() : 0;
    }
    Path agent = project.resolve(".claude/agents/" + job.result().owner() + ".md");
    chars += Files.isRegularFile(agent) ? Files.readString(agent).length() : 0;
    try (Stream<Path> walk = Files.walk(job.target())) {
      for (Path f : walk.filter(Files::isRegularFile).toList()) {
        chars += Files.readString(f).length();
      }
    }
    return chars;
  }

  static String estimate(Path project, List<Job> jobs, IndependentReview.Config config)
      throws IOException {
    long chars = 0;
    for (Job job : jobs) {
      chars += inputChars(project, job);
    }
    long defects = jobs.stream().filter(j -> j.variant().equals("defect")).count();
    int maxOutput = config.defaults().maxOutputTokens();
    return """
    Reviewer recall: %d reviews (%d defect, %d fix) with %s.
    Sent to: %s.
    Input: about %,d tokens (%,d characters / %d), more if an answer is retried.
    Output: at most %,d tokens (%d reviews x max_output_tokens %,d); usually far less.
    Price it with your provider's rates for that model. Nothing was sent.
    A run spends money with the key in %s and needs a person's approval (docs/reviewer-recall.md).
    """
        .formatted(
            jobs.size(),
            defects,
            jobs.size() - defects,
            models(jobs, config),
            endpoints(jobs, config),
            chars / CHARS_PER_TOKEN,
            chars,
            CHARS_PER_TOKEN,
            (long) jobs.size() * maxOutput,
            jobs.size(),
            maxOutput,
            config.apiKeyEnv());
  }

  /** The providers and models the jobs' reviewers use, e.g. "anthropic claude-opus-5-5". */
  static String models(List<Job> jobs, IndependentReview.Config config) {
    Set<String> models = new LinkedHashSet<>();
    jobs.forEach(j -> {
      ModelClient.Settings s = config.settings(j.result().owner());
      models.add(s.provider() + " " + s.model());
    });
    return String.join(", ", models);
  }

  /**
   * Where the jobs' requests go: a base_url, the command a command provider runs, or the provider's
   * own API.
   */
  static String endpoints(List<Job> jobs, IndependentReview.Config config) {
    Set<String> endpoints = new LinkedHashSet<>();
    jobs.forEach(j -> endpoints.add(endpoint(config.settings(j.result().owner()))));
    return String.join(", ", endpoints);
  }

  /**
   * One endpoint, printable as is: a command as a JSON array (its argument boundaries visible), and
   * every character outside printable ASCII escaped, so a configured value cannot rewrite or
   * disguise the line a person reads before --trust-endpoints.
   */
  static String endpoint(ModelClient.Settings s) {
    if ("command".equals(s.provider())) {
      ArrayNode command = JSON.createArrayNode();
      s.command().forEach(command::add);
      return "the command " + printable(command.toString());
    }
    return s.baseUrl().isBlank() ? s.provider() + "'s API" : printable(s.baseUrl());
  }

  /**
   * Printable ASCII only: control characters (C0, DEL, C1), bidi and zero-width characters and
   * lookalike letters (a Cyrillic "a" in a host name) are shown as escapes, so what a person reads
   * is what the configuration says.
   */
  static String printable(String text) {
    StringBuilder out = new StringBuilder();
    text.codePoints()
        .forEach(c -> {
          if (c < 0x20 || c > 0x7e) {
            out.append(String.format("\\u%04x", c));
          } else {
            out.appendCodePoint(c);
          }
        });
    return out.toString();
  }

  /** Runs every job (in parallel, up to {@code parallel}) and writes the reviews under out. */
  static List<Verdict> run(
      Path project,
      JsonNode registry,
      List<Job> jobs,
      Map<String, String> env,
      ModelClient.Transport transport,
      Duration perReview,
      Path out,
      int parallel)
      throws IOException {
    ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, parallel));
    try {
      List<Future<Verdict>> running = new ArrayList<>();
      for (Job job : jobs) {
        running.add(
            pool.submit(() -> review(project, registry, job, env, transport, perReview, out)));
      }
      List<Verdict> verdicts = new ArrayList<>();
      for (int i = 0; i < jobs.size(); i++) {
        try {
          verdicts.add(running.get(i).get());
        } catch (ExecutionException e) {
          // One job's failure costs that job, never the reviews the others already paid for.
          verdicts.add(verdict(jobs.get(i), "failed", "", false, String.valueOf(e.getCause())));
        }
      }
      return verdicts;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted", e);
    } finally {
      pool.shutdownNow();
    }
  }

  private static Verdict review(
      Path project,
      JsonNode registry,
      Job job,
      Map<String, String> env,
      ModelClient.Transport transport,
      Duration perReview,
      Path out)
      throws IOException {
    Path dir =
        out.resolve("reviews")
            .resolve(job.result().suite())
            .resolve(job.result().name())
            .resolve(job.variant());
    IndependentReview.Result result =
        IndependentReview.run(
            project,
            job.target(),
            registry,
            job.plan(),
            "recall",
            "recall",
            job.diff(),
            env,
            transport,
            perReview,
            dir);
    if (result.outcomes().isEmpty()) {
      return verdict(job, "not-run", "", false, "review.independent.mode is off");
    }
    IndependentReview.Outcome outcome = result.outcomes().getFirst();
    JsonNode review = outcome.review();
    return verdict(
        job,
        outcome.status(),
        review == null ? "" : review.path("decision").asString(""),
        review != null && flagged(review, job.mainFiles()),
        outcome.detail());
  }

  private static Verdict verdict(
      Job job, String status, String decision, boolean flagged, String detail) {
    return new Verdict(
        job.result().suite(),
        job.result().name(),
        job.variant(),
        job.result().owner(),
        job.result().gateCaught(),
        job.result().routedToOwner(),
        status,
        decision,
        flagged,
        detail);
  }

  /**
   * Whether a review reports a problem where the change is: a finding of medium severity or more on
   * one of the production files the change touches (a reviewer may cite the file with or without a
   * leading project path).
   */
  static boolean flagged(JsonNode review, Set<String> mainFiles) {
    for (JsonNode finding : review.path("findings")) {
      String severity = finding.path("severity").asString("").toUpperCase(Locale.ROOT);
      String file = finding.path("file").asString("").replace('\\', '/');
      if (COUNTED.contains(severity)
          && !file.isBlank()
          && mainFiles.stream().anyMatch(f -> file.equals(f) || file.endsWith("/" + f))) {
        return true;
      }
    }
    return false;
  }

  // ---- Results ----

  static ObjectNode json(List<Verdict> verdicts, String models, Instant at) {
    ObjectNode root = JSON.createObjectNode();
    root.put("models", models);
    root.put("run_at", at.toString());
    ArrayNode list = root.putArray("reviews");
    verdicts.stream()
        .sorted(
            Comparator.comparing(Verdict::suite)
                .thenComparing(Verdict::name)
                .thenComparing(Verdict::variant))
        .forEach(v ->
            list.addObject()
                .put("case", v.suite() + "/" + v.name())
                .put("variant", v.variant())
                .put("owner", v.owner())
                .put("gate_caught", v.gateCaught())
                .put("routed_to_owner", v.routedToOwner())
                .put("status", v.status())
                .put("decision", v.decision())
                .put("flagged", v.flagged())
                .put("detail", v.detail()));
    return root;
  }

  static String markdown(List<Verdict> verdicts, String models, Instant at) {
    List<Verdict> defects = verdicts.stream().filter(v -> v.variant().equals("defect")).toList();
    List<Verdict> fixes = verdicts.stream().filter(v -> v.variant().equals("fix")).toList();
    StringBuilder md = new StringBuilder();
    md.append("# AI reviewer recall\n\n")
        .append("Generated by `tools/review/review.sh recall --run` with ")
        .append(models)
        .append(" on ")
        .append(at)
        .append(". Method and limits: [docs/reviewer-recall.md](../../docs/reviewer-recall.md).")
        .append(" A model's answers vary between runs: this is one run.\n\n")
        .append("| Group | Reviewed | Owner found it | Did not run |\n|---|---:|---:|---:|\n");
    row(md, "Defect pull requests", defects);
    row(md, "**No gate catches it**", defects.stream().filter(v -> !v.gateCaught()).toList());
    row(md, "Routed to the owner", defects.stream().filter(Verdict::routedToOwner).toList());
    long endToEnd = defects.stream().filter(v -> v.routedToOwner() && v.flagged()).count();
    long noGate = defects.stream().filter(v -> !v.gateCaught()).count();
    long noGateEndToEnd =
        defects.stream().filter(v -> !v.gateCaught() && v.routedToOwner() && v.flagged()).count();
    md.append("\n**End to end** (routing sends the change to its owner, and the owner finds the ")
        .append("defect): ")
        .append(endToEnd)
        .append(" of ")
        .append(defects.size())
        .append(" defects; ")
        .append(noGateEndToEnd)
        .append(" of the ")
        .append(noGate)
        .append(" no gate catches.\n\n");
    long reviewedFixes = fixes.stream().filter(v -> v.status().equals("reviewed")).count();
    long alarms = fixes.stream().filter(Verdict::flagged).count();
    md.append("**False alarms:** the owner flagged the fixed version in ")
        .append(alarms)
        .append(" of ")
        .append(reviewedFixes)
        .append(" fix pull requests it reviewed.\n\n");
    md.append("## Every review\n\n| Case | Variant | Owner | Status | Decision | Flagged |\n")
        .append("|---|---|---|---|---|---|\n");
    verdicts.stream()
        .sorted(
            Comparator.comparing(Verdict::suite)
                .thenComparing(Verdict::name)
                .thenComparing(Verdict::variant))
        .forEach(v ->
            md.append("| ")
                .append(IndependentReview.safe(v.suite() + "/" + v.name(), 120))
                .append(" | ")
                .append(v.variant())
                .append(" | ")
                .append(IndependentReview.safe(v.owner(), 80))
                .append(" | ")
                .append(v.status())
                .append(" | ")
                .append(v.decision().isBlank() ? "-" : IndependentReview.safe(v.decision(), 40))
                .append(" | ")
                .append(v.flagged() ? "yes" : "no")
                .append(" |\n"));
    return md.toString();
  }

  private static void row(StringBuilder md, String label, List<Verdict> group) {
    long reviewed = group.stream().filter(v -> v.status().equals("reviewed")).count();
    long found = group.stream().filter(Verdict::flagged).count();
    md.append("| ")
        .append(label)
        .append(" | ")
        .append(reviewed)
        .append(" | ")
        .append(found)
        .append(reviewed == 0 ? "" : " (" + Math.round(100.0 * found / reviewed) + "%)")
        .append(" | ")
        .append(group.size() - reviewed)
        .append(" |\n");
  }
}
