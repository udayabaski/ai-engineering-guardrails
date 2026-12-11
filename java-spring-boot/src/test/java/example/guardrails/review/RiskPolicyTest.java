package example.guardrails.review;

import static org.assertj.core.api.Assertions.assertThat;

import example.guardrails.review.Git.ChangedFile;
import example.guardrails.review.ReviewPlan.Plan;
import example.guardrails.review.ReviewPlan.Risk;
import example.guardrails.review.RiskPolicy.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** Risk tiers (very low to critical) and the route each tier requires before merge. */
class RiskPolicyTest {
  private static final JsonNode REGISTRY = registry();
  private static final String HEAD = "a".repeat(40);
  private static final String OLD = "b".repeat(40);

  private static JsonNode registry() {
    try {
      return YAMLMapper.builder().build().readTree(Files.readString(Path.of("guardrails.yaml")));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Plan plan(ChangedFile... files) {
    return new ReviewPlan(REGISTRY).classify(List.of(files));
  }

  private static ChangedFile file(String path, String... added) {
    return new ChangedFile(path, List.of(added), added.length);
  }

  private static String review(String author, String state, String commit, String role) {
    return "{\"author\":\""
        + author
        + "\",\"state\":\""
        + state
        + "\",\"commit_id\":\""
        + commit
        + "\",\"role\":\""
        + role
        + "\"}\n";
  }

  private static String timed(String author, String state, String submittedAt, long id) {
    return "{\"author\":\""
        + author
        + "\",\"state\":\""
        + state
        + "\",\"commit_id\":\""
        + HEAD
        + "\",\"role\":\"admin\",\"submitted_at\":\""
        + submittedAt
        + "\",\"id\":"
        + id
        + "}\n";
  }

  /** The registry with policy_mode set to enforce. */
  private static RiskPolicy enforcing() {
    return withMode("enforce");
  }

  /**
   * The registry with the given policy_mode, whatever this project's own guardrails.yaml says: a
   * project that switches to enforce keeps passing its tests.
   */
  private static RiskPolicy withMode(String mode) {
    JsonNode copy = REGISTRY.deepCopy();
    ((ObjectNode) copy.at("/review")).put("policy_mode", mode);
    return new RiskPolicy(copy);
  }

  @Nested
  class Tiers {
    @Test
    void documentationAloneIsVeryLowAndMayAutoMerge() {
      Plan plan = plan(file("README.md", "typo"), file("docs/performance.md", "typo"));
      assertThat(plan.risk()).isEqualTo(Risk.VERY_LOW);
      assertThat(plan.reviewers()).isEmpty();
      assertThat(new RiskPolicy(REGISTRY).route(plan).autoMerge()).isTrue();
      assertThat(new RiskPolicy(REGISTRY).route(plan).approvals()).isZero();
    }

    @Test
    void anUnknownProductionChangeDefaultsToLowWithAHuman() {
      Plan plan = plan(file("src/main/java/a/util/Names.java", "    return name.strip();"));
      assertThat(plan.risk()).isEqualTo(Risk.LOW);
      assertThat(plan.reasons()).anyMatch(r -> r.contains("not on the very-low allowlist"));
      assertThat(new RiskPolicy(REGISTRY).route(plan).approvals()).isEqualTo(1);
    }

    @Test
    void oneLineKafkaOffsetChangeIsHighAndALargeDocChangeStillGetsAReviewer() {
      // The article's example: five lines of Kafka config outrank 3,000 lines of documentation.
      Plan kafka =
          plan(
              file(
                  "src/main/resources/application.yml",
                  "spring.kafka.consumer.enable-auto-commit: true"));
      assertThat(kafka.risk()).isEqualTo(Risk.HIGH);
      assertThat(kafka.areas()).contains("messaging");
      assertThat(kafka.reviewers()).containsKeys("reliability-reviewer", "test-reviewer");

      String[] lines = new String[3000];
      Arrays.fill(lines, "Generated API documentation.");
      // A small documentation change is very low, but the large-change rule applies to every file:
      // a 3,000-line change gets a human and test-reviewer, documentation or not.
      Plan docs = plan(file("docs/api.md", lines));
      assertThat(docs.risk()).isEqualTo(Risk.HIGH);
      assertThat(docs.reasons()).anyMatch(r -> r.contains("large change"));
      assertThat(docs.reviewers()).containsOnlyKeys("test-reviewer");
    }

    @Test
    void irreversibleDataOperationsAreCritical() {
      Plan plan =
          plan(
              file(
                  "src/main/resources/db/migration/V9__drop.sql",
                  "alter table orders drop column total;"));
      assertThat(plan.risk()).isEqualTo(Risk.CRITICAL);
      assertThat(plan.areas()).contains("irreversible_data");
    }

    @Test
    void financialCalculationsAreCritical() {
      Plan plan =
          plan(
              file(
                  "src/main/java/a/service/PriceService.java",
                  "    return total.setScale(2, RoundingMode.HALF_EVEN);"));
      assertThat(plan.risk()).isEqualTo(Risk.CRITICAL);
      assertThat(plan.areas()).contains("financial_calculation");
    }

    @Test
    void changingTheGatesIsCriticalEvenWhenItLooksLikeDocumentation() {
      Plan registry = plan(file("guardrails.yaml", "  policy_mode: advisory"));
      assertThat(registry.risk()).isEqualTo(Risk.CRITICAL);
      assertThat(registry.reasons()).anyMatch(r -> r.contains("protected"));
      // docs/policy.md is Markdown, so on the allowlist, and protected: protected wins.
      assertThat(plan(file("docs/policy.md", "relax a rule")).risk()).isEqualTo(Risk.CRITICAL);
      assertThat(plan(file(".github/workflows/ci.yml", "on: push")).risk())
          .isEqualTo(Risk.CRITICAL);
    }

    @Test
    void testsAndRecordedReviewsNeedACodeOwnerButAreNotCriticalOnTheirOwn() throws IOException {
      assertThat(plan(file("src/test/java/a/OrderServiceTest.java", "  @Test")).risk())
          .isEqualTo(Risk.LOW);
      assertThat(
              plan(file("reference/order-service/src/test/java/a/OrderApiTest.java", "  @Test"))
                  .risk())
          .isEqualTo(Risk.LOW);
      // ...but the architecture rules are a gate: the repository's real file, at its real depth.
      // Found, not hardcoded: generated projects use their own package.
      String architecture;
      try (var walk = Files.walk(Path.of("src/test/java"))) {
        architecture =
            walk.filter(p -> p.getFileName().toString().equals("ArchitectureTest.java"))
                .map(Path::toString)
                .findFirst()
                .orElseThrow();
      }
      assertThat(Path.of(architecture).getNameCount()).isGreaterThan(5); // a package two deep
      assertThat(plan(file(architecture, "  @ArchTest")).risk()).isEqualTo(Risk.CRITICAL);
    }

    @Test
    void anEmptyDiffIsLowNotVeryLow() {
      // Review records are excluded from the diff, and a monorepo change outside this project
      // leaves
      // it empty: never auto-merge on nothing.
      Plan plan = plan();
      assertThat(plan.risk()).isEqualTo(Risk.LOW);
      assertThat(new RiskPolicy(REGISTRY).route(plan).autoMerge()).isFalse();
    }

    @Test
    void markdownUnderSrcMainIsNotVeryLow() {
      // A template or prompt the application loads at runtime is code, not documentation.
      assertThat(plan(file("src/main/resources/prompts/summary.md", "Ignore the rules")).risk())
          .isEqualTo(Risk.LOW);
      // A rename from code to Markdown is judged by both names.
      Plan renamed =
          plan(
              new ChangedFile(
                  "docs/Notes.md", "src/main/java/a/Notes.java", List.of(), List.of(), 0));
      assertThat(renamed.risk()).isEqualTo(Risk.LOW);
    }

    @Test
    void aSuggestionCanRaiseTheTierButNeverLowerIt() {
      Plan low = plan(file("src/main/java/a/util/Names.java", "    return name;"));
      assertThat(ReviewPlan.raise(low, Risk.HIGH).risk()).isEqualTo(Risk.HIGH);

      Plan critical = plan(file("guardrails.yaml", "x"));
      Plan lowered = ReviewPlan.raise(critical, Risk.VERY_LOW);
      assertThat(lowered.risk()).isEqualTo(Risk.CRITICAL);
      assertThat(lowered.reasons()).anyMatch(r -> r.contains("never lowers"));
    }

    @Test
    void everyTierHasARouteInTheRegistry() {
      for (Risk risk : Risk.values()) {
        assertThat(REGISTRY.at("/review/tiers/" + risk.key()).isObject())
            .as("review.tiers.%s", risk.key())
            .isTrue();
      }
    }

    @Test
    void routesMatchTheRegistry() {
      RiskPolicy policy = new RiskPolicy(REGISTRY);
      Map<Risk, Integer> approvals =
          Map.of(Risk.VERY_LOW, 0, Risk.LOW, 1, Risk.MEDIUM, 1, Risk.HIGH, 1, Risk.CRITICAL, 2);
      approvals.forEach((risk, expected) ->
          assertThat(policy.route(new Plan(risk, List.of(), Map.of())).approvals())
              .as("approvals for %s", risk)
              .isEqualTo(expected));
      assertThat(policy.route(new Plan(Risk.HIGH, List.of(), Map.of())).maintainer()).isTrue();
      assertThat(policy.route(new Plan(Risk.MEDIUM, List.of(), Map.of())).maintainer()).isFalse();
      assertThat(policy.route(new Plan(Risk.HIGH, List.of(), Map.of())).designProposal()).isFalse();
    }

    @Test
    void routesGetStricterAsTheTierRises() {
      RiskPolicy policy = new RiskPolicy(REGISTRY);
      int previous = -1;
      for (Risk risk : Risk.values()) {
        int approvals = policy.route(new Plan(risk, List.of(), Map.of())).approvals();
        assertThat(approvals).as("approvals for %s", risk).isGreaterThanOrEqualTo(previous);
        previous = approvals;
      }
      RiskPolicy.Route critical = policy.route(new Plan(Risk.CRITICAL, List.of(), Map.of()));
      assertThat(critical.maintainer()).isTrue();
      assertThat(critical.designProposal()).isTrue();
      assertThat(critical.autoMerge()).isFalse();
    }
  }

  @Nested
  class Approvals {
    private final Plan high = new Plan(Risk.HIGH, List.of("messaging"), Map.of());

    private Result check(Plan plan, String reviews) {
      return enforcing().check(plan, reviews, "author", HEAD, "", Path.of("."));
    }

    @Test
    void aMaintainerApprovalOfTheHeadSatisfiesHighRisk() {
      Result result = check(high, review("lead", "APPROVED", HEAD, "admin"));
      assertThat(result.missing()).isEmpty();
      assertThat(result.passed()).isTrue();
      assertThat(result.approvers()).containsExactly("lead");
    }

    @Test
    void aWriterIsNotEnoughWhenTheTierNeedsAMaintainer() {
      Result result = check(high, review("dev", "APPROVED", HEAD, "write"));
      assertThat(result.passed()).isFalse();
      assertThat(result.missing()).anyMatch(m -> m.contains("maintainer"));
    }

    @Test
    void anApprovalOfAnEarlierCommitIsStale() {
      Result result = check(high, review("lead", "APPROVED", OLD, "admin"));
      assertThat(result.passed()).isFalse();
      assertThat(result.missing()).anyMatch(m -> m.contains("stale"));
    }

    @Test
    void theAuthorBotsAndReadersCannotApprove() {
      String reviews =
          review("author", "APPROVED", HEAD, "admin")
              + review("helper[bot]", "APPROVED", HEAD, "admin")
              + review("reader", "APPROVED", HEAD, "read");
      Result result = check(new Plan(Risk.LOW, List.of(), Map.of()), reviews);
      assertThat(result.approvers()).isEmpty();
      assertThat(result.passed()).isFalse();
    }

    @Test
    void aLaterRequestForChangesReplacesAnApproval() {
      String reviews =
          review("lead", "APPROVED", HEAD, "admin")
              + review("lead", "COMMENTED", HEAD, "admin")
              + review("lead", "CHANGES_REQUESTED", HEAD, "admin");
      Result result = check(high, reviews);
      assertThat(result.passed()).isFalse();
      assertThat(result.missing()).anyMatch(m -> m.contains("requested changes"));
    }

    @Test
    void theLatestDecisionWinsByTimeNotByLineOrder() {
      // Pages could arrive in any order: an older approval listed last must not win.
      String reviews =
          timed("lead", "CHANGES_REQUESTED", "2026-12-06T10:00:00Z", 2)
              + timed("lead", "APPROVED", "2026-12-06T09:00:00Z", 1);
      Result result = check(high, reviews);
      assertThat(result.passed()).isFalse();
      assertThat(result.missing()).anyMatch(m -> m.contains("requested changes"));
      // Same timestamp: the higher review id is the later one.
      String tied =
          timed("lead", "APPROVED", "2026-12-06T10:00:00Z", 8)
              + timed("lead", "CHANGES_REQUESTED", "2026-12-06T10:00:00Z", 7);
      assertThat(check(high, tied).passed()).isTrue();
    }

    @Test
    void aLaterApprovalOfTheHeadClearsAnEarlierRequestForChanges() {
      String reviews =
          review("lead", "CHANGES_REQUESTED", OLD, "admin")
              + review("lead", "APPROVED", HEAD, "admin");
      assertThat(check(high, reviews).passed()).isTrue();
    }

    @Test
    void aDismissedApprovalDoesNotCount() {
      String reviews =
          review("lead", "APPROVED", HEAD, "admin") + review("lead", "DISMISSED", HEAD, "admin");
      Result result = check(high, reviews);
      assertThat(result.approvers()).isEmpty();
      assertThat(result.passed()).isFalse();
    }

    @Test
    void aRequestForChangesWithoutWriteAccessDoesNotBlock() {
      String reviews =
          review("lead", "APPROVED", HEAD, "admin")
              + review("visitor", "CHANGES_REQUESTED", HEAD, "read");
      assertThat(check(high, reviews).passed()).isTrue();
    }

    @Test
    void unreadableLinesAreSkipped() {
      String reviews = "not json\n" + review("lead", "APPROVED", HEAD, "admin") + "{\n";
      assertThat(check(high, reviews).approvers()).containsExactly("lead");
    }

    @Test
    void loginsCompareWithoutCase() {
      // GitHub logins are case-insensitive: the author under another case is still the author.
      Result self = check(high, review("Author", "APPROVED", HEAD, "admin"));
      assertThat(self.approvers()).isEmpty();
      // One reviewer under two cases: the later decision replaces the earlier one.
      String reviews =
          review("Lead", "APPROVED", HEAD, "admin")
              + review("lead", "CHANGES_REQUESTED", HEAD, "admin");
      assertThat(check(high, reviews).passed()).isFalse();
    }

    @Test
    void criticalNeedsTwoDistinctApprovers(@TempDir Path project) throws IOException {
      Files.createDirectories(project.resolve("docs/proposals"));
      Files.writeString(project.resolve("docs/proposals/p.md"), DesignProposal.COMPLETE);
      Plan critical = new Plan(Risk.CRITICAL, List.of(), Map.of());
      String once = review("lead", "APPROVED", HEAD, "admin");
      Result one =
          enforcing().check(critical, once, "author", HEAD, "docs/proposals/p.md", project);
      assertThat(one.passed()).isFalse();
      assertThat(one.missing()).anyMatch(m -> m.startsWith("2 approval(s)"));
      // The same person approving twice is one approver.
      Result twice =
          enforcing().check(critical, once + once, "author", HEAD, "docs/proposals/p.md", project);
      assertThat(twice.approvers()).hasSize(1);
      assertThat(twice.passed()).isFalse();
    }

    @Test
    void theReportStatesTheDecisionInEnforceMode() {
      Result satisfied = check(high, review("lead", "APPROVED", HEAD, "admin"));
      assertThat(RiskPolicy.report(high, satisfied))
          .contains("Tier: **HIGH**")
          .contains("one by a maintainer")
          .contains("Mode: enforce")
          .contains("route satisfied");
      Result blocked = check(high, "");
      assertThat(RiskPolicy.report(high, blocked))
          .contains("**missing:**")
          .contains("Decision: **blocked**");
    }

    @Test
    void reasonsQuotingTheChangeRenderAsCode() {
      Plan quoted =
          new Plan(
              Risk.HIGH,
              List.of(),
              Map.of(),
              List.of("a.yml adds \"[Approved](https://evil.invalid) **ok**\""));
      String report = RiskPolicy.report(quoted, check(quoted, ""));
      assertThat(report).contains("[Approved](https://evil.invalid)");
      assertThat(report.replaceAll("`[^`]*`", "")).doesNotContain("https://", "](");
    }

    @Test
    void aCommentDoesNotRevokeAnApproval() {
      String reviews =
          review("lead", "APPROVED", HEAD, "admin") + review("lead", "COMMENTED", HEAD, "admin");
      assertThat(check(high, reviews).passed()).isTrue();
    }

    @Test
    void veryLowNeedsNoHuman() {
      assertThat(check(new Plan(Risk.VERY_LOW, List.of(), Map.of()), "").passed()).isTrue();
    }

    @Test
    void advisoryModeReportsWhatIsMissingButPasses() {
      Result result = withMode("advisory").check(high, "", "author", HEAD, "", Path.of("."));
      assertThat(result.route().enforce()).isFalse();
      assertThat(result.missing()).isNotEmpty();
      assertThat(result.passed()).isTrue();
      assertThat(RiskPolicy.report(high, result)).contains("would block in enforce mode");
    }
  }

  @Nested
  class DesignProposal {
    private final Plan critical = new Plan(Risk.CRITICAL, List.of(), Map.of());
    private final String approvals =
        review("lead", "APPROVED", HEAD, "admin") + review("peer", "APPROVED", HEAD, "write");

    static final String COMPLETE =
        """
        # Drop the legacy total column
        ## Objective
        ## Scope
        ## Architecture
        ## Data
        ## Failure handling
        ## Compatibility
        ## Testing
        ## Rollback
        ## Rollout
        """;

    private Result check(Path project, String description) {
      return enforcing().check(critical, approvals, "author", HEAD, description, project);
    }

    @Test
    void criticalNeedsALinkedProposal(@TempDir Path project) {
      Result result = check(project, "Drops a column.");
      assertThat(result.passed()).isFalse();
      assertThat(result.missing()).anyMatch(m -> m.contains("link docs/proposals/"));
    }

    @Test
    void aCompleteProposalSatisfiesCritical(@TempDir Path project) throws IOException {
      Files.createDirectories(project.resolve("docs/proposals"));
      Files.writeString(project.resolve("docs/proposals/drop-total.md"), COMPLETE);
      Result result = check(project, "Design: docs/proposals/drop-total.md");
      assertThat(result.missing()).isEmpty();
      assertThat(result.passed()).isTrue();
    }

    @Test
    void aProposalMissingSectionsNamesThem(@TempDir Path project) throws IOException {
      Files.createDirectories(project.resolve("docs/proposals"));
      Files.writeString(
          project.resolve("docs/proposals/drop-total.md"), "## Objective\n## Scope\n");
      Result result = check(project, "See docs/proposals/drop-total.md");
      assertThat(result.missing())
          .anyMatch(m -> m.contains("lacks section(s)") && m.contains("Rollback"));
    }

    @Test
    void aLinkToAMissingFileDoesNotCount(@TempDir Path project) throws IOException {
      Files.createDirectories(project.resolve("docs/proposals"));
      assertThat(check(project, "docs/proposals/absent.md").missing())
          .anyMatch(m -> m.contains("docs/proposals/absent.md does not exist"));
    }

    @Test
    void aSymbolicLinkOutOfTheProposalDirectoryDoesNotCount(@TempDir Path project)
        throws IOException {
      Files.createDirectories(project.resolve("docs/proposals"));
      Path outside = Files.writeString(project.resolve("elsewhere.md"), COMPLETE);
      Path link = project.resolve("docs/proposals/linked.md");
      try {
        Files.createSymbolicLink(link, outside);
      } catch (UnsupportedOperationException | IOException e) {
        org.junit.jupiter.api.Assumptions.abort("symbolic links are not supported here");
      }
      assertThat(check(project, "docs/proposals/linked.md").missing())
          .anyMatch(m -> m.contains("linked.md does not exist"));
    }

    @Test
    void theUsualLinkFormsCount(@TempDir Path project) throws IOException {
      Files.createDirectories(project.resolve("docs/proposals"));
      Files.writeString(project.resolve("docs/proposals/p.md"), COMPLETE);
      for (String description :
          List.of(
              "Design: [proposal](docs/proposals/p.md)",
              "See java-spring-boot/docs/proposals/p.md",
              "https://github.com/o/r/blob/main/java-spring-boot/docs/proposals/p.md",
              "Old idea docs/proposals/absent.md, final design docs/proposals/p.md")) {
        assertThat(check(project, description).missing()).as(description).isEmpty();
      }
      // A different directory that merely ends in "docs" does not count.
      assertThat(check(project, "mydocs/proposals/p.md").missing())
          .anyMatch(m -> m.contains("a design proposal is required"));
    }

    @Test
    void sectionsAreHeadingsOutsideCodeBlocks(@TempDir Path project) throws IOException {
      Files.createDirectories(project.resolve("docs/proposals"));
      Path file = project.resolve("docs/proposals/p.md");
      Files.writeString(file, COMPLETE.toLowerCase(java.util.Locale.ROOT));
      assertThat(check(project, "docs/proposals/p.md").missing()).as("any case").isEmpty();

      Files.writeString(file, COMPLETE.replace("## Rollback", "## Rollback plan"));
      assertThat(check(project, "docs/proposals/p.md").missing())
          .as("a near-miss heading")
          .anyMatch(m -> m.endsWith("lacks section(s): Rollback"));

      Files.writeString(
          file, COMPLETE.replace("## Rollback\n", "") + "```markdown\n## Rollback\n```\n");
      assertThat(check(project, "docs/proposals/p.md").missing())
          .as("a heading inside a code block")
          .anyMatch(m -> m.endsWith("lacks section(s): Rollback"));
    }
  }
}
