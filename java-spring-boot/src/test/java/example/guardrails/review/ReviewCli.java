package example.guardrails.review;

import example.guardrails.SchemaValidator;
import example.guardrails.review.ReviewGate.Decision;
import example.guardrails.review.ReviewPlan.Plan;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Command line for the review harness (run through tools/review/review.sh):
 *
 * <pre>
 *   plan   [--base REF]                    which reviewers this change needs, and why
 *   record --reviewer NAME [--base REF]    validate a reviewer's JSON (stdin) and bind it to the diff
 *   gate   [--base REF]                    fail unless every required review is present, current and clean
 * </pre>
 */
public final class ReviewCli {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private ReviewCli() {}

  public static void main(String[] args) throws Exception {
    System.exit(run(Path.of("").toAbsolutePath(), args, System.in));
  }

  static int run(Path project, String[] args, java.io.InputStream stdin) throws Exception {
    String command = args.length > 0 ? args[0] : "plan";
    String base = option(args, "--base", "origin/main");
    Git git = new Git(project);
    JsonNode registry =
        YAMLMapper.builder().build().readTree(Files.readString(project.resolve("guardrails.yaml")));
    String mergeBase = git.mergeBase(base);
    String diff = git.diff(mergeBase);
    Plan plan = new ReviewPlan(registry).classify(Git.parse(diff));
    return switch (command) {
      case "plan" -> printPlan(plan);
      case "record" -> record(project, git, option(args, "--reviewer", ""), mergeBase, diff, stdin);
      case "gate" -> gate(project, registry, plan, diff, approvalComments());
      default -> {
        System.err.println("usage: review.sh plan|record --reviewer NAME|gate [--base REF]");
        yield 2;
      }
    };
  }

  private static int printPlan(Plan plan) {
    System.out.println(
        "Risk: "
            + plan.risk()
            + (plan.areas().isEmpty() ? "" : " (" + String.join(", ", plan.areas()) + ")"));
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
   * Maintainer comments on the pull request, as JSON lines, from the file named by REVIEW_APPROVALS
   * (written by the Review workflow); none when it is not set.
   */
  private static String approvalComments() throws IOException {
    String file = System.getenv("REVIEW_APPROVALS");
    return file == null || file.isBlank() ? "" : Files.readString(Path.of(file));
  }

  private static int gate(
      Path project, JsonNode registry, Plan plan, String diff, String approvalComments)
      throws IOException, InterruptedException {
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
    Set<String> policyIds = new HashSet<>();
    registry.at("/policies").forEach(p -> policyIds.add(p.get("id").asString()));
    JsonNode schema =
        JSON.readTree(Files.readString(project.resolve("docs/review-result.schema.json")));
    String fingerprint = Git.fingerprint(diff);
    // Run every test a required reviewer cites as passed evidence, once, on this commit.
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
    Map<String, Optional<String>> evidence =
        new TestEvidence(project, TestEvidence.maven()).verify(cited);
    Decision decision =
        ReviewGate.decide(
            plan,
            reviews,
            fingerprint,
            schema,
            policyIds,
            e -> evidence.getOrDefault(e, Optional.of("not verified")),
            Approvals.parse(approvalComments, fingerprint));
    StringBuilder report = new StringBuilder("## Review coverage\n\n");
    report.append("Risk: **").append(plan.risk()).append("**");
    report.append(
        plan.areas().isEmpty() ? "\n\n" : " (" + String.join(", ", plan.areas()) + ")\n\n");
    report.append(
        plan.reviewers().isEmpty()
            ? "No reviewer required.\n"
            : "Required: " + String.join(", ", plan.reviewers().keySet()) + "\n");
    decision.findings().forEach(f -> report.append("- ").append(f).append('\n'));
    decision.warnings().forEach(w -> report.append("- warning: ").append(w).append('\n'));
    decision.problems().forEach(p -> report.append("- **blocking:** ").append(p).append('\n'));
    report.append(
        decision.passed() ? "\nDecision: **accept**\n" : "\nDecision: **changes required**\n");
    System.out.print(report);
    String summary = System.getenv("GITHUB_STEP_SUMMARY");
    if (summary != null && !summary.isBlank()) {
      Files.writeString(
          Path.of(summary),
          report,
          java.nio.file.StandardOpenOption.CREATE,
          java.nio.file.StandardOpenOption.APPEND);
    }
    return decision.passed() ? 0 : 1;
  }

  private static String option(String[] args, String name, String fallback) {
    for (int i = 0; i < args.length - 1; i++) {
      if (args[i].equals(name)) {
        return args[i + 1];
      }
    }
    return fallback;
  }
}
