package example.guardrails.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import example.guardrails.review.RoutingEvaluation.CaseResult;
import example.guardrails.review.RoutingEvaluation.ControlResult;
import example.guardrails.review.RoutingEvaluation.Results;
import example.guardrails.review.RoutingEvaluation.Route;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** The routing evaluation: diffs of seeded-defect pull requests, metrics, and recorded results. */
class RoutingEvaluationTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Path PROJECT = Path.of("").toAbsolutePath();

  private static ReviewPlan classifier() throws IOException {
    return new ReviewPlan(
        YAMLMapper.builder()
            .build()
            .readTree(Files.readString(PROJECT.resolve("guardrails.yaml"))));
  }

  /** The recorded results are what the classifier does now: a rule change must re-record them. */
  @Test
  void recordedResultsAreCurrent() throws Exception {
    assumeTrue(
        Files.isDirectory(PROJECT.resolve("examples/defects")),
        "generated projects have no seeded-defect cases");
    int status =
        ReviewCli.run(
            PROJECT,
            new String[] {"route-eval", "--check"},
            new ByteArrayInputStream(new byte[0]),
            null);
    assertThat(status).as("run tools/review/review.sh route-eval --write").isZero();
  }

  @Test
  void aNewFileIsAddedLinesUnderTheProjectPath(@TempDir Path dir) throws Exception {
    Path project = Files.createDirectories(dir.resolve("project"));
    Path overlay = Files.createDirectories(dir.resolve("case/src/main/java/a/api"));
    Files.writeString(overlay.resolve("OrderController.java"), "@RestController\nclass X {}\n");

    String diff = RoutingEvaluation.diff(project, List.of(dir.resolve("case/src")));

    List<Git.ChangedFile> files = Git.parse(diff);
    assertThat(files).hasSize(1);
    assertThat(files.getFirst().path()).isEqualTo("src/main/java/a/api/OrderController.java");
    assertThat(files.getFirst().addedLines()).contains("@RestController");
    assertThat(files.getFirst().removedLines()).isEmpty();
  }

  /** A changed file shows the lines it loses: a deleted ownership check is a removed line. */
  @Test
  void aChangedFileKeepsItsRemovedLines(@TempDir Path dir) throws Exception {
    Path project = Files.createDirectories(dir.resolve("project/src/main/java/a"));
    Files.writeString(
        project.resolve("Orders.java"), "class Orders {\n  @PreAuthorize(\"x\")\n}\n");
    Path overlay = Files.createDirectories(dir.resolve("case/src/main/java/a"));
    Files.writeString(overlay.resolve("Orders.java"), "class Orders {\n}\n");

    String diff = RoutingEvaluation.diff(dir.resolve("project"), List.of(dir.resolve("case/src")));

    Git.ChangedFile file = Git.parse(diff).getFirst();
    assertThat(file.path()).isEqualTo("src/main/java/a/Orders.java");
    assertThat(file.removedLines()).contains("  @PreAuthorize(\"x\")");
    assertThat(file.addedLines()).isEmpty();
    // And the classifier sees it: authorization is high.
    Route route = Route.of(classifier().classify(Git.parse(diff)));
    assertThat(route.tier()).isEqualTo("high");
  }

  /** The case's test directory lands under src/test, beside the fix's src. */
  @Test
  void aCaseTestOverlaysSrcTest(@TempDir Path dir) throws Exception {
    Path project = Files.createDirectories(dir.resolve("project"));
    Files.createDirectories(dir.resolve("case/fix/src/main/java/a"));
    Files.writeString(dir.resolve("case/fix/src/main/java/a/A.java"), "class A {}\n");
    Files.createDirectories(dir.resolve("case/src/test/java/a"));
    Files.writeString(dir.resolve("case/src/test/java/a/ATest.java"), "class ATest {}\n");

    String diff =
        RoutingEvaluation.diff(
            project, List.of(dir.resolve("case/fix/src"), dir.resolve("case/src/test")));

    assertThat(Git.parse(diff))
        .extracting(Git.ChangedFile::path)
        .containsExactly("src/main/java/a/A.java", "src/test/java/a/ATest.java");
  }

  @Test
  void anUnchangedFileIsNotInTheDiff(@TempDir Path dir) throws Exception {
    Path project = Files.createDirectories(dir.resolve("project/src/main/java/a"));
    Files.writeString(project.resolve("A.java"), "class A {}\n");
    Path overlay = Files.createDirectories(dir.resolve("case/src/main/java/a"));
    Files.writeString(overlay.resolve("A.java"), "class A {}\n");

    assertThat(RoutingEvaluation.diff(dir.resolve("project"), List.of(dir.resolve("case/src"))))
        .isEmpty();
  }

  @Test
  void theSplitIsStableAndRoughlyHalf() {
    assertThat(RoutingEvaluation.split("starter", "sql-injection"))
        .isEqualTo(RoutingEvaluation.split("starter", "sql-injection"));
    long holdout =
        java.util.stream.IntStream.range(0, 1000)
            .filter(i -> RoutingEvaluation.split("s", "case-" + i).equals("holdout"))
            .count();
    assertThat(holdout).isBetween(400L, 600L);
    // The suite is part of the key: the same name in two suites is two cases.
    long differ =
        java.util.stream.IntStream.range(0, 200)
            .filter(i ->
                !RoutingEvaluation.split("starter", "c" + i)
                    .equals(RoutingEvaluation.split("order-service", "c" + i)))
            .count();
    assertThat(differ).isPositive();
  }

  @Test
  void aGateCatchesOnlyOnTarget() throws Exception {
    JsonNode meta = JSON.readTree("{\"on_target\":[\"spotbugs:SQL_INJECTION_JDBC\"]}");
    assertThat(
            RoutingEvaluation.gateCaught(
                meta, JSON.readTree("{\"spotbugs\":[\"SQL_INJECTION_JDBC (A.java:3)\"]}")))
        .isTrue();
    // Off-target noise does not catch the defect.
    assertThat(
            RoutingEvaluation.gateCaught(
                meta, JSON.readTree("{\"spotbugs\":[\"EI_EXPOSE_REP2 (A.java:3)\"]}")))
        .isFalse();
    // A failing gate test always targets the defect; markers are not findings.
    assertThat(
            RoutingEvaluation.gateCaught(
                JSON.readTree("{}"), JSON.readTree("{\"repo-tests\":[\"OrderTest.x\"]}")))
        .isTrue();
    assertThat(
            RoutingEvaluation.gateCaught(
                JSON.readTree("{}"),
                JSON.readTree(
                    "{\"repo-tests\":[\"not reached\",\"not applicable\"],"
                        + "\"archunit\":[\"not run\"]}")))
        .isFalse();
    // The case test is the reviewer's evidence, not a gate, even if case.json lists it on target.
    assertThat(
            RoutingEvaluation.gateCaught(
                JSON.readTree("{\"on_target\":[\"case-test:ATest.fails\"]}"),
                JSON.readTree("{\"case-test\":[\"ATest.fails\"]}")))
        .isFalse();
    assertThat(
            RoutingEvaluation.gateCaught(
                JSON.readTree("{}"), JSON.readTree("{\"case-test\":[\"ATest.fails\"]}")))
        .isFalse();
  }

  @Test
  void theReportCountsRoutingAndTiers() {
    Route none = new Route("low", List.of());
    Route security = new Route("high", List.of("security-reviewer", "test-reviewer"));
    Results results =
        new Results(
            List.of(
                new CaseResult(
                    "a", "starter", "tune", "security", "security-reviewer", false, security, none),
                new CaseResult(
                    "b",
                    "starter",
                    "holdout",
                    "reliability",
                    "reliability-reviewer",
                    false,
                    none,
                    none),
                new CaseResult(
                    "c", "starter", "holdout", "security", "security-reviewer", true, none, none)),
            List.of(new ControlResult("k", "starter", none)));

    String md = RoutingEvaluation.markdown(results, 8);

    assertThat(md)
        .contains("| All cases | 3 | 1 (33%) | 1 (33%) | 0 | 2 | 0 | 1 | 0 |\n")
        .contains("| **No gate catches it** | 2 | 1 (50%) | 1 (50%) |")
        .contains("| No gate catches it, held out | 1 | 0 (0%) | 0 (0%) |")
        .contains("same tier in 2 of 3 cases")
        .contains("ask for 2 reviews in all, against 24")
        .contains("| starter/k | low | none |")
        .contains(
            "| starter/b | holdout | reliability-reviewer | **no** | low | none | **no** | low |");
    JsonNode json = RoutingEvaluation.json(results);
    assertThat(json.at("/cases/starter~1a/routed_to_owner").asBoolean()).isTrue();
    assertThat(json.at("/cases/starter~1b/routed_to_owner").asBoolean()).isFalse();
    assertThat(json.at("/controls/starter~1k/tier").asString()).isEqualTo("low");
  }

  @Test
  void theCheckFailsWhenEitherRecordedFileIsStaleOrMissing(@TempDir Path project) throws Exception {
    Files.createDirectories(project.resolve("examples/defects"));
    Path json = project.resolve(ReviewCli.ROUTING_JSON);
    Path md = project.resolve(ReviewCli.ROUTING_MD);
    String current = "{\"cases\":{\"a\":{\"tier\":\"low\",\"split\":\"tune\"}}}";
    Files.writeString(json, current);
    Files.writeString(md, "# Routing\n");
    assertThat(ReviewCli.routingStale(project, current, "# Routing\n")).isFalse();
    // Tree equality: key order alone is not a change.
    assertThat(
            ReviewCli.routingStale(
                project,
                "{\"cases\":{\"a\":{\"split\":\"tune\",\"tier\":\"low\"}}}",
                "# Routing\n"))
        .isFalse();
    assertThat(
            ReviewCli.routingStale(
                project,
                "{\"cases\":{\"a\":{\"tier\":\"high\",\"split\":\"tune\"}}}",
                "# Routing\n"))
        .as("routing.json stale, ROUTING.md current")
        .isTrue();
    assertThat(ReviewCli.routingStale(project, current, "# Routing, changed\n"))
        .as("ROUTING.md stale, routing.json current")
        .isTrue();
    Files.delete(md);
    assertThat(ReviewCli.routingStale(project, current, "# Routing\n"))
        .as("no ROUTING.md")
        .isTrue();
    Files.writeString(md, "# Routing\n");
    Files.delete(json);
    assertThat(ReviewCli.routingStale(project, current, "# Routing\n"))
        .as("no routing.json")
        .isTrue();
  }

  /** A case the detection harness has not run would otherwise count as "no gate catches it". */
  @Test
  void aCaseWithoutDetectionResultsIsRefused(@TempDir Path project) throws Exception {
    Path defects = Files.createDirectories(project.resolve("examples/defects"));
    Files.writeString(defects.resolve("results.json"), "{\"cases\":{}}");
    Path dir = Files.createDirectories(defects.resolve("new-case/src/main/java/a"));
    Files.writeString(dir.resolve("A.java"), "class A {}\n");
    Files.createDirectories(defects.resolve("new-case/fix/src/main/java/a"));
    Files.writeString(defects.resolve("new-case/case.json"), "{\"reviewer\":\"test-reviewer\"}");

    assertThatThrownBy(() -> RoutingEvaluation.run(project, classifier()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("starter/new-case")
        .hasMessageContaining("detect_defects.py");
  }

  @Test
  void aSuiteWithoutDetectionResultsIsRefused(@TempDir Path project) throws Exception {
    Files.createDirectories(project.resolve("examples/defects"));

    assertThatThrownBy(() -> RoutingEvaluation.run(project, classifier()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("examples/defects/results.json")
        .hasMessageContaining("detect_defects.py");
  }

  /** Without its source a case would be classified as an empty pull request. */
  @Test
  void aCaseWithoutSourceIsRefused(@TempDir Path project) throws Exception {
    Path defects = Files.createDirectories(project.resolve("examples/defects"));
    Files.writeString(defects.resolve("results.json"), "{\"cases\":{\"typo\":{\"defect\":{}}}}");
    Files.createDirectories(defects.resolve("typo/scr/main"));
    Files.writeString(defects.resolve("typo/case.json"), "{}");

    assertThatThrownBy(() -> RoutingEvaluation.run(project, classifier()))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("starter/typo has no src/ directory");
  }

  /** A file whose content is unchanged is not part of the change, whatever its mode. */
  @Test
  void aModeOnlyChangeIsNotInTheDiff(@TempDir Path dir) throws Exception {
    Path project = Files.createDirectories(dir.resolve("project/src/main/java/a"));
    Files.writeString(project.resolve("A.java"), "class A {}\n");
    Path overlay = Files.createDirectories(dir.resolve("case/src/main/java/a"));
    Path file = Files.writeString(overlay.resolve("A.java"), "class A {}\n");
    assumeTrue(file.toFile().setExecutable(true), "the file system has no executable bit");

    assertThat(RoutingEvaluation.diff(dir.resolve("project"), List.of(dir.resolve("case/src"))))
        .isEmpty();
  }

  /** The command, not only the comparison: --check fails until --write records the results. */
  @Test
  void theCheckCommandFailsOnStaleResultsUntilTheyAreWritten(@TempDir Path project)
      throws Exception {
    Files.copy(PROJECT.resolve("guardrails.yaml"), project.resolve("guardrails.yaml"));
    Path defects = Files.createDirectories(project.resolve("examples/defects"));
    Files.writeString(defects.resolve("results.json"), "{\"cases\":{\"retry\":{\"defect\":{}}}}");
    Path src = Files.createDirectories(defects.resolve("retry/src/main/java/a/service"));
    Files.writeString(
        defects.resolve("retry/case.json"), "{\"reviewer\":\"reliability-reviewer\"}");
    Files.writeString(src.resolve("Calls.java"), "class Calls {\n  int retries = 9;\n}\n");
    Files.createDirectories(defects.resolve("retry/fix/src/main/java/a/service"));
    Files.writeString(
        defects.resolve("retry/fix/src/main/java/a/service/Calls.java"), "class Calls {}\n");
    Path other =
        Files.createDirectories(project.resolve("reference/order-service/examples/defects"));
    Files.writeString(other.resolve("results.json"), "{\"cases\":{}}");

    assertThat(check(project)).as("nothing recorded").isEqualTo(1);
    assertThat(run(project, "route-eval", "--write")).isZero();
    assertThat(check(project)).as("just recorded").isZero();
    JsonNode recorded = JSON.readTree(Files.readString(project.resolve(ReviewCli.ROUTING_JSON)));
    assertThat(recorded.at("/cases/starter~1retry/defect/reviewers").toString())
        .contains("reliability-reviewer");
    Files.writeString(
        project.resolve(ReviewCli.ROUTING_JSON),
        Files.readString(project.resolve(ReviewCli.ROUTING_JSON)).replace("medium", "low"));
    assertThat(check(project)).as("routing.json edited").isEqualTo(1);
    assertThat(run(project, "route-eval", "--write")).isZero();
    Files.writeString(project.resolve(ReviewCli.ROUTING_MD), "edited\n");
    assertThat(check(project)).as("ROUTING.md edited").isEqualTo(1);
  }

  private static int check(Path project) throws Exception {
    return run(project, "route-eval", "--check");
  }

  private static int run(Path project, String... args) throws Exception {
    return ReviewCli.run(project, args, new ByteArrayInputStream(new byte[0]), null);
  }
}
