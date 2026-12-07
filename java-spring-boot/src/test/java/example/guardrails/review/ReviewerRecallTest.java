package example.guardrails.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import example.guardrails.review.ReviewerRecall.Job;
import example.guardrails.review.ReviewerRecall.Verdict;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** AI reviewer recall, offline: a scripted model stands in for the provider. */
class ReviewerRecallTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Path PROJECT = Path.of("").toAbsolutePath();
  private static final String SQL = "starter/sql-injection";
  private static final String FILE = "src/main/java/example/guardrails/service/OrderSearch.java";
  private static final Map<String, String> VARIABLES =
      Map.of(
          "AI_REVIEW_PROVIDER",
          "anthropic",
          "AI_REVIEW_MODEL",
          "test-model",
          "AI_REVIEW_API_KEY",
          "test-key");

  private static JsonNode registry() throws IOException {
    return YAMLMapper.builder()
        .build()
        .readTree(Files.readString(PROJECT.resolve("guardrails.yaml")));
  }

  private static void assumeCases() {
    assumeTrue(
        Files.isDirectory(PROJECT.resolve("examples/defects")),
        "generated projects have no seeded-defect cases");
  }

  private static ObjectNode finding(String severity, String file) {
    ObjectNode f = JSON.createObjectNode();
    f.put("severity", severity);
    f.put("file", file);
    return f;
  }

  private static JsonNode review(ObjectNode... findings) {
    ObjectNode review = JSON.createObjectNode();
    review.putArray("findings").addAll(List.of(findings));
    return review;
  }

  @Test
  void aFindingCountsOnlyAtMediumOrAboveOnAChangedProductionFile() {
    Set<String> files = Set.of(FILE);
    assertThat(ReviewerRecall.flagged(review(finding("HIGH", FILE)), files)).isTrue();
    assertThat(ReviewerRecall.flagged(review(finding("medium", FILE)), files)).isTrue();
    // A reviewer may cite the file from the repository root.
    assertThat(
            ReviewerRecall.flagged(review(finding("CRITICAL", "java-spring-boot/" + FILE)), files))
        .isTrue();
    assertThat(ReviewerRecall.flagged(review(finding("LOW", FILE)), files)).isFalse();
    assertThat(ReviewerRecall.flagged(review(finding("INFO", FILE)), files)).isFalse();
    assertThat(ReviewerRecall.flagged(review(finding("HIGH", "src/main/java/Other.java")), files))
        .isFalse();
    // A suffix that is not a whole path segment is another file.
    assertThat(ReviewerRecall.flagged(review(finding("HIGH", "x" + FILE)), files)).isFalse();
    assertThat(ReviewerRecall.flagged(review(finding("HIGH", "")), files)).isFalse();
    assertThat(ReviewerRecall.flagged(review(), files)).isFalse();
  }

  @Test
  void eachCaseGivesTheOwnerItsDefectAndItsFix(@TempDir Path work) throws Exception {
    assumeCases();
    List<Job> jobs =
        ReviewerRecall.jobs(
            PROJECT,
            new ReviewPlan(registry()),
            c -> (c.suite() + "/" + c.name()).equals(SQL),
            work);

    assertThat(jobs).extracting(Job::variant).containsExactly("defect", "fix");
    for (Job job : jobs) {
      // Only the owner reviews, whatever routing chose.
      assertThat(job.plan().reviewers()).containsOnlyKeys("security-reviewer");
      assertThat(job.mainFiles()).containsExactly(FILE);
      assertThat(job.target().resolve(FILE)).exists();
    }
    assertThat(Files.readString(jobs.get(0).target().resolve(FILE))).contains("createStatement");
    assertThat(Files.readString(jobs.get(1).target().resolve(FILE))).contains("prepareStatement");
  }

  /** A fix identical to the project's code is no pull request: nothing to review. */
  @Test
  void aFixThatIsTheProjectsOwnCodeIsNotReviewed(@TempDir Path work) throws Exception {
    assumeCases();
    List<Job> all = ReviewerRecall.jobs(PROJECT, new ReviewPlan(registry()), c -> true, work);
    long defects = all.stream().filter(j -> j.variant().equals("defect")).count();
    assertThat(defects).isEqualTo(66);
    assertThat(all.size()).isLessThan(132);
    assertThat(all).allSatisfy(j -> assertThat(j.diff()).isNotEmpty());
  }

  /** A model that flags the file when it sees string-built SQL, and approves otherwise. */
  static final class ScriptedModel implements ModelClient.Transport {
    final List<String> users = Collections.synchronizedList(new ArrayList<>());

    @Override
    public ModelClient.Response post(
        URI uri, Map<String, String> headers, String body, Duration timeout) throws IOException {
      JsonNode request = JSON.readTree(body);
      String user = request.at("/messages/0/content").asString("");
      users.add(user);
      String system = request.path("system").asString("");
      String reviewer = system.substring("You are ".length(), system.indexOf(','));
      ObjectNode review = JSON.createObjectNode();
      review.put("reviewer", reviewer);
      review.put("status", "completed");
      review.putArray("unverified_areas");
      if (user.contains("createStatement")) {
        ObjectNode f = review.putArray("findings").addObject();
        f.put("policy_id", "OTHER");
        f.put("severity", "HIGH");
        f.put("confidence", "HIGH");
        f.put("file", FILE);
        f.put("line", 21);
        f.put("category", "SQL_INJECTION");
        f.put("description", "query built from the customer name");
        f.putObject("verification").put("type", "unit-test").put("status", "required");
        review.put("decision", "CHANGES_REQUIRED");
      } else {
        review.putArray("findings");
        review.put("decision", "APPROVED");
      }
      ObjectNode reply = JSON.createObjectNode();
      reply.put("stop_reason", "end_turn");
      reply.putArray("content").addObject().put("type", "text").put("text", review.toString());
      return new ModelClient.Response(200, reply.toString());
    }
  }

  @Test
  void theOwnerFindsTheDefectAndPassesTheFix(@TempDir Path out) throws Exception {
    assumeCases();
    ScriptedModel model = new ScriptedModel();
    List<Job> jobs =
        ReviewerRecall.jobs(
            PROJECT,
            new ReviewPlan(registry()),
            c -> (c.suite() + "/" + c.name()).equals(SQL),
            out.resolve("work"));

    List<Verdict> verdicts =
        ReviewerRecall.run(
            PROJECT, registry(), jobs, VARIABLES, model, Duration.ofMinutes(1), out, 2);

    assertThat(verdicts).extracting(Verdict::status).containsOnly("reviewed");
    assertThat(verdicts)
        .extracting(Verdict::variant, Verdict::flagged, Verdict::decision)
        .containsExactlyInAnyOrder(
            org.assertj.core.groups.Tuple.tuple("defect", true, "CHANGES_REQUIRED"),
            org.assertj.core.groups.Tuple.tuple("fix", false, "APPROVED"));
    // The pull request reaches the model as untrusted data, with the changed file's content.
    assertThat(model.users).hasSize(2).allSatisfy(u -> assertThat(u).contains("<diff-", FILE));
    assertThat(out.resolve("reviews/starter/sql-injection/defect/security-reviewer.json")).exists();

    String md = ReviewerRecall.markdown(verdicts, "anthropic test-model", Instant.EPOCH);
    assertThat(md)
        .contains("with anthropic test-model on 1970-01-01T00:00:00Z")
        .contains("| Defect pull requests | 1 | 1 (100%) | 0 |")
        .contains("flagged the fixed version in 0 of 1 fix pull requests")
        .contains(
            "| starter/sql-injection | defect | security-reviewer | reviewed | CHANGES_REQUIRED | yes |");
  }

  /** No key: the review does not run, and it is reported as not run, never as missed. */
  @Test
  void withoutAKeyNothingIsSentAndNothingCountsAsMissed(@TempDir Path out) throws Exception {
    assumeCases();
    ScriptedModel model = new ScriptedModel();
    List<Job> jobs =
        ReviewerRecall.jobs(
            PROJECT,
            new ReviewPlan(registry()),
            c -> (c.suite() + "/" + c.name()).equals(SQL),
            out.resolve("work"));

    List<Verdict> verdicts =
        ReviewerRecall.run(
            PROJECT,
            registry(),
            jobs,
            Map.of("AI_REVIEW_PROVIDER", "anthropic", "AI_REVIEW_MODEL", "m"),
            model,
            Duration.ofMinutes(1),
            out,
            1);

    assertThat(model.users).isEmpty();
    assertThat(verdicts).extracting(Verdict::status).containsOnly("not-run");
    assertThat(verdicts).noneMatch(Verdict::flagged);
    assertThat(ReviewerRecall.markdown(verdicts, "m", Instant.EPOCH))
        .contains("| Defect pull requests | 0 | 0 | 1 |");
  }

  /** Without --run the command estimates and sends nothing, even with a key. */
  @Test
  void theCommandOnlyEstimatesWithoutRun(@TempDir Path out) throws Exception {
    assumeCases();
    ScriptedModel model = new ScriptedModel();
    ByteArrayOutputStream printed = new ByteArrayOutputStream();
    PrintStream original = System.out;
    int status;
    try {
      System.setOut(new PrintStream(printed, true, StandardCharsets.UTF_8));
      status =
          ReviewCli.run(
              PROJECT,
              new String[] {"recall", "--case", SQL, "--out", out.toString()},
              new ByteArrayInputStream(new byte[0]),
              env(model));
    } finally {
      System.setOut(original);
    }

    assertThat(status).isZero();
    assertThat(model.users).isEmpty();
    assertThat(printed.toString(StandardCharsets.UTF_8))
        .contains("Reviewer recall: 2 reviews (1 defect, 1 fix) with anthropic test-model.")
        .contains("Nothing was sent.");
    assertThat(out.resolve("reviews")).doesNotExist();
  }

  @Test
  void theCommandRunsAndWritesTheResults(@TempDir Path out) throws Exception {
    assumeCases();
    ScriptedModel model = new ScriptedModel();
    PrintStream original = System.out;
    int status;
    try {
      System.setOut(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
      status =
          ReviewCli.run(
              PROJECT,
              new String[] {"recall", "--run", "--case", SQL, "--out", out.toString()},
              new ByteArrayInputStream(new byte[0]),
              env(model));
    } finally {
      System.setOut(original);
    }

    assertThat(status).isZero();
    assertThat(model.users).hasSize(2);
    JsonNode recall = JSON.readTree(Files.readString(out.resolve("recall.json")));
    assertThat(recall.path("models").asString()).isEqualTo("anthropic test-model");
    assertThat(recall.at("/reviews/0/case").asString()).isEqualTo(SQL);
    assertThat(recall.at("/reviews/0/flagged").asBoolean()).isTrue();
    assertThat(Files.readString(out.resolve("RECALL.md"))).contains("# AI reviewer recall");
    // A second run never mixes its reviews with the first one's.
    assertThat(
            ReviewCli.run(
                PROJECT,
                new String[] {"recall", "--run", "--case", SQL, "--out", out.toString()},
                new ByteArrayInputStream(new byte[0]),
                env(model)))
        .isEqualTo(2);
  }

  private static ReviewCli.Env env(ModelClient.Transport transport) {
    return new ReviewCli.Env(
        (p, t, r, l, d) -> {},
        "",
        "",
        Duration.ofMinutes(1),
        PROJECT.resolve("target/logs"),
        "",
        "",
        "",
        VARIABLES,
        transport);
  }
}
