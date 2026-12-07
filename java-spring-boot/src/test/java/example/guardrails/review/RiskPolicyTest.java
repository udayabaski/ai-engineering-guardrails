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

  /** The registry with policy_mode set to enforce. */
  private static RiskPolicy enforcing() {
    JsonNode copy = REGISTRY.deepCopy();
    ((ObjectNode) copy.at("/review")).put("policy_mode", "enforce");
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
    void oneLineKafkaOffsetChangeIsHighWhileAHugeDocChangeIsVeryLow() {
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
      // Documentation size does not escalate on its own when every file is allowlisted... but the
      // large-change rule still applies: a reviewer must see a 3,000-line change.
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
    void testsAndRecordedReviewsNeedACodeOwnerButAreNotCriticalOnTheirOwn() {
      assertThat(plan(file("src/test/java/a/OrderServiceTest.java", "  @Test")).risk())
          .isEqualTo(Risk.LOW);
      assertThat(
              plan(file("reference/order-service/src/test/java/a/OrderApiTest.java", "  @Test"))
                  .risk())
          .isEqualTo(Risk.LOW);
      assertThat(plan(file(".reviews/security-reviewer.json", "{}")).risk()).isEqualTo(Risk.LOW);
      // ...but the architecture rules are a gate.
      assertThat(plan(file("src/test/java/a/ArchitectureTest.java", "  @ArchTest")).risk())
          .isEqualTo(Risk.CRITICAL);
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
      Result result = new RiskPolicy(REGISTRY).check(high, "", "author", HEAD, "", Path.of("."));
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

    private static final String COMPLETE =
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
    void aLinkToAMissingFileOrOutsideTheDirectoryDoesNotCount(@TempDir Path project)
        throws IOException {
      Files.createDirectories(project.resolve("docs/proposals"));
      assertThat(check(project, "docs/proposals/absent.md").missing())
          .anyMatch(m -> m.contains("does not exist"));
      Files.writeString(project.resolve("elsewhere.md"), COMPLETE);
      assertThat(check(project, "other/docs/proposals/../../elsewhere.md").passed()).isFalse();
    }
  }
}
