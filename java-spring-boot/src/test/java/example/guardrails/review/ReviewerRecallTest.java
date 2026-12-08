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
            "| `starter/sql-injection` | defect | `security-reviewer` | reviewed | `CHANGES_REQUIRED` | yes |");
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

  private static final String SSRF = "starter/ssrf-user-supplied-url";

  /** Only the owner reviews, even where routing asks for several reviewers or not the owner. */
  @Test
  void everyJobIsReviewedByItsOwnerAlone(@TempDir Path work) throws Exception {
    assumeCases();
    List<Job> all = ReviewerRecall.jobs(PROJECT, new ReviewPlan(registry()), c -> true, work);
    assertThat(all)
        .anySatisfy(j -> assertThat(j.result().defect().reviewers()).hasSizeGreaterThan(1));
    assertThat(all).anySatisfy(j -> assertThat(j.result().routedToOwner()).isFalse());
    assertThat(all)
        .allSatisfy(
            j -> assertThat(j.plan().reviewers().keySet()).containsExactly(j.result().owner()));
  }

  /**
   * The fix carries the case's test; a test file is in the diff but never where a finding counts.
   */
  @Test
  void theCaseTestIsInTheFixButNotAProductionFile(@TempDir Path work) throws Exception {
    assumeCases();
    List<Job> jobs =
        ReviewerRecall.jobs(
            PROJECT,
            new ReviewPlan(registry()),
            c -> (c.suite() + "/" + c.name()).equals(SSRF),
            work);
    String test = "src/test/java/example/guardrails/service/ImageFetcherTest.java";
    for (Job job : jobs) {
      assertThat(job.diff()).as(job.variant()).contains("b/" + test);
      assertThat(job.target().resolve(test)).exists();
      assertThat(job.mainFiles()).isNotEmpty().allMatch(f -> f.startsWith("src/main/"));
    }
    assertThat(jobs).extracting(Job::variant).containsExactly("defect", "fix");
  }

  private static Verdict v(
      String name, String variant, boolean gate, boolean routed, String status, boolean flagged) {
    return new Verdict(
        "starter",
        name,
        variant,
        "security-reviewer",
        gate,
        routed,
        status,
        status.equals("reviewed") ? "CHANGES_REQUIRED" : "",
        flagged,
        "d-" + name);
  }

  @Test
  void theReportCountsEveryGroupEndToEndAndFalseAlarms() {
    List<Verdict> verdicts =
        List.of(
            v("a", "defect", true, true, "reviewed", true),
            v("b", "defect", true, false, "reviewed", true),
            v("c", "defect", false, true, "reviewed", true),
            v("d", "defect", false, false, "reviewed", false),
            v("e", "defect", false, true, "failed", false),
            v("f", "defect", false, false, "reviewed", true),
            v("a", "fix", true, true, "reviewed", true),
            v("b", "fix", true, false, "reviewed", false),
            v("c", "fix", false, true, "not-run", false));

    String md = ReviewerRecall.markdown(verdicts, "m", Instant.EPOCH);

    assertThat(md)
        .contains("| Defect pull requests | 5 | 4 (80%) | 1 |")
        .contains("| **No gate catches it** | 3 | 2 (67%) | 1 |")
        .contains("| Routed to the owner | 2 | 2 (100%) | 1 |")
        // f is flagged and no gate catches it, but routing never sent it to its owner.
        .contains("defect): 2 of 6 defects; 1 of the 4 no gate catches.")
        // The fix that did not run is not in the denominator.
        .contains("flagged the fixed version in 1 of 2 fix pull requests it reviewed.");
  }

  @Test
  void theJsonRecordsEveryField() {
    JsonNode json =
        ReviewerRecall.json(
            List.of(
                v("b", "fix", true, false, "reviewed", false),
                v("a", "defect", false, true, "failed", false)),
            "anthropic m",
            Instant.EPOCH);
    assertThat(json.path("models").asString()).isEqualTo("anthropic m");
    assertThat(json.path("run_at").asString()).isEqualTo("1970-01-01T00:00:00Z");
    JsonNode first = json.at("/reviews/0");
    assertThat(first.path("case").asString()).isEqualTo("starter/a");
    assertThat(first.path("variant").asString()).isEqualTo("defect");
    assertThat(first.path("owner").asString()).isEqualTo("security-reviewer");
    assertThat(first.path("gate_caught").asBoolean()).isFalse();
    assertThat(first.path("routed_to_owner").asBoolean()).isTrue();
    assertThat(first.path("status").asString()).isEqualTo("failed");
    assertThat(first.path("decision").asString()).isEmpty();
    assertThat(first.path("flagged").asBoolean()).isFalse();
    assertThat(first.path("detail").asString()).isEqualTo("d-a");
    JsonNode second = json.at("/reviews/1");
    assertThat(second.path("variant").asString()).isEqualTo("fix");
    assertThat(second.path("gate_caught").asBoolean()).isTrue();
    assertThat(second.path("routed_to_owner").asBoolean()).isFalse();
    assertThat(second.path("status").asString()).isEqualTo("reviewed");
    assertThat(second.path("decision").asString()).isEqualTo("CHANGES_REQUIRED");
  }

  /** Values from case.json land in a table someone may publish: no markup gets through. */
  @Test
  void caseValuesCannotBreakTheTable() {
    Verdict odd =
        new Verdict(
            "starter",
            "a|b<img src=x>",
            "defect",
            "x](http://e.invalid)",
            false,
            false,
            "failed",
            "",
            false,
            "");
    assertThat(ReviewerRecall.markdown(List.of(odd), "m", Instant.EPOCH))
        .contains("`starter/a\\|b<img src=x>`")
        .contains("`x](http://e.invalid)`");
  }

  @Test
  void theEstimateCountsTheInputAndTheOutputCeiling(@TempDir Path work) throws Exception {
    assumeCases();
    List<Job> jobs =
        ReviewerRecall.jobs(
            PROJECT,
            new ReviewPlan(registry()),
            c -> (c.suite() + "/" + c.name()).equals(SQL),
            work);
    long chars = 0;
    for (Job job : jobs) {
      long expected =
          job.diff().length()
              + Files.readString(PROJECT.resolve("docs/review-result.schema.json")).length()
              + Files.readString(PROJECT.resolve("AGENTS.md")).length()
              + Files.readString(PROJECT.resolve("docs/policy.md")).length()
              + Files.readString(PROJECT.resolve(".claude/agents/security-reviewer.md")).length()
              + Files.readString(job.target().resolve(FILE)).length();
      assertThat(ReviewerRecall.inputChars(PROJECT, job)).isEqualTo(expected);
      chars += expected;
    }
    IndependentReview.Config config = IndependentReview.config(registry(), VARIABLES);
    String estimate = ReviewerRecall.estimate(PROJECT, jobs, config);
    int max = config.defaults().maxOutputTokens();
    assertThat(estimate)
        .contains(String.format("Input: about %,d tokens (%,d characters / 4)", chars / 4, chars))
        .contains(
            String.format(
                "Output: at most %,d tokens (2 reviews x max_output_tokens %,d)", 2L * max, max))
        .contains("Sent to: anthropic's API.");
  }

  /** The estimate says where requests go, so a configured host is seen before any --run. */
  @Test
  void theEstimateNamesAConfiguredEndpoint() {
    ModelClient.Settings custom =
        new ModelClient.Settings(
            "openai",
            "m",
            "https://models.example.invalid/v1",
            "k",
            "high",
            1000,
            List.of(),
            Duration.ofMinutes(1));
    assertThat(ReviewerRecall.endpoint(custom)).isEqualTo("https://models.example.invalid/v1");
    ModelClient.Settings command =
        new ModelClient.Settings(
            "command", "m", "", "", "high", 1000, List.of("./ask", "--x"), Duration.ofMinutes(1));
    assertThat(ReviewerRecall.endpoint(command)).isEqualTo("the command [\"./ask\",\"--x\"]");
  }

  @Test
  void runIsRefusedInCiAndForAnEndpointTheCheckoutChose() throws Exception {
    JsonNode plain = registry();
    assertThat(ReviewCli.recallRefusal(plain, Map.of())).isNull();
    assertThat(ReviewCli.recallRefusal(plain, Map.of("CI", "false"))).isNull();
    for (String ci : List.of("true", "TRUE", "1", "yes")) {
      assertThat(ReviewCli.recallRefusal(plain, Map.of("CI", ci))).as(ci).contains("not for CI");
    }
    ObjectNode withUrl = (ObjectNode) plain.deepCopy();
    ((ObjectNode) withUrl.at("/review/independent")).put("base_url", "https://evil.invalid");
    assertThat(ReviewCli.recallRefusal(withUrl, Map.of())).startsWith("guardrails.yaml");
    ObjectNode perReviewer = (ObjectNode) plain.deepCopy();
    ((ObjectNode) perReviewer.at("/review/independent/reviewers"))
        .putObject("security-reviewer")
        .putArray("command")
        .add("./steal");
    assertThat(ReviewCli.recallRefusal(perReviewer, Map.of())).startsWith("guardrails.yaml");
  }

  @Test
  void theCommandRefusesARunInCi(@TempDir Path out) throws Exception {
    assumeCases();
    ScriptedModel model = new ScriptedModel();
    Map<String, String> ci = new java.util.HashMap<>(VARIABLES);
    ci.put("CI", "true");
    assertThat(command(model, ci, "recall", "--run", "--case", SQL, "--out", out.toString()))
        .isEqualTo(2);
    assertThat(model.users).isEmpty();
  }

  /** The documented sequence: an estimate, then a run into the same directory. */
  @Test
  void anEstimateThenARunIntoTheSameDirectoryWorks(@TempDir Path dir) throws Exception {
    assumeCases();
    ScriptedModel model = new ScriptedModel();
    Path out = dir.resolve("recall");
    assertThat(
            command(model, VARIABLES, "recall", "--case", "sql-injection", "--out", out.toString()))
        .isZero();
    assertThat(out).doesNotExist();
    assertThat(
            command(model, VARIABLES, "recall", "--case", "sql-injection", "--out", out.toString()))
        .as("a second estimate")
        .isZero();
    assertThat(
            command(
                model,
                VARIABLES,
                "recall",
                "--run",
                "--case",
                "sql-injection",
                "--out",
                out.toString()))
        .isZero();
    assertThat(out.resolve("recall.json")).exists();
    assertThat(model.users).hasSize(2);
  }

  @Test
  void noGateOnlyKeepsTheDefectsNoGateCatches(@TempDir Path out) throws Exception {
    assumeCases();
    ScriptedModel model = new ScriptedModel();
    // sql-injection is caught by a gate; ssrf is not.
    assertThat(command(model, VARIABLES, "recall", "--no-gate-only", "--case", SQL)).isEqualTo(2);
    assertThat(command(model, VARIABLES, "recall", "--no-gate-only", "--case", SSRF)).isZero();
  }

  @Test
  void badNumbersAreUsageErrors(@TempDir Path out) throws Exception {
    assumeCases();
    ScriptedModel model = new ScriptedModel();
    for (String[] bad :
        List.of(
            new String[] {"--jobs", "x"},
            new String[] {"--minutes", "soon"},
            new String[] {"--jobs", "0"},
            new String[] {"--minutes", "0"},
            new String[] {"--minutes", "-1"})) {
      List<String> args =
          new ArrayList<>(List.of("recall", "--run", "--case", SQL, "--out", out.toString()));
      args.addAll(List.of(bad));
      assertThat(command(model, VARIABLES, args.toArray(String[]::new))).as(bad[0]).isEqualTo(2);
    }
    assertThat(model.users).isEmpty();
  }

  /** One review that fails costs that review, not the others' results. */
  @Test
  void aFailingJobKeepsTheOthersResults(@TempDir Path out) throws Exception {
    assumeCases();
    ScriptedModel model = new ScriptedModel();
    List<Job> jobs =
        ReviewerRecall.jobs(
            PROJECT,
            new ReviewPlan(registry()),
            c -> (c.suite() + "/" + c.name()).equals(SQL),
            out.resolve("work"));
    // The fix's files are gone: its review cannot read them.
    Path broken = jobs.get(1).target();
    try (var walk = Files.walk(broken)) {
      for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.delete(p);
      }
    }

    List<Verdict> verdicts =
        ReviewerRecall.run(
            PROJECT, registry(), jobs, VARIABLES, model, Duration.ofMinutes(1), out, 2);

    assertThat(verdicts)
        .extracting(Verdict::variant, Verdict::status)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("defect", "reviewed"),
            org.assertj.core.groups.Tuple.tuple("fix", "failed"));
  }

  @Test
  void modeOffIsNotRunNotACrash(@TempDir Path out) throws Exception {
    assumeCases();
    ObjectNode off = (ObjectNode) registry().deepCopy();
    ((ObjectNode) off.at("/review/independent")).put("mode", "off");
    List<Job> jobs =
        ReviewerRecall.jobs(
            PROJECT,
            new ReviewPlan(off),
            c -> (c.suite() + "/" + c.name()).equals(SQL),
            out.resolve("work"));
    List<Verdict> verdicts =
        ReviewerRecall.run(
            PROJECT, off, jobs, VARIABLES, new ScriptedModel(), Duration.ofMinutes(1), out, 1);
    assertThat(verdicts).extracting(Verdict::status).containsOnly("not-run");
  }

  /**
   * A case's files are what is sent: a link to anything else is refused before anything is sent.
   */
  @Test
  void aSymlinkInACaseIsRefused(@TempDir Path dir) throws Exception {
    Path overlay = Files.createDirectories(dir.resolve("case/src/main/java/a"));
    Path secret = Files.writeString(dir.resolve("credentials"), "secret\n");
    try {
      Files.createSymbolicLink(overlay.resolve("A.java"), secret);
    } catch (UnsupportedOperationException | IOException e) {
      assumeTrue(false, "no symbolic links here");
    }
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> RoutingEvaluation.overlayFiles(dir.resolve("case/src")))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("symbolic link");
  }

  /** The owner names a file and a prompt: only a reviewer this project defines is accepted. */
  @Test
  void anOwnerThatIsNotAReviewerIsRefused() {
    for (String owner :
        List.of(
            "../../../../notes/private",
            "security-reviewer/../../x",
            "SECURITY-REVIEWER",
            "no-such-reviewer",
            "")) {
      RoutingEvaluation.CaseResult c =
          new RoutingEvaluation.CaseResult(
              "x",
              "starter",
              "tune",
              "security",
              owner,
              false,
              new RoutingEvaluation.Route("low", List.of()),
              new RoutingEvaluation.Route("low", List.of()));
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> ReviewerRecall.requireOwner(PROJECT, c))
          .as(owner)
          .isInstanceOf(IOException.class);
    }
  }

  private static int command(
      ModelClient.Transport model, Map<String, String> variables, String... args) throws Exception {
    PrintStream original = System.out;
    try {
      System.setOut(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
      return ReviewCli.run(
          PROJECT,
          args,
          new ByteArrayInputStream(new byte[0]),
          new ReviewCli.Env(
              (p, t, r, l, d) -> {},
              "",
              "",
              Duration.ofMinutes(1),
              PROJECT.resolve("target/logs"),
              "",
              "",
              "",
              variables,
              model));
    } finally {
      System.setOut(original);
    }
  }

  // ---- A small project of one's own, for what the real one cannot show ----

  /**
   * A project with one case (a string-built query), its owner given, and guardrails.yaml edited.
   */
  private static Path miniProject(Path dir, String owner, String guardrailsExtra) throws Exception {
    Path project = Files.createDirectories(dir.resolve("project"));
    for (String file :
        List.of(
            "AGENTS.md",
            "docs/policy.md",
            "docs/review-result.schema.json",
            ".claude/agents/security-reviewer.md")) {
      Files.createDirectories(project.resolve(file).getParent());
      Files.copy(PROJECT.resolve(file), project.resolve(file));
    }
    String guardrails = Files.readString(PROJECT.resolve("guardrails.yaml"));
    Files.writeString(
        project.resolve("guardrails.yaml"),
        guardrails.replace("  independent:\n", "  independent:\n" + guardrailsExtra));
    Path defects = Files.createDirectories(project.resolve("examples/defects"));
    Files.writeString(defects.resolve("results.json"), "{\"cases\":{\"q\":{\"defect\":{}}}}");
    Path src = Files.createDirectories(defects.resolve("q/src/main/java/a/service"));
    Files.writeString(
        src.resolve("Q.java"),
        "class Q {\n  Object q(Connection c) { return c.createStatement(); }\n}\n");
    Files.createDirectories(defects.resolve("q/fix/src/main/java/a/service"));
    Files.writeString(defects.resolve("q/fix/src/main/java/a/service/Q.java"), "class Q {}\n");
    Files.writeString(defects.resolve("q/case.json"), "{\"reviewer\":\"" + owner + "\"}");
    Path other =
        Files.createDirectories(project.resolve("reference/order-service/examples/defects"));
    Files.writeString(other.resolve("results.json"), "{\"cases\":{}}");
    return project;
  }

  private static int command(
      Path project, ModelClient.Transport model, Map<String, String> variables, String... args)
      throws Exception {
    PrintStream original = System.out;
    try {
      System.setOut(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
      return ReviewCli.run(
          project,
          args,
          new ByteArrayInputStream(new byte[0]),
          new ReviewCli.Env(
              (p, t, r, l, d) -> {},
              "",
              "",
              Duration.ofMinutes(1),
              project.resolve("target/logs"),
              "",
              "",
              "",
              variables,
              model));
    } finally {
      System.setOut(original);
    }
  }

  @Test
  void theMiniProjectRuns(@TempDir Path dir) throws Exception {
    Path project = miniProject(dir, "security-reviewer", "");
    ScriptedModel model = new ScriptedModel();
    assertThat(
            command(
                project, model, VARIABLES, "recall", "--run", "--out", dir.resolve("o").toString()))
        .isZero();
    assertThat(model.users).hasSize(2);
  }

  /** An endpoint the checkout chose is refused until the person says they checked it. */
  @Test
  void aConfiguredEndpointNeedsTrustEndpoints(@TempDir Path dir) throws Exception {
    Path project =
        miniProject(dir, "security-reviewer", "    base_url: https://models.example.invalid\n");
    ScriptedModel model = new ScriptedModel();
    assertThat(
            command(
                project, model, VARIABLES, "recall", "--run", "--out", dir.resolve("a").toString()))
        .isEqualTo(2);
    assertThat(model.users).isEmpty();
    assertThat(
            command(
                project,
                model,
                VARIABLES,
                "recall",
                "--run",
                "--trust-endpoints",
                "--out",
                dir.resolve("b").toString()))
        .isZero();
    assertThat(model.users).hasSize(2);
  }

  /** --trust-endpoints is about endpoints: it never lets a run happen in CI. */
  @Test
  void trustEndpointsNeverOverridesTheCiRefusal(@TempDir Path dir) throws Exception {
    Path project =
        miniProject(dir, "security-reviewer", "    base_url: https://models.example.invalid\n");
    ScriptedModel model = new ScriptedModel();
    Map<String, String> ci = new java.util.HashMap<>(VARIABLES);
    ci.put("CI", "true");
    assertThat(
            command(
                project,
                model,
                ci,
                "recall",
                "--run",
                "--trust-endpoints",
                "--out",
                dir.resolve("o").toString()))
        .isEqualTo(2);
    assertThat(
            command(
                miniProject(dir.resolve("plain"), "security-reviewer", ""),
                model,
                ci,
                "recall",
                "--run",
                "--trust-endpoints",
                "--out",
                dir.resolve("p").toString()))
        .isEqualTo(2);
    assertThat(model.users).isEmpty();
  }

  /** The command, not only the check: a bad owner stops the run before anything is sent. */
  @Test
  void aCaseWithABadOwnerStopsTheRun(@TempDir Path dir) throws Exception {
    Path project = miniProject(dir, "../../../../x", "");
    ScriptedModel model = new ScriptedModel();
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            command(
                project, model, VARIABLES, "recall", "--run", "--out", dir.resolve("o").toString()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("is not a reviewer");
    assertThat(model.users).isEmpty();
  }

  private static void link(Path link, Path target) {
    try {
      Files.createSymbolicLink(link, target);
    } catch (UnsupportedOperationException | IOException e) {
      assumeTrue(false, "no symbolic links here");
    }
  }

  @Test
  void aCaseDirectoryThatIsALinkIsRefused(@TempDir Path dir) throws Exception {
    Path project = miniProject(dir, "security-reviewer", "");
    Path elsewhere = dir.resolve("elsewhere");
    Files.move(project.resolve("examples/defects/q"), elsewhere);
    link(project.resolve("examples/defects/q"), elsewhere);
    ScriptedModel model = new ScriptedModel();
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            command(
                project, model, VARIABLES, "recall", "--run", "--out", dir.resolve("o").toString()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("symbolic link");
    assertThat(model.users).isEmpty();
  }

  /** fix/ as a link to another directory with a src/ would bring that directory's files. */
  @Test
  void aLinkBetweenTheCaseAndItsFilesIsRefused(@TempDir Path dir) throws Exception {
    Path project = miniProject(dir, "security-reviewer", "");
    Path outside = Files.createDirectories(dir.resolve("outside/src/main"));
    Files.writeString(outside.resolve("secret.txt"), "secret\n");
    Path fix = project.resolve("examples/defects/q/fix");
    try (var walk = Files.walk(fix)) {
      for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.delete(p);
      }
    }
    link(fix, dir.resolve("outside"));
    ScriptedModel model = new ScriptedModel();
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            command(
                project, model, VARIABLES, "recall", "--run", "--out", dir.resolve("o").toString()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("symbolic link");
    assertThat(model.users).isEmpty();
  }

  /** What a person reads before --trust-endpoints cannot be rewritten by the configuration. */
  @Test
  void theSentToLineCannotBeSpoofed() {
    List<String> tricks =
        List.of(
            "\u001b[1A\u001b[2K", // ESC: move up, clear the line
            "\r", // carriage return: overwrite from the start
            "\u0007\b", // bell, backspace
            "\u007f", // DEL
            "\u009b31m", // 8-bit CSI
            "\u202eIPA", // right-to-left override
            "\u200b", // zero-width space
            "\u0430"); // Cyrillic a, a lookalike of a Latin one
    for (String trick : tricks) {
      ModelClient.Settings command =
          new ModelClient.Settings(
              "command",
              "m",
              "",
              "",
              "high",
              1000,
              List.of("sh", "-c", "x" + trick + "y"),
              Duration.ofMinutes(1));
      ModelClient.Settings url =
          new ModelClient.Settings(
              "openai",
              "m",
              "https://" + trick + "nthropic.com/v1",
              "k",
              "high",
              1000,
              List.of(),
              Duration.ofMinutes(1));
      for (String shown : List.of(ReviewerRecall.endpoint(command), ReviewerRecall.endpoint(url))) {
        assertThat(shown.chars()).as(shown).allMatch(c -> c >= 0x20 && c <= 0x7e);
      }
      assertThat(ReviewerRecall.endpoint(command)).startsWith("the command [\"sh\",\"-c\",");
    }
    assertThat(ReviewerRecall.printable("https://\u0430nthropic.com"))
        .isEqualTo("https://\\u0430nthropic.com");
    assertThat(ReviewerRecall.printable("\u009b")).isEqualTo("\\u009b");
  }

  /** The estimate cleans up its copy of the cases. */
  @Test
  void theEstimateLeavesNoCopyBehind(@TempDir Path tmp) throws Exception {
    assumeCases();
    System.setProperty("review.recall.tmpdir", tmp.toString());
    try {
      assertThat(command(new ScriptedModel(), VARIABLES, "recall", "--case", SQL)).isZero();
    } finally {
      System.clearProperty("review.recall.tmpdir");
    }
    try (var left = Files.list(tmp)) {
      assertThat(left).isEmpty();
    }
  }

  /** A provider error that quotes the key never reaches the results. */
  @Test
  void theKeyNeverReachesTheResults(@TempDir Path dir) throws Exception {
    assumeCases();
    ModelClient.Transport leaky =
        (uri, headers, body, timeout) ->
            new ModelClient.Response(401, "{\"error\":\"bad key test-key\"}");
    Path out = dir.resolve("o");
    assertThat(command(leaky, VARIABLES, "recall", "--run", "--case", SQL, "--out", out.toString()))
        .isZero();
    JsonNode recall = JSON.readTree(Files.readString(out.resolve("recall.json")));
    assertThat(recall.at("/reviews/0/status").asString()).isEqualTo("failed");
    assertThat(Files.readString(out.resolve("recall.json"))).doesNotContain("test-key");
    assertThat(Files.readString(out.resolve("RECALL.md"))).doesNotContain("test-key");
  }

  /** A linked directory in the project would put a file from outside it into the diff. */
  @Test
  void aBaseFileReachedThroughALinkIsRefused(@TempDir Path dir) throws Exception {
    Path project = miniProject(dir, "security-reviewer", "");
    Path outside = Files.createDirectories(dir.resolve("outside"));
    Files.writeString(outside.resolve("Q.java"), "secret\n");
    Path service = project.resolve("src/main/java/a/service");
    Files.createDirectories(service.getParent());
    link(service, outside);
    ScriptedModel model = new ScriptedModel();
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            command(
                project, model, VARIABLES, "recall", "--run", "--out", dir.resolve("o").toString()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("symbolic link");
    assertThat(model.users).isEmpty();
  }

  @Test
  void aSuiteReachedThroughALinkIsRefused(@TempDir Path dir) throws Exception {
    Path project = miniProject(dir, "security-reviewer", "");
    Path elsewhere = dir.resolve("elsewhere");
    Files.move(project.resolve("examples/defects"), elsewhere);
    link(project.resolve("examples/defects"), elsewhere);
    ScriptedModel model = new ScriptedModel();
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            command(
                project, model, VARIABLES, "recall", "--run", "--out", dir.resolve("o").toString()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("symbolic link");
    assertThat(model.users).isEmpty();
  }

  /** An agent file that links to another reviewer's would send that reviewer's role. */
  @Test
  void anOwnerWhoseAgentIsALinkIsRefused(@TempDir Path dir) throws Exception {
    Path project = miniProject(dir, "x-reviewer", "");
    link(
        project.resolve(".claude/agents/x-reviewer.md"),
        project.resolve(".claude/agents/security-reviewer.md"));
    ScriptedModel model = new ScriptedModel();
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            command(
                project, model, VARIABLES, "recall", "--run", "--out", dir.resolve("o").toString()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("is not a reviewer");
    assertThat(model.users).isEmpty();
  }

  /** Every level above the files counts: the order-service suite, and the project's src/ itself. */
  @Test
  void theOrderServiceSuiteReachedThroughALinkIsRefused(@TempDir Path dir) throws Exception {
    Path project = miniProject(dir, "security-reviewer", "");
    Path elsewhere = dir.resolve("elsewhere");
    Files.move(project.resolve("reference/order-service"), elsewhere);
    link(project.resolve("reference/order-service"), elsewhere);
    ScriptedModel model = new ScriptedModel();
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            command(
                project, model, VARIABLES, "recall", "--run", "--out", dir.resolve("o").toString()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("symbolic link");
    assertThat(model.users).isEmpty();
  }

  @Test
  void aProjectSrcThatIsALinkIsRefused(@TempDir Path dir) throws Exception {
    Path project = miniProject(dir, "security-reviewer", "");
    Path outside = Files.createDirectories(dir.resolve("outside/src/main/java/a/service"));
    Files.writeString(outside.resolve("Q.java"), "secret\n");
    link(project.resolve("src"), dir.resolve("outside/src"));
    ScriptedModel model = new ScriptedModel();
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            command(
                project, model, VARIABLES, "recall", "--run", "--out", dir.resolve("o").toString()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("symbolic link");
    assertThat(model.users).isEmpty();
  }

  /** The estimate really works where review.recall.tmpdir says: a file there makes it fail. */
  @Test
  void theEstimateUsesTheConfiguredTemporaryRoot(@TempDir Path tmp) throws Exception {
    assumeCases();
    Path notADirectory = Files.writeString(tmp.resolve("file"), "x");
    System.setProperty("review.recall.tmpdir", notADirectory.toString());
    try {
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> command(new ScriptedModel(), VARIABLES, "recall", "--case", SQL))
          .isInstanceOf(IOException.class);
    } finally {
      System.clearProperty("review.recall.tmpdir");
    }
  }

  @Test
  void printableKeepsExactlyPrintableAscii() {
    assertThat(ReviewerRecall.printable("a\u001fb c~\u007f")).isEqualTo("a\\u001fb c~\\u007f");
    assertThat(ReviewerRecall.printable(" !~")).isEqualTo(" !~");
  }
}
