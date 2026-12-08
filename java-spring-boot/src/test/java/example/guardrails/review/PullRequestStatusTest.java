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
    assertThat(comment(plan)).as("this repository's registry").contains(advisory);
    JsonNode enforce =
        registry(read("guardrails.yaml").replace("policy_mode: advisory", "policy_mode: enforce"));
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
            "pipe | cell");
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
        .contains("- `two lines - injected item`");
    assertThat(PullRequestStatus.code("")).isEqualTo("``");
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
        .contains("### Risk tier: very low");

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
    for (Path workflow :
        List.of(
            Path.of(".github/workflows/review.yml"), Path.of("../.github/workflows/review.yml"))) {
      if (!Files.isRegularFile(workflow)) {
        continue; // the monorepo copy exists only in the framework repository
      }
      String text = Files.readString(workflow, StandardCharsets.UTF_8);
      String job =
          text.substring(text.indexOf("\n  risk-tier:\n"), text.indexOf("\n  ai-review:\n"));
      assertThat(job)
          .as(workflow.toString())
          .contains("pull-requests: write")
          .contains("ref: ${{ github.event.pull_request.base.sha }}")
          .contains("tools/review/review.sh pr-status")
          .contains("--project \"$GITHUB_WORKSPACE/pr")
          .contains("startswith(\"" + PullRequestStatus.MARKER + "\")")
          .contains("^risk:(very-low|low|medium|high|critical)$")
          .doesNotContainPattern("(?m)^\\s*cache:");
    }
  }
}
