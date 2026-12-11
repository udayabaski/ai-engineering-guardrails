package example.guardrails.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import example.guardrails.review.Git.ChangedFile;
import example.guardrails.review.ReviewPlan.Plan;
import example.guardrails.review.ReviewPlan.Risk;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

class PullRequestStatusTest {
  private static final JsonNode REGISTRY = registry(read("guardrails.yaml"));
  // Built at run time: written literally they could hide source code in an editor.
  private static final String RLO = Character.toString(0x202E);
  private static final String ZWSP = Character.toString(0x200B);
  private static final String NUL = Character.toString(0);
  private static final String PRIVATE_USE = Character.toString(0xE000);
  private static final String UNASSIGNED = Character.toString(0x0378);

  private static String read(String file) {
    try {
      return Files.readString(Path.of(file));
    } catch (java.io.IOException e) {
      throw new IllegalStateException(file, e);
    }
  }

  private static JsonNode registry(String yaml) {
    return YAMLMapper.builder().build().readTree(yaml);
  }

  private static String comment(Plan plan) {
    return PullRequestStatus.comment(plan, new RiskPolicy(REGISTRY).route(plan));
  }

  private static Plan classify(ChangedFile... files) {
    return new ReviewPlan(REGISTRY).classify(List.of(files));
  }

  @Test
  void eachTierHasItsLabel() {
    assertThat(List.of(Risk.values()))
        .extracting(PullRequestStatus::label)
        .containsExactly("risk:very-low", "risk:low", "risk:medium", "risk:high", "risk:critical");
  }

  @Test
  void theCommentNamesTheTierItsRouteAndItsReviewers() {
    String veryLow = comment(classify(new ChangedFile("README.md", List.of("x"), 1)));
    assertThat(veryLow)
        .startsWith(PullRequestStatus.MARKER + "\n### Risk tier: very low\n")
        .contains("**Route:** no human approval; may merge on green checks alone\n")
        .doesNotContain("AI reviewers");

    String critical = comment(classify(new ChangedFile("pom.xml", List.of("<plugin>"), 1)));
    assertThat(critical)
        .contains("### Risk tier: critical\n")
        .contains(
            "**Route:** 2 human approvals, one by a maintainer; a design proposal; AI reviewers: ")
        .contains("`test-reviewer`")
        .contains("- `pom.xml is protected (changes the definition of success)`")
        .doesNotContain("may merge on green");
  }

  @Test
  void theModeDecidesWhetherTheCommentSaysAdvisory() {
    Plan plan = classify(new ChangedFile("go.txt", List.of("x"), 1));
    String advisory = "The risk policy is in advisory mode";
    // Each mode set explicitly, whatever this project's own guardrails.yaml says.
    String yaml = read("guardrails.yaml");
    assertThat(yaml).containsPattern("(?m)^  policy_mode: (advisory|enforce)$");
    JsonNode advise =
        registry(yaml.replaceAll("(?m)^  policy_mode: \\w+$", "  policy_mode: advisory"));
    JsonNode enforce =
        registry(yaml.replaceAll("(?m)^  policy_mode: \\w+$", "  policy_mode: enforce"));
    assertThat(PullRequestStatus.comment(plan, new RiskPolicy(advise).route(plan)))
        .contains(advisory);
    assertThat(PullRequestStatus.comment(plan, new RiskPolicy(enforce).route(plan)))
        .doesNotContain(advisory);
  }

  @Test
  void reasonsFromThePullRequestRenderAsPlainText() {
    List<String> hostile =
        List.of(
            "@octocat look `here`",
            "<img src=https://example.invalid/t.png>",
            "[click](https://example.invalid)",
            "two\nlines\r\n- injected item",
            "right" + RLO + "to-left" + ZWSP + " and " + NUL + "nul",
            "pipe | cell",
            "private" + PRIVATE_USE + "use and" + UNASSIGNED + "unassigned");
    Plan plan = new Plan(Risk.LOW, List.of(), Map.of("x-reviewer", List.of()), hostile);
    String comment = comment(plan);
    String why = comment.substring(comment.indexOf("<summary>"), comment.indexOf("</details>"));
    List<String> items = why.lines().filter(l -> l.startsWith("- ")).toList();
    assertThat(items).hasSize(hostile.size());
    for (String item : items) {
      String span = item.substring(2);
      assertThat(span).as(item).startsWith("`").endsWith("`");
      assertThat(span.substring(1, span.length() - 1)).as(item).doesNotContain("`");
    }
    assertThat(why).as("one list item per reason").doesNotContain("\n- injected");
    assertThat(comment)
        .doesNotContain(RLO)
        .doesNotContain(ZWSP)
        .doesNotContain(NUL)
        .contains("- `@octocat look 'here'`")
        .contains("- `two lines - injected item`")
        .contains("- `pipe | cell`")
        .contains("- `privateuse andunassigned`")
        .doesNotContain(PRIVATE_USE)
        .doesNotContain(UNASSIGNED);
    assertThat(PullRequestStatus.code("")).as("never an empty span").isEqualTo("` `");
    assertThat(PullRequestStatus.code(" \t a \n\n b ")).isEqualTo("`a b`");
    String nbsp = Character.toString(0x00A0);
    String narrow = Character.toString(0x202F);
    assertThat(PullRequestStatus.code("a" + nbsp + nbsp + narrow + "b" + nbsp))
        .as("no-break spaces are spaces too")
        .isEqualTo("`a b`");
  }

  @Test
  void aLongReasonIsCutBetweenCharactersNeverInsideOne() throws Exception {
    String emoji = Character.toString(0x1F600); // two UTF-16 chars
    String reason = "a".repeat(PullRequestStatus.MAX_REASON - 1) + emoji + "tail";
    String span = PullRequestStatus.code(reason);
    assertThat(span).isEqualTo("`" + "a".repeat(PullRequestStatus.MAX_REASON - 1) + emoji + "...`");
    // Encodable as UTF-8 (a lone surrogate is not): the comment file is written without failing.
    java.nio.charset.StandardCharsets.UTF_8
        .newEncoder()
        .encode(
            java.nio.CharBuffer.wrap(
                comment(new Plan(Risk.LOW, List.of(), Map.of(), List.of(reason)))));
    assertThat(PullRequestStatus.code("a".repeat(PullRequestStatus.MAX_REASON)))
        .as("exactly the limit is not cut")
        .isEqualTo("`" + "a".repeat(PullRequestStatus.MAX_REASON) + "`");
  }

  @Test
  void theHighTierRouteAndASingleReasonReadExactly() {
    java.util.Map<String, List<String>> reviewers = new java.util.TreeMap<>();
    reviewers.put("security-reviewer", List.of());
    reviewers.put("test-reviewer", List.of());
    String comment = comment(new Plan(Risk.HIGH, List.of(), reviewers, List.of("one")));
    assertThat(comment)
        .contains(
            "\n**Route:** 1 human approval, one by a maintainer; AI reviewers:"
                + " `security-reviewer`, `test-reviewer`\n")
        .contains("<summary>Why (1 reason)</summary>")
        .contains("- `one`\n");
  }

  @Test
  void manyReasonsAreCounted() {
    List<String> reasons = new ArrayList<>();
    for (int i = 0; i < PullRequestStatus.MAX_REASONS + 3; i++) {
      reasons.add("reason " + i);
    }
    String comment = comment(new Plan(Risk.HIGH, List.of(), Map.of(), reasons));
    assertThat(comment)
        .contains("<summary>Why (13 reasons)</summary>")
        .contains("- `reason 9`")
        .doesNotContain("reason 10`")
        .contains("- and 3 more\n");
  }

  @Test
  void theBaseRegistryLabelsThePullRequestsProject(@TempDir Path dir) throws Exception {
    Path trusted = Files.createDirectories(dir.resolve("trusted"));
    Path pr = Files.createDirectories(dir.resolve("pr"));
    Git git = new Git(pr);
    assumeTrue(gitAvailable(git), "git is required");
    // The base allows text notes as very low; the pull request's own registry does not.
    String base = read("guardrails.yaml");
    assertThat(base).contains("very_low_paths: [\"{,**/}*.md\"");
    Files.writeString(
        trusted.resolve("guardrails.yaml"),
        base.replace(
            "very_low_paths: [\"{,**/}*.md\"", "very_low_paths: [\"{,**/}*.txt\", \"{,**/}*.md\""));
    Files.copy(Path.of("guardrails.yaml"), pr.resolve("guardrails.yaml"));
    Files.writeString(pr.resolve("notes.txt"), "a\n");
    git.run("init", "-q", "-b", "main");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "add", "-A");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "base");
    git.run("checkout", "-q", "-b", "feature");
    Files.writeString(pr.resolve("notes.txt"), "a\nb\n");
    git.run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qam", "notes");

    Path out = dir.resolve("out");
    String[] args = {
      "pr-status", "--base", "main", "--project", pr.toString(), "--out", out.toString()
    };
    assertThat(ReviewCli.run(trusted, args, empty(), env(trusted))).isZero();
    assertThat(Files.readString(out.resolve("label"))).isEqualTo("risk:very-low\n");
    assertThat(Files.readString(out.resolve("comment.md")))
        .startsWith(PullRequestStatus.MARKER)
        .contains("### Risk tier: very low")
        .contains("**Route:** no human approval; may merge on green checks alone\n");

    Path own = dir.resolve("own");
    String[] fromPr = {"pr-status", "--base", "main", "--out", own.toString()};
    assertThat(ReviewCli.run(pr, fromPr, empty(), env(pr))).isZero();
    assertThat(Files.readString(own.resolve("label")))
        .as("the pull request's own registry would say low")
        .isEqualTo("risk:low\n");

    assertThat(
            ReviewCli.run(
                trusted,
                new String[] {"pr-status", "--base", "main", "--project", pr.toString()},
                empty(),
                env(trusted)))
        .as("--out is required")
        .isEqualTo(2);
    assertThat(
            ReviewCli.run(
                trusted,
                new String[] {"plan", "--base", "main", "--project", pr.toString()},
                empty(),
                env(trusted)))
        .as("--project stays limited to commands that read the pull request as data")
        .isEqualTo(2);
  }

  private static ReviewCli.Env env(Path project) {
    return new ReviewCli.Env(
        (p, tests, reports, log, timeout) -> {},
        "",
        "author",
        Duration.ofMinutes(1),
        project.resolve("target/logs"));
  }

  private static boolean gitAvailable(Git git) {
    try {
      git.run("--version");
      return true;
    } catch (Exception e) {
      return false;
    }
  }

  private static ByteArrayInputStream empty() {
    return new ByteArrayInputStream(new byte[0]);
  }

  @Test
  void bothWorkflowsLabelWithTheBaseHarness() throws Exception {
    String script = Files.readString(Path.of("tools/review/risk-label.sh"), StandardCharsets.UTF_8);
    assertThat(script)
        .as("the script finds the comment pr-status writes")
        .contains("marker='" + PullRequestStatus.MARKER + "'")
        .contains("^risk:(very-low|low|medium|high|critical)$");
    int checked = 0;
    for (Path workflow :
        List.of(
            Path.of(".github/workflows/review.yml"), Path.of("../.github/workflows/review.yml"))) {
      if (!Files.isRegularFile(workflow)) {
        continue; // the monorepo copy exists only in the framework repository
      }
      checked++;
      String text = Files.readString(workflow, StandardCharsets.UTF_8);
      String job =
          text.substring(text.indexOf("\n  risk-tier:\n"), text.indexOf("\n  ai-review:\n"));
      assertThat(job)
          .as(workflow.toString())
          .contains("pull-requests: write")
          .contains("ref: ${{ github.event.pull_request.base.sha }}")
          .contains(
              workflow.startsWith("..")
                  // The root copy runs the harness on PATH: the base commit's, or this repository's
                  // at the pinned commit when another repository calls it.
                  ? "GUARDRAILS_PROJECT=. review.sh pr-status"
                  : "tools/review/review.sh pr-status")
          .contains(
              workflow.startsWith("..")
                  ? "export PATH=\"$GITHUB_WORKSPACE/$HARNESS/tools/review:$PATH\""
                  : "working-directory: trusted\n")
          .contains("--project \"$GITHUB_WORKSPACE/pr")
          .contains("bash tools/review/risk-label.sh \"$OUT\"")
          .contains("HEAD_SHA: ${{ github.event.pull_request.head.sha }}")
          .containsPattern("(?m)^    continue-on-error: true$")
          .containsPattern("(?m)^        timeout-minutes: 12$")
          .containsPattern("(?m)^        timeout-minutes: 3$")
          .doesNotContainPattern("(?m)^\\s*cache:");
    }
    assertThat(checked > 0 || example.guardrails.PlatformCaller.thin())
        .as("review.yml was checked here, or CI calls the platform's")
        .isTrue();
  }
}
