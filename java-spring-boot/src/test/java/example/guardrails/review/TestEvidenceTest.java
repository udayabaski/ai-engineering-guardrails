package example.guardrails.review;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Guards evidence verification: a claimed test counts only if it exists, ran on this commit and
 * passed. A runner stub writes the Surefire reports a real run would.
 */
class TestEvidenceTest {
  @TempDir Path root;

  private final List<String> runs = new ArrayList<>();

  /** Writes a report for OrderApiTest: rejectsReplay passes, flaky fails, ignored is skipped. */
  private void report(Path project) throws IOException {
    Path reports = project.resolve("target/surefire-reports");
    Files.createDirectories(reports);
    Files.writeString(
        reports.resolve("TEST-example.orders.api.OrderApiTest.xml"),
        """
        <testsuite name="example.orders.api.OrderApiTest">
          <testcase name="rejectsReplay" classname="example.orders.api.OrderApiTest"/>
          <testcase name="flaky" classname="example.orders.api.OrderApiTest"><failure/></testcase>
          <testcase name="ignored" classname="example.orders.api.OrderApiTest"><skipped/></testcase>
        </testsuite>
        """);
  }

  private Path project(String dir) throws IOException {
    Path project = root.resolve(dir);
    Path test = project.resolve("src/test/java/example/orders/api/OrderApiTest.java");
    Files.createDirectories(test.getParent());
    Files.writeString(test, "class OrderApiTest {}");
    return project;
  }

  private Map<String, Optional<String>> verify(String... evidence) throws Exception {
    return new TestEvidence(
            root,
            (project, tests) -> {
              runs.add(root.relativize(project) + " " + tests);
              report(project);
            })
        .verify(List.of(evidence));
  }

  @Test
  void aTestThatRanAndPassedHolds() throws Exception {
    project("reference/order-service");

    var result =
        verify(
            "OrderApiTest#rejectsReplay",
            "OrderApiTest.rejectsReplay",
            "example.orders.api.OrderApiTest#rejectsReplay (replay of another customer's key)");

    assertThat(result.values()).allMatch(Optional::isEmpty);
    assertThat(runs)
        .containsExactly("reference/order-service example.orders.api.OrderApiTest#rejectsReplay");
  }

  @Test
  void aMethodThatDoesNotExistFailedOrWasSkippedDoesNotHold() throws Exception {
    project("reference/order-service");

    var result =
        verify("OrderApiTest#nonExistentTest", "OrderApiTest#flaky", "OrderApiTest#ignored");

    assertThat(result.get("OrderApiTest#nonExistentTest"))
        .hasValueSatisfying(p -> assertThat(p).contains("did not run"));
    assertThat(result.get("OrderApiTest#flaky"))
        .hasValueSatisfying(p -> assertThat(p).contains("did not pass (failure)"));
    assertThat(result.get("OrderApiTest#ignored"))
        .hasValueSatisfying(p -> assertThat(p).contains("did not pass (skipped)"));
  }

  @Test
  void aWholeClassMustPassEveryTest() throws Exception {
    project("reference/order-service");
    assertThat(verify("OrderApiTest").get("OrderApiTest")).isPresent();
  }

  @Test
  void aMissingClassOrAFixtureDoesNotCount() throws Exception {
    project("examples/defects/some-case"); // seeded-defect fixtures are not this project's tests

    var result = verify("OrderApiTest#rejectsReplay", "not a test name");

    assertThat(result.get("OrderApiTest#rejectsReplay"))
        .hasValueSatisfying(p -> assertThat(p).contains("no test class"));
    assertThat(result.get("not a test name")).isPresent();
    assertThat(runs).isEmpty();
  }

  @Test
  void anAmbiguousNameMustBeQualified() throws Exception {
    project("reference/order-service");
    project("reference/billing-service");

    assertThat(verify("OrderApiTest#rejectsReplay").get("OrderApiTest#rejectsReplay"))
        .hasValueSatisfying(p -> assertThat(p).contains("ambiguous"));
  }

  @Test
  void aReportFromAnEarlierRunIsNotEvidence() throws Exception {
    Path project = project("reference/order-service");
    report(project); // left over from an earlier run

    var result =
        new TestEvidence(root, (p, tests) -> {}) // this run produces no report (e.g. no compile)
            .verify(List.of("OrderApiTest#rejectsReplay"));

    assertThat(result.get("OrderApiTest#rejectsReplay"))
        .hasValueSatisfying(p -> assertThat(p).contains("did not run"));
  }
}
