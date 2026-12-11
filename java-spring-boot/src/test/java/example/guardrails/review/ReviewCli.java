package example.guardrails.review;

import example.guardrails.SchemaValidator;
import example.guardrails.review.ReviewGate.Decision;
import example.guardrails.review.ReviewPlan.Plan;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Command line for the review harness (run through tools/review/review.sh):
 *
 * <pre>
 *   plan   [--base REF] [--suggest TIER]   the risk tier, its route, which reviewers, and why
 *   record --reviewer NAME [--base REF]    validate a reviewer's JSON (stdin) and bind it to the diff
 *   evidence --out DIR [--base REF]        run the cited tests, leave their reports in DIR (CI: own job)
 *   gate   [--evidence-dir DIR] [--base REF]
 *                                          fail unless every required review is present, current and
 *                                          clean; reads the reports in DIR, or runs the tests itself
 *   policy [--base REF] [--suggest TIER] [--project DIR]   the tier's route (approvals, maintainer, design proposal)
 *                                          checked against the pull request's reviews
 *   capacity --input FILE --out DIR [--state FILE] [--prefix DIR/] [--now ISO-8601]
 *                                          agent capacity controller: signals, state, admission
 *   ai-review --out DIR [--project DIR] [--base REF]
 *                                          independent AI review: the required reviewers run against
 *                                          the configured model; with --project, the pull request's
 *                                          project is reviewed with this project's (the base
 *                                          commit's) reviewers, registry and policy
 * </pre>
 *
 * {@code --suggest} passes a tier suggested from outside the classifier (for example by a model).
 * It can only raise the tier.
 */
public final class ReviewCli {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private ReviewCli() {}

  /**
   * What the gate takes from its surroundings, so a test can supply it: how cited tests run, the
   * pull request's approval comments (JSON lines) and author, the time all evidence runs share, and
   * where a local gate run (no --evidence-dir) keeps their reports and logs; and for the risk
   * policy, the pull request's reviews (JSON lines), its description and its head commit (blank:
   * HEAD).
   */
  record Env(
      TestEvidence.Runner runner,
      String approvalComments,
      String pullRequestAuthor,
      Duration evidenceBudget,
      Path localEvidence,
      String riskReviews,
      String riskDescription,
      String riskHead,
      Map<String, String> variables,
      ModelClient.Transport transport) {

    Env(
        TestEvidence.Runner runner,
        String approvalComments,
        String pullRequestAuthor,
        Duration evidenceBudget,
        Path localEvidence,
        String riskReviews,
        String riskDescription,
        String riskHead) {
      this(
          runner,
          approvalComments,
          pullRequestAuthor,
          evidenceBudget,
          localEvidence,
          riskReviews,
          riskDescription,
          riskHead,
          Map.of(),
          ModelClient.http());
    }

    Env(
        TestEvidence.Runner runner,
        String approvalComments,
        String pullRequestAuthor,
        Duration evidenceBudget,
        Path localEvidence) {
      this(runner, approvalComments, pullRequestAuthor, evidenceBudget, localEvidence, "", "", "");
    }

    /**
     * The workflow's environment: REVIEW_APPROVALS names the comments file, REVIEW_PR_AUTHOR the
     * pull request author, REVIEW_EVIDENCE_MINUTES the evidence budget (default 20, below the job's
     * 30-minute limit so the gate always reports); RISK_REVIEWS and RISK_PR_BODY name the reviews
     * and description files, RISK_HEAD_SHA the head commit.
     */
    static Env fromSystem(Path project) throws IOException {
      String file = System.getenv("REVIEW_APPROVALS");
      String minutes = System.getenv("REVIEW_EVIDENCE_MINUTES");
      String author = System.getenv("REVIEW_PR_AUTHOR");
      return new Env(
          TestEvidence.maven(),
          file == null || file.isBlank() ? "" : Files.readString(Path.of(file)),
          author == null ? "" : author,
          Duration.ofMinutes(minutes == null || minutes.isBlank() ? 20 : Long.parseLong(minutes)),
          project.resolve("target/review-evidence"),
          readEnvFile("RISK_REVIEWS"),
          readEnvFile("RISK_PR_BODY"),
          Objects.requireNonNullElse(System.getenv("RISK_HEAD_SHA"), ""),
          System.getenv(),
          ModelClient.http());
    }
  }

  public static void main(String[] args) throws Exception {
    Path project = Path.of("").toAbsolutePath();
    System.exit(run(project, args, System.in, Env.fromSystem(project)));
  }

  static int run(Path project, String[] args, java.io.InputStream stdin, Env env) throws Exception {
    String command = args.length > 0 ? args[0] : "plan";
    if ("capacity".equals(command)) {
      // No diff of its own: it classifies the pull requests named in its input.
      return capacity(project, args, env);
    }
    if ("route-eval".equals(command)) {
      // No diff of its own: it classifies the seeded-defect cases as pull requests.
      return routeEval(project, args);
    }
    if ("recall".equals(command)) {
      // No diff of its own: the owning reviewer reviews each seeded defect and its fix.
      return recall(project, args, env);
    }
    String base = option(args, "--base", "origin/main");
    Path target =
        Path.of(option(args, "--project", project.toString())).toAbsolutePath().normalize();
    if (!target.equals(project)
        && !"ai-review".equals(command)
        && !"pr-status".equals(command)
        && !"policy".equals(command)) {
      System.err.println("--project is only for ai-review, pr-status and policy");
      return 2;
    }
    // Registry from this project; with --project, the diff (and for policy, the design proposal)
    // from the pull request's.
    Git git = new Git(target);
    JsonNode registry = registry(project);
    String mergeBase = git.mergeBase(base);
    ReviewPlan classifier = new ReviewPlan(registry);
    // In a monorepo, the repository's own gates (its .github/workflows/, ...) are reviewed with the
    // project's change; every other file outside the project counts for the tier by name.
    String diff = git.diff(mergeBase, classifier::isGate);
    Plan plan = classifier.classify(Git.withOutside(Git.parse(diff), git.outside(mergeBase)));
    String suggested = option(args, "--suggest", "");
    if (!suggested.isBlank()) {
      ReviewPlan.Risk tier;
      try {
        tier = ReviewPlan.Risk.parse(suggested);
      } catch (IllegalArgumentException e) {
        System.err.println(
            "--suggest must be one of very_low, low, medium, high, critical; got " + suggested);
        return 2;
      }
      plan = ReviewPlan.raise(plan, tier);
    }
    return switch (command) {
      case "plan" -> printPlan(plan, new RiskPolicy(registry).route(plan));
      case "policy" -> policy(target, git, registry, plan, env);
      case "record" -> record(project, git, option(args, "--reviewer", ""), mergeBase, diff, stdin);
      case "evidence" -> {
        String out = option(args, "--out", "");
        if (out.isBlank()) {
          System.err.println("usage: review.sh evidence --out DIR [--base REF]");
          yield 2;
        }
        yield evidence(project, plan, diff, env, Path.of(out));
      }
      case "ai-review" -> {
        String out = option(args, "--out", "");
        if (out.isBlank()) {
          System.err.println("usage: review.sh ai-review --out DIR [--project DIR] [--base REF]");
          yield 2;
        }
        yield aiReview(
            project, target, registry, plan, git.head(), mergeBase, diff, env, Path.of(out));
      }
      case "pr-status" -> {
        String out = option(args, "--out", "");
        if (out.isBlank()) {
          System.err.println("usage: review.sh pr-status --out DIR [--project DIR] [--base REF]");
          yield 2;
        }
        yield prStatus(plan, new RiskPolicy(registry).route(plan), Path.of(out));
      }
      case "gate" -> {
        String dir = option(args, "--evidence-dir", "");
        yield gate(
            project,
            git,
            mergeBase,
            registry,
            plan,
            diff,
            env,
            dir.isEmpty() ? null : Path.of(dir));
      }
      default -> {
        System.err.println(
            "usage: review.sh plan|record --reviewer NAME|evidence --out DIR"
                + "|gate [--evidence-dir DIR]|policy [--base REF] [--suggest TIER] [--project DIR]"
                + "|ai-review --out DIR [--project DIR]|pr-status --out DIR [--project DIR]");
        yield 2;
      }
    };
  }

  /**
   * The tier as the pull request shows it: {@code label} (risk:high) and {@code comment.md} in
   * {@code out}, for the workflow to apply. In CI this is the base commit's harness and registry
   * classifying the pull request's project (--project), so a pull request cannot pick its own
   * label.
   */
  private static int prStatus(Plan plan, RiskPolicy.Route route, Path out) throws IOException {
    Files.createDirectories(out);
    Files.writeString(out.resolve("label"), PullRequestStatus.label(plan.risk()) + "\n");
    Files.writeString(out.resolve("comment.md"), PullRequestStatus.comment(plan, route));
    System.out.println(PullRequestStatus.label(plan.risk()));
    return 0;
  }

  private static int printPlan(Plan plan, RiskPolicy.Route route) {
    System.out.println(
        "Risk: "
            + plan.risk()
            + (plan.areas().isEmpty() ? "" : " (" + String.join(", ", plan.areas()) + ")"));
    plan.reasons().forEach(r -> System.out.println("  because " + r));
    System.out.println(
        "Route: "
            + route.approvals()
            + " human approval(s)"
            + (route.maintainer() ? ", one by a maintainer" : "")
            + (route.designProposal() ? ", design proposal" : "")
            + (route.autoMerge() ? ", eligible for auto-merge" : ""));
    if (plan.reviewers().isEmpty()) {
      System.out.println("No reviewer required.");
    }
    plan.reviewers()
        .forEach((reviewer, reasons) -> {
          System.out.println("- " + reviewer);
          reasons.stream().distinct().limit(5).forEach(r -> System.out.println("    " + r));
        });
    return 0;
  }

  private static int record(
      Path project,
      Git git,
      String reviewer,
      String mergeBase,
      String diff,
      java.io.InputStream stdin)
      throws Exception {
    String uncommitted = git.uncommitted();
    if (!uncommitted.isEmpty()) {
      System.err.println(
          "Commit the change before recording a review; uncommitted:\n" + uncommitted);
      return 2;
    }
    JsonNode result = JSON.readTree(new String(stdin.readAllBytes(), StandardCharsets.UTF_8));
    JsonNode schema =
        JSON.readTree(Files.readString(project.resolve("docs/review-result.schema.json")));
    if (result instanceof ObjectNode object) {
      object.remove("binding"); // the binding is computed here, never taken from the reviewer
    }
    List<String> errors = SchemaValidator.validate(schema, result);
    if (!result.path("reviewer").asString("").equals(reviewer)) {
      errors.add("$.reviewer must be " + reviewer);
    }
    if (!errors.isEmpty()) {
      System.err.println("Invalid review:\n  " + String.join("\n  ", errors));
      return 1;
    }
    ObjectNode binding = ((ObjectNode) result).putObject("binding");
    binding.put("commit", git.head());
    binding.put("base", mergeBase);
    binding.put("diff_fingerprint", Git.fingerprint(diff));
    binding.put("recorded_at", Instant.now().toString());
    Path out = project.resolve(Git.REVIEWS_DIR).resolve(reviewer + ".json");
    Files.createDirectories(out.getParent());
    Files.writeString(out, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
    System.out.println(
        "Recorded " + project.relativize(out) + " for commit " + binding.get("commit").asString());
    return 0;
  }

  /**
   * Runs the tests the current, required reviews cite as passed evidence and leaves their reports
   * in {@code out}, for the gate to read in another job. Always exits 0: a test that fails or does
   * not run is the gate's to judge.
   */
  private static int evidence(Path project, Plan plan, String diff, Env env, Path out)
      throws IOException {
    List<String> cited = cited(plan, reviews(project), Git.fingerprint(diff));
    new TestEvidence(project, env.runner(), env.evidenceBudget()).collect(cited, out);
    System.out.println("Ran " + cited.size() + " cited test(s); reports in " + out);
    return 0;
  }

  private static Map<String, JsonNode> reviews(Path project) throws IOException {
    Map<String, JsonNode> reviews = new HashMap<>();
    Path dir = project.resolve(Git.REVIEWS_DIR);
    if (Files.isDirectory(dir)) {
      try (Stream<Path> files = Files.list(dir)) {
        for (Path file : files.filter(f -> f.toString().endsWith(".json")).toList()) {
          reviews.put(
              file.getFileName().toString().replace(".json", ""),
              JSON.readTree(Files.readString(file)));
        }
      }
    }
    return reviews;
  }

  /** The evidence of passed findings in the required reviews bound to this diff. */
  private static List<String> cited(Plan plan, Map<String, JsonNode> reviews, String fingerprint) {
    List<String> cited = new ArrayList<>();
    for (String reviewer : plan.reviewers().keySet()) {
      JsonNode review = reviews.get(reviewer);
      if (review != null
          && fingerprint.equals(review.at("/binding/diff_fingerprint").asString(""))) {
        review
            .path("findings")
            .forEach(finding -> {
              String evidence = finding.at("/verification/evidence").asString("");
              if ("passed".equals(finding.at("/verification/status").asString())
                  && !evidence.isBlank()) {
                cited.add(evidence);
              }
            });
      }
    }
    return cited;
  }

  private static int gate(
      Path project,
      Git git,
      String mergeBase,
      JsonNode registry,
      Plan plan,
      String diff,
      Env env,
      @Nullable Path evidenceDir)
      throws IOException, InterruptedException {
    Map<String, JsonNode> reviews = reviews(project);
    Set<String> policyIds = new HashSet<>();
    registry.at("/policies").forEach(p -> policyIds.add(p.get("id").asString()));
    JsonNode schema =
        JSON.readTree(Files.readString(project.resolve("docs/review-result.schema.json")));
    String fingerprint = Git.fingerprint(diff);
    List<String> cited = cited(plan, reviews, fingerprint);
    TestEvidence tests = new TestEvidence(project, env.runner(), env.evidenceBudget());
    // In CI the evidence job ran the tests; this job only reads their reports. Locally, run them.
    Map<String, Optional<String>> evidence =
        evidenceDir == null
            ? tests.verify(cited, env.localEvidence())
            : tests.read(cited, evidenceDir);
    Map<String, String> approvals =
        Approvals.parse(env.approvalComments(), fingerprint, env.pullRequestAuthor());
    Decision decision =
        ReviewGate.decide(
            plan,
            reviews,
            fingerprint,
            schema,
            policyIds,
            e -> evidence.getOrDefault(e, Optional.of("not verified")),
            approvals.keySet());
    StringBuilder report = new StringBuilder("## Review coverage\n\n");
    report.append("Risk: **").append(plan.risk()).append("**");
    report.append(
        plan.areas().isEmpty() ? "\n\n" : " (" + String.join(", ", plan.areas()) + ")\n\n");
    report.append(
        plan.reviewers().isEmpty()
            ? "No reviewer required.\n"
            : "Required: " + String.join(", ", plan.reviewers().keySet()) + "\n");
    // Findings, cites, warnings and problems carry text from the recorded reviews, which the pull
    // request commits: each renders as code, never as Markdown.
    decision.findings().forEach(f -> report.append("- ").append(safe(f)).append('\n'));
    evidence.forEach((cite, problem) ->
        report
            .append(problem.isEmpty() ? "- evidence held: " : "- evidence did not hold: ")
            .append(safe(cite + problem.map(p -> " (" + p + ")").orElse("")))
            .append('\n'));
    approvals.forEach((key, approver) ->
        report
            .append("- approved by @")
            .append(approver)
            .append(": ")
            .append(safe(key))
            .append('\n'));
    decision.warnings().forEach(w -> report.append("- warning: ").append(safe(w)).append('\n'));
    // Quality floors may only rise: compared with the merge base, whatever the reviews say.
    List<String> floorProblems = new ArrayList<>();
    baseRegistry(git, mergeBase)
        .ifPresent(base -> {
          for (String lowered : QualityFloors.lowered(base, registry)) {
            String key = lowered.substring(0, lowered.indexOf(':'));
            if (!approvals.containsKey(Approvals.floor(key))) {
              floorProblems.add(
                  "quality floor lowered, "
                      + lowered
                      + ": floors may only rise; a maintainer who is not the author may approve"
                      + " it with: "
                      + Approvals.comment(fingerprint, Approvals.floor(key)));
            }
          }
        });
    floorProblems.forEach(p -> report.append("- **blocking:** ").append(safe(p)).append('\n'));
    boolean passed = decision.passed() && floorProblems.isEmpty();
    decision
        .problems()
        .forEach(p -> report.append("- **blocking:** ").append(safe(p)).append('\n'));
    report.append(passed ? "\nDecision: **accept**\n" : "\nDecision: **changes required**\n");
    System.out.print(report);
    appendSummary(report, env.variables());
    return passed ? 0 : 1;
  }

  /**
   * The registry at the merge base, if the project had one there. A registry the base does not have
   * (a new project) has no floors to keep; one it has but that does not parse fails the gate.
   */
  private static Optional<JsonNode> baseRegistry(Git git, String mergeBase)
      throws IOException, InterruptedException {
    if (git.run("ls-tree", "--name-only", mergeBase, "--", "guardrails.yaml").isBlank()) {
      return Optional.empty();
    }
    return Optional.of(
        YAMLMapper.builder().build().readTree(git.run("show", mergeBase + ":./guardrails.yaml")));
  }

  /**
   * The risk policy check. The workflow passes the pull request's reviews (RISK_REVIEWS, a
   * JSON-lines file with each reviewer's permission), its description (RISK_PR_BODY, a file), its
   * head commit (RISK_HEAD_SHA, default HEAD) and author (REVIEW_PR_AUTHOR), all read when the job
   * runs.
   */
  /**
   * The route the tier needs, checked against the reviews and description. {@code pr} is the pull
   * request's project, where a design proposal must exist; the registry (tiers, policy_mode) is the
   * one given, in CI the base commit's (--project), so a pull request cannot relax its own route.
   */
  private static int policy(Path pr, Git git, JsonNode registry, Plan plan, Env env)
      throws Exception {
    RiskPolicy.Result result =
        new RiskPolicy(registry)
            .check(
                plan,
                env.riskReviews(),
                env.pullRequestAuthor(),
                env.riskHead().isBlank() ? git.head() : env.riskHead(),
                env.riskDescription(),
                pr);
    String report = RiskPolicy.report(plan, result);
    System.out.print(report);
    appendSummary(report, env.variables());
    return result.passed() ? 0 : 1;
  }

  /**
   * The independent review. A configuration or runtime error is reported like a reviewer that did
   * not run: it fails the job only in enforce mode, so advisory mode never blocks a merge.
   */
  private static int aiReview(
      Path project,
      Path target,
      JsonNode registry,
      Plan plan,
      String head,
      String mergeBase,
      String diff,
      Env env,
      Path out)
      throws IOException {
    IndependentReview.Result result;
    try {
      result =
          IndependentReview.run(
              project,
              target,
              registry,
              plan,
              head,
              mergeBase,
              diff,
              env.variables(),
              env.transport(),
              budget(env.variables()),
              out);
    } catch (IOException | RuntimeException e) {
      result =
          new IndependentReview.Result(
              IndependentReview.mode(registry),
              List.of(),
              List.of("the independent review did not run: " + e.getMessage()));
      Files.createDirectories(out);
      Files.writeString(
          out.resolve("ai-review.json"),
          JSON.writerWithDefaultPrettyPrinter()
                  .writeValueAsString(IndependentReview.manifest(plan, result, registry))
              + "\n");
    }
    String report = IndependentReview.report(plan, result);
    System.out.print(report);
    appendSummary(report, env.variables());
    // 3, not 1: the workflow tells "the review blocked this change" from a crash by the code alone.
    return result.passed() ? 0 : BLOCKED;
  }

  /** Exit code of ai-review when it blocks the change (enforce mode). */
  static final int BLOCKED = 3;

  private static String safe(String text) {
    return IndependentReview.safe(text, 1000);
  }

  /**
   * AI_REVIEW_MINUTES: the time all reviewers share (default 20, at most 20). It must stay below
   * the Review step's own limit in review.yml (22 minutes) so the harness writes its report before
   * the runner stops the step.
   */
  static Duration budget(Map<String, String> variables) {
    try {
      long minutes = Long.parseLong(variables.getOrDefault("AI_REVIEW_MINUTES", "20").strip());
      return Duration.ofMinutes(Math.clamp(minutes, 1, 20));
    } catch (NumberFormatException e) {
      return Duration.ofMinutes(20);
    }
  }

  /** Where route-eval writes its results, relative to the project. */
  static final String ROUTING_JSON = "examples/defects/routing.json";

  static final String ROUTING_MD = "examples/defects/ROUTING.md";

  /**
   * Routing evaluation (docs/routing-evaluation.md): prints the summary; --write records it,
   * --check fails when the recorded results differ from what the classifier does now.
   */
  private static int routeEval(Path project, String[] args)
      throws IOException, InterruptedException {
    List<String> flags = List.of(args);
    if (!Files.isDirectory(project.resolve("examples/defects"))) {
      System.err.println("route-eval needs examples/defects (only in the framework repository)");
      return 2;
    }
    JsonNode registry = registry(project);
    RoutingEvaluation.Results results = RoutingEvaluation.run(project, new ReviewPlan(registry));
    String json =
        JSON.writerWithDefaultPrettyPrinter().writeValueAsString(RoutingEvaluation.json(results))
            + "\n";
    String markdown = RoutingEvaluation.markdown(results, reviewerCount(project));
    if (flags.contains("--write")) {
      Files.writeString(project.resolve(ROUTING_JSON), json);
      Files.writeString(project.resolve(ROUTING_MD), markdown);
      System.out.println("Wrote " + ROUTING_JSON + " and " + ROUTING_MD);
      return 0;
    }
    if (flags.contains("--check")) {
      if (routingStale(project, json, markdown)) {
        System.err.println(
            "Routing results are stale: the classifier or a case changed."
                + " Run tools/review/review.sh route-eval --write and commit the result.");
        return 1;
      }
      System.out.println("Routing results are current.");
      return 0;
    }
    System.out.print(markdown);
    return 0;
  }

  /**
   * Whether the recorded routing results differ from the given ones: routing.json as a JSON tree
   * (key order does not matter), ROUTING.md byte for byte; a missing file is stale.
   */
  static boolean routingStale(Path project, String json, String markdown) throws IOException {
    Path recordedJson = project.resolve(ROUTING_JSON);
    Path recordedMd = project.resolve(ROUTING_MD);
    return !Files.isRegularFile(recordedJson)
        || !JSON.readTree(Files.readString(recordedJson)).equals(JSON.readTree(json))
        || !Files.isRegularFile(recordedMd)
        || !Files.readString(recordedMd).equals(markdown);
  }

  /**
   * AI reviewer recall (docs/reviewer-recall.md). Without --run it prints what the run would send
   * and sends nothing; with --run each review goes to the configured model, and the results are
   * written to --out (default target/recall).
   */
  private static int recall(Path project, String[] args, Env env)
      throws IOException, InterruptedException {
    List<String> flags = List.of(args);
    if (!Files.isDirectory(project.resolve("examples/defects"))) {
      System.err.println("recall needs examples/defects (only in the framework repository)");
      return 2;
    }
    JsonNode registry = registry(project);
    IndependentReview.Config config;
    try {
      config = IndependentReview.config(registry, env.variables());
    } catch (IllegalArgumentException e) {
      System.err.println(e.getMessage());
      return 2;
    }
    List<String> only = new ArrayList<>();
    for (int i = 0; i < args.length - 1; i++) {
      if (args[i].equals("--case")) {
        only.add(args[i + 1]);
      }
    }
    boolean noGateOnly = flags.contains("--no-gate-only");
    Predicate<RoutingEvaluation.CaseResult> filter =
        c ->
            (only.isEmpty() || only.contains(c.name()) || only.contains(c.suite() + "/" + c.name()))
                && (!noGateOnly || !c.gateCaught());
    ReviewPlan classifier = new ReviewPlan(registry);
    if (!flags.contains("--run")) {
      // The estimate copies the cases to a throwaway directory and writes nothing under --out.
      String tmp = System.getProperty("review.recall.tmpdir", "");
      Path work =
          tmp.isBlank()
              ? Files.createTempDirectory("recall-estimate")
              : Files.createTempDirectory(Path.of(tmp), "recall-estimate");
      try {
        List<ReviewerRecall.Job> jobs = ReviewerRecall.jobs(project, classifier, filter, work);
        if (jobs.isEmpty()) {
          System.err.println("no case matches");
          return 2;
        }
        System.out.print(ReviewerRecall.estimate(project, jobs, config));
        return 0;
      } finally {
        deleteTree(work);
      }
    }
    String refusal = recallRefusal(registry, env.variables());
    if (refusal != null
        && !(refusal.startsWith("guardrails.yaml") && flags.contains("--trust-endpoints"))) {
      System.err.println(refusal);
      return 2;
    }
    int parallel;
    Duration perReview;
    try {
      parallel = Integer.parseInt(option(args, "--jobs", "4"));
      perReview = Duration.ofMinutes(Long.parseLong(option(args, "--minutes", "15")));
    } catch (NumberFormatException e) {
      System.err.println("--jobs and --minutes take a whole number");
      return 2;
    }
    if (parallel < 1 || perReview.isNegative() || perReview.isZero()) {
      System.err.println("--jobs and --minutes must be at least 1");
      return 2;
    }
    Path out = Path.of(option(args, "--out", project.resolve("target/recall").toString()));
    if (Files.exists(out)) {
      try (var entries = Files.list(out)) {
        if (entries.findAny().isPresent()) {
          System.err.println(out + " is not empty; choose a new --out (runs never mix)");
          return 2;
        }
      }
    }
    List<ReviewerRecall.Job> jobs =
        ReviewerRecall.jobs(
            project, classifier, filter, Files.createDirectories(out.resolve("work")));
    if (jobs.isEmpty()) {
      System.err.println("no case matches");
      return 2;
    }
    Instant at = Instant.now();
    List<ReviewerRecall.Verdict> verdicts =
        ReviewerRecall.run(
            project, registry, jobs, env.variables(), env.transport(), perReview, out, parallel);
    String models = ReviewerRecall.models(jobs, config);
    Files.writeString(
        out.resolve("recall.json"),
        JSON.writerWithDefaultPrettyPrinter()
                .writeValueAsString(ReviewerRecall.json(verdicts, models, at))
            + "\n");
    String markdown = ReviewerRecall.markdown(verdicts, models, at);
    Files.writeString(out.resolve("RECALL.md"), markdown);
    System.out.print(markdown);
    System.out.println("\nWrote " + out.resolve("RECALL.md") + " and recall.json");
    return 0;
  }

  /**
   * Why recall --run must not run here, or null. Never in CI: it spends money and sends the cases
   * to a provider. And not to an endpoint or command the checked-out guardrails.yaml chose (a
   * branch could point the key at its own host) unless the person running it passes
   * --trust-endpoints after reading where the estimate says requests go.
   */
  static String recallRefusal(JsonNode registry, Map<String, String> env) {
    String ci = env.getOrDefault("CI", "");
    if (!ci.isBlank() && !ci.equalsIgnoreCase("false")) {
      return "recall --run is not for CI: it spends money and needs a person's approval";
    }
    JsonNode independent = registry.at("/review/independent");
    List<JsonNode> nodes = new ArrayList<>(List.of(independent));
    independent.path("reviewers").forEach(nodes::add);
    for (JsonNode node : nodes) {
      if (node.has("base_url") || node.has("command")) {
        return "guardrails.yaml sets review.independent base_url or command: requests would go"
            + " where this checkout says. Check the estimate's \"Sent to\" line, then pass"
            + " --trust-endpoints, or set AI_REVIEW_BASE_URL yourself";
      }
    }
    return null;
  }

  private static void deleteTree(Path dir) throws IOException {
    try (Stream<Path> walk = Files.walk(dir)) {
      for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  /** The reviewers this project defines (.claude/agents/*-reviewer.md). */
  static int reviewerCount(Path project) throws IOException {
    Path agents = project.resolve(".claude/agents");
    if (!Files.isDirectory(agents)) {
      return 0;
    }
    try (var files = Files.list(agents)) {
      return (int) files.filter(f -> f.getFileName().toString().endsWith("-reviewer.md")).count();
    }
  }

  /**
   * The capacity controller (docs/capacity-controller.md). The input (JSON, gathered by the Agent
   * capacity workflow) lists pull requests with their diffs, CI runner waits and main-branch run
   * results; the state file is the previous run's capacity.json (absent: normal). Writes
   * capacity.json and capacity.md to the output directory.
   */
  private static int capacity(Path project, String[] args, Env env) throws IOException {
    String input = option(args, "--input", "");
    String out = option(args, "--out", "");
    if ((input.isBlank() || out.isBlank()) && !List.of(args).contains("--print-window")) {
      System.err.println(
          "usage: review.sh capacity --input FILE --out DIR [--state FILE] [--prefix DIR/]"
              + " [--now ISO-8601]");
      return 2;
    }
    JsonNode registry = registry(project);
    Capacity.Config config = Capacity.Config.from(registry);
    if (List.of(args).contains("--print-window")) {
      // For the workflow, so it fetches diffs for the same window the controller counts.
      System.out.println(config.windowDays());
      return 0;
    }
    ReviewPlan classifier = new ReviewPlan(registry);
    Path inputFile = Path.of(input);
    JsonNode data = JSON.readTree(Files.readString(inputFile));
    String nowText = option(args, "--now", data.path("now").asString(""));
    Instant now = nowText.isBlank() ? Instant.now() : Instant.parse(nowText);
    String prefix = option(args, "--prefix", "");
    List<Capacity.PullRequest> pullRequests = new ArrayList<>();
    for (JsonNode pr : data.path("pull_requests")) {
      if (pr.path("draft").asBoolean(false)) {
        continue; // not ready for review: no demand yet
      }
      String diffFile = pr.path("diff").asString("");
      ReviewPlan.Risk tier = ReviewPlan.Risk.LOW; // an unreadable diff still needs a human
      if (!diffFile.isBlank()) {
        Path diff = inputFile.toAbsolutePath().getParent().resolve(diffFile).normalize();
        if (diff.startsWith(inputFile.toAbsolutePath().getParent()) && Files.isRegularFile(diff)) {
          tier =
              classifier
                  .classify(Capacity.within(Git.parse(Files.readString(diff)), prefix))
                  .risk();
        }
      }
      pullRequests.add(
          new Capacity.PullRequest(
              pr.path("number").asInt(),
              Instant.parse(pr.path("created_at").asString()),
              tier,
              "OPEN".equalsIgnoreCase(pr.path("state").asString(""))));
    }
    List<Duration> waits = new ArrayList<>();
    data.path("ci_waits_seconds").forEach(w -> waits.add(Duration.ofSeconds(w.asLong())));
    // A failed change is a run that failed, timed out or could not start; a cancelled, skipped or
    // neutral run says nothing about the change, so it is not counted at all.
    List<Boolean> failed = new ArrayList<>();
    for (JsonNode r : data.path("main_runs")) {
      String conclusion = r.path("conclusion").asString("");
      if (java.util.Set.of("failure", "timed_out", "startup_failure").contains(conclusion)) {
        failed.add(true);
      } else if ("success".equals(conclusion)) {
        failed.add(false);
      }
    }
    Capacity.Signals signals = Capacity.signals(config, pullRequests, waits, failed, now);

    Capacity.Memory before = Capacity.Memory.START;
    List<JsonNode> history = new ArrayList<>();
    String stateFile = option(args, "--state", "");
    if (!stateFile.isBlank() && Files.isRegularFile(Path.of(stateFile))) {
      JsonNode previous = JSON.readTree(Files.readString(Path.of(stateFile)));
      try {
        String since = previous.path("recovery_since").asString("");
        // The last complete reading, not merely the last run: an incomplete reading is not an
        // observation for the gap rule. Older state files have only generated_at.
        String last =
            previous
                .path("last_complete_reading")
                .asString(previous.path("generated_at").asString(""));
        before =
            new Capacity.Memory(
                Capacity.State.valueOf(
                    previous.path("state").asString("normal").toUpperCase(java.util.Locale.ROOT)),
                since.isBlank() ? null : Instant.parse(since),
                previous.path("recovery_readings").asInt(since.isBlank() ? 0 : 1),
                last.isBlank() ? null : Instant.parse(last));
        previous.path("history").forEach(history::add);
      } catch (RuntimeException e) {
        System.err.println("capacity: previous state unreadable, starting from normal");
      }
    }
    List<String> degraded = new ArrayList<>();
    data.path("degraded").forEach(d -> degraded.add(d.asString()));
    Capacity.Decision decision =
        Capacity.onIncompleteData(
            Capacity.decide(config, before, signals.pressure(), now), before, now, degraded);

    ObjectNode state = JSON.createObjectNode();
    state.put("generated_at", now.toString());
    state.put("last_complete_reading", decision.at().toString());
    state.put("state", decision.state().key());
    state.put("admission", decision.state().admission);
    state.put("action", decision.state().action);
    state.put("pressure", Math.round(decision.pressure() * 10) / 10.0);
    state.put("driver", signals.driver());
    state.put("why", decision.why());
    if (decision.recoverySince() != null) {
      state.put("recovery_since", decision.recoverySince().toString());
      state.put("recovery_readings", decision.readingsBelow());
    }
    ObjectNode signalNode = state.putObject("signals");
    for (Capacity.Signal s :
        List.of(signals.review(), signals.ciQueue(), signals.changeFailure())) {
      ObjectNode n = signalNode.putObject(s.name().replace(' ', '_'));
      n.put("measured", s.measured());
      n.put("target", s.target());
      n.put("known", s.known());
      n.put("load", Math.round(s.percent() * 10) / 10.0);
    }
    state.put("open_pull_requests", signals.backlog());
    if (!degraded.isEmpty()) {
      degraded.forEach(state.putArray("degraded")::add);
    }
    ObjectNode reading = JSON.createObjectNode();
    reading.put("at", now.toString());
    reading.put("pressure", Math.round(decision.pressure() * 10) / 10.0);
    reading.put("state", decision.state().key());
    history.add(reading);
    var kept = history.subList(Math.max(0, history.size() - 48), history.size());
    state.putArray("history").addAll(kept);

    List<String> rows = new ArrayList<>();
    for (JsonNode h : kept.subList(Math.max(0, kept.size() - 12), kept.size())) {
      rows.add(
          "| "
              + IndependentReview.safe(h.path("at").asString(), 40)
              + " | "
              + Capacity.percent(h.path("pressure").asDouble())
              + " | "
              + IndependentReview.safe(h.path("state").asString(), 20)
              + " |");
    }
    String report = Capacity.report(config, signals, decision, rows);
    Path dir = Path.of(out);
    Files.createDirectories(dir);
    Files.writeString(
        dir.resolve("capacity.json"),
        JSON.writerWithDefaultPrettyPrinter().writeValueAsString(state) + "\n");
    Files.writeString(dir.resolve("capacity.md"), report);
    System.out.print(report);
    appendSummary(report, env.variables());
    return 0;
  }

  private static String readEnvFile(String name) throws IOException {
    String file = System.getenv(name);
    return file == null || file.isBlank() ? "" : Files.readString(Path.of(file));
  }

  /**
   * Appends a report to the job summary and, when REVIEW_REPORT_OUT names a file, to that file,
   * which the workflow hands to the consolidated report.
   */
  private static void appendSummary(CharSequence report, Map<String, String> variables)
      throws IOException {
    for (String name : List.of("GITHUB_STEP_SUMMARY", "REVIEW_REPORT_OUT")) {
      String file = variables.get(name);
      if (file != null && !file.isBlank()) {
        Files.writeString(
            Path.of(file),
            report,
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.APPEND);
      }
    }
  }

  private static String option(String[] args, String name, String fallback) {
    for (int i = 0; i < args.length - 1; i++) {
      if (args[i].equals(name)) {
        return args[i + 1];
      }
    }
    return fallback;
  }

  /**
   * The project's guardrails.yaml, checked against this harness's own copy of the registry schema
   * (docs/guardrails.schema.json next to the harness's classes). A project's policy can be newer
   * than the harness it pins (platform mode): a key this harness does not know would otherwise be
   * ignored silently, routing fewer reviewers or protecting fewer paths than the policy says.
   */
  static JsonNode registry(Path project) throws IOException {
    JsonNode registry =
        YAMLMapper.builder().build().readTree(Files.readString(project.resolve("guardrails.yaml")));
    Path schema = harnessDirectory().resolve("docs/guardrails.schema.json");
    List<String> errors =
        SchemaValidator.validate(
            JsonMapper.builder().build().readTree(Files.readString(schema)), registry);
    if (!errors.isEmpty()) {
      throw new IllegalArgumentException(
          "guardrails.yaml does not match this review harness's schema ("
              + schema
              + "); a newer policy needs a newer pinned guardrails commit: "
              + String.join("; ", errors.subList(0, Math.min(5, errors.size()))));
    }
    return registry;
  }

  /** The harness's own directory: its classes are in target/test-classes there. */
  static Path harnessDirectory() {
    try {
      java.security.CodeSource source =
          Objects.requireNonNull(
              ReviewCli.class.getProtectionDomain().getCodeSource(), "the harness's classes");
      Path classes = Path.of(source.getLocation().toURI()).toAbsolutePath();
      return Objects.requireNonNull(
          Objects.requireNonNull(classes.getParent(), "target").getParent(), "the harness");
    } catch (java.net.URISyntaxException e) {
      throw new IllegalStateException("cannot locate the review harness", e);
    }
  }
}
