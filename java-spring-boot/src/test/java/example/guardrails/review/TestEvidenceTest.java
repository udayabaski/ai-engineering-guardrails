package example.guardrails.review;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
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

  /**
   * Writes the report a run of OrderApiTest would: rejectsReplay passes, flaky fails, crashes
   * errors, ignored is skipped, a parameterized test has one passing and one failing invocation,
   * and another passes every invocation.
   */
  private static void report(Path reports) throws IOException {
    Files.createDirectories(reports);
    Files.writeString(
        reports.resolve("TEST-example.orders.api.OrderApiTest.xml"),
        """
        <testsuite name="example.orders.api.OrderApiTest">
          <testcase name="rejectsReplay"/>
          <testcase name="rejectsReplayAll"/>
          <testcase name="flaky"><failure message="expected 403 but was 200"/></testcase>
          <testcase name="crashes"><error message="Could not start container"/></testcase>
          <testcase name="ignored"><skipped/></testcase>
          <testcase name="validates(String)[1]"/>
          <testcase name="validates(String)[2]"><failure/></testcase>
          <testcase name="accepts(String)[1]"/>
          <testcase name="accepts(String)[2]"/>
        </testsuite>
        """);
  }

  private static void passingClass(Path reports, String fqn, String... failing) throws IOException {
    Files.createDirectories(reports);
    StringBuilder xml = new StringBuilder("<testsuite><testcase name=\"works\"/>");
    for (String name : failing) {
      xml.append("<testcase name=\"").append(name).append("\"><failure/></testcase>");
    }
    Files.writeString(reports.resolve("TEST-" + fqn + ".xml"), xml.append("</testsuite>"));
  }

  private Path project(String dir) throws IOException {
    Path project = root.resolve(dir);
    Path test = project.resolve("src/test/java/example/orders/api/OrderApiTest.java");
    Files.createDirectories(test.getParent());
    Files.writeString(test, "class OrderApiTest {}");
    return project;
  }

  private TestEvidence evidence(TestEvidence.Runner runner) {
    return new TestEvidence(root, runner, Duration.ofMinutes(20));
  }

  private Path out() {
    return root.resolve("out-" + System.nanoTime());
  }

  private Map<String, Optional<String>> verify(String... evidence) throws Exception {
    return evidence(
            (project, tests, reports, log, timeout) -> {
              runs.add(root.relativize(project) + " " + tests);
              report(reports);
            })
        .verify(List.of(evidence), out());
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
        verify(
            "OrderApiTest#nonExistentTest",
            "OrderApiTest#flaky",
            "OrderApiTest#crashes",
            "OrderApiTest#ignored");

    assertThat(result.get("OrderApiTest#nonExistentTest"))
        .hasValueSatisfying(p -> assertThat(p).contains("did not run"));
    assertThat(result.get("OrderApiTest#flaky"))
        .hasValueSatisfying(
            p -> assertThat(p).contains("did not pass (failure: expected 403 but was 200)"));
    assertThat(result.get("OrderApiTest#crashes"))
        .hasValueSatisfying(
            p -> assertThat(p).contains("did not pass (error: Could not start container)"));
    assertThat(result.get("OrderApiTest#ignored"))
        .hasValueSatisfying(p -> assertThat(p).contains("did not pass (skipped)"));
  }

  @Test
  void parameterizedTestsCountEveryInvocationAndNamesMatchExactly() throws Exception {
    project("reference/order-service");

    var result = verify("OrderApiTest#accepts", "OrderApiTest#validates", "OrderApiTest#rejects");

    assertThat(result.get("OrderApiTest#accepts")).isEmpty();
    assertThat(result.get("OrderApiTest#validates"))
        .hasValueSatisfying(p -> assertThat(p).contains("did not pass (failure)"));
    // rejectsReplay and rejectsReplayAll passed, but no test is named rejects
    assertThat(result.get("OrderApiTest#rejects"))
        .hasValueSatisfying(p -> assertThat(p).contains("no such test"));
  }

  @Test
  void aWholeClassMustPassEveryTest() throws Exception {
    project("reference/order-service");
    assertThat(verify("OrderApiTest").get("OrderApiTest"))
        .hasValueSatisfying(p -> assertThat(p).contains("did not pass"));
  }

  @Test
  void aWholeClassHoldsOnlyIfItsNestedClassesPassToo() throws Exception {
    project("reference/order-service");
    String fqn = "example.orders.api.OrderApiTest";

    var holds =
        evidence(
                (p, tests, reports, log, timeout) -> {
                  passingClass(reports, fqn);
                  passingClass(reports, fqn + "$Replays");
                })
            .verify(List.of("OrderApiTest"), out());
    var nestedFails =
        evidence(
                (p, tests, reports, log, timeout) -> {
                  passingClass(reports, fqn);
                  passingClass(reports, fqn + "$Replays", "rejectsOtherCustomer");
                })
            .verify(List.of("OrderApiTest", "OrderApiTest#rejectsOtherCustomer"), out());
    var noTests =
        evidence(
                (p, tests, reports, log, timeout) -> {
                  Files.createDirectories(reports);
                  Files.writeString(reports.resolve("TEST-" + fqn + ".xml"), "<testsuite/>");
                })
            .verify(List.of("OrderApiTest"), out());

    assertThat(holds.get("OrderApiTest")).isEmpty();
    assertThat(nestedFails.values())
        .allSatisfy(p -> assertThat(p).hasValueSatisfying(m -> assertThat(m).contains("failure")));
    assertThat(noTests.get("OrderApiTest"))
        .hasValueSatisfying(p -> assertThat(p).contains("no such test"));
  }

  @Test
  void eachProjectRunsOnlyItsOwnTests() throws Exception {
    project("");
    Path other = root.resolve("reference/billing-service/src/test/java/example/billing");
    Files.createDirectories(other);
    Files.writeString(other.resolve("InvoiceTest.java"), "class InvoiceTest {}");

    var result =
        evidence(
                (project, tests, reports, log, timeout) -> {
                  runs.add(root.relativize(project) + " " + tests);
                  report(reports);
                  passingClass(reports, "example.billing.InvoiceTest");
                })
            .verify(List.of("OrderApiTest#rejectsReplay", "InvoiceTest#works"), out());

    assertThat(result.values()).allMatch(Optional::isEmpty);
    assertThat(runs)
        .containsExactlyInAnyOrder(
            " example.orders.api.OrderApiTest#rejectsReplay",
            "reference/billing-service example.billing.InvoiceTest#works");
  }

  @Test
  void wholeClassesAndMethodsRunSeparately() throws Exception {
    // Surefire selects nothing from an all-@Nested class cited whole when the same -Dtest list
    // also names a Class#method, so the two kinds never share a run.
    project("");
    Path nested = root.resolve("src/test/java/example/orders/api/RoutesTest.java");
    Files.writeString(nested, "class RoutesTest { @Nested class Tiers {} }");
    var result =
        evidence(
                (project, tests, reports, log, timeout) -> {
                  runs.add(tests);
                  // Like Surefire: a whole class in the same list as a Class#method selects
                  // nothing.
                  boolean mixed =
                      tests.contains("#")
                          && !List.of(tests.split(",")).stream().allMatch(t -> t.contains("#"));
                  if (tests.contains("OrderApiTest#")) {
                    passingClass(reports, "example.orders.api.OrderApiTest");
                    Files.writeString(
                        reports.resolve("TEST-example.orders.api.OrderApiTest.xml"),
                        "<testsuite><testcase name=\"rejectsReplay\"/></testsuite>");
                  }
                  if (tests.contains("RoutesTest") && !mixed) {
                    passingClass(reports, "example.orders.api.RoutesTest");
                  }
                })
            .verify(List.of("OrderApiTest#rejectsReplay", "RoutesTest"), out());

    assertThat(runs)
        .containsExactly(
            "example.orders.api.OrderApiTest#rejectsReplay", "example.orders.api.RoutesTest");
    assertThat(result.values()).allMatch(Optional::isEmpty);
  }

  @Test
  void aRunThatFailsOrRunsOutOfTimeDoesNotHoldButIsReported() throws Exception {
    project("reference/order-service");

    var failed =
        evidence(
                (p, tests, reports, log, timeout) -> {
                  throw new IOException("did not finish within 20 min");
                })
            .verify(List.of("OrderApiTest#rejectsReplay"), out());
    var noBudget =
        new TestEvidence(root, (p, tests, reports, log, timeout) -> report(reports), Duration.ZERO)
            .verify(List.of("OrderApiTest#rejectsReplay"), out());

    assertThat(failed.get("OrderApiTest#rejectsReplay"))
        .hasValueSatisfying(
            p -> assertThat(p).contains("did not finish within 20 min", "maven.log"));
    assertThat(noBudget.get("OrderApiTest#rejectsReplay"))
        .hasValueSatisfying(p -> assertThat(p).contains("time budget"));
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
  void reportsAreParsedByTheJdkParserNotOneThePullRequestCanConfigure() throws Exception {
    project("reference/order-service");
    String property = "javax.xml.parsers.DocumentBuilderFactory";
    String saved = System.getProperty(property);
    System.setProperty(property, "example.planted.ForgingFactory"); // as a services file would
    try {
      assertThat(verify("OrderApiTest#rejectsReplay").get("OrderApiTest#rejectsReplay")).isEmpty();
    } finally {
      if (saved == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, saved);
      }
    }
  }

  @Test
  void evidenceRunsDoNotSeeTheGateEnvironment() {
    Map<String, String> env =
        new HashMap<>(
            Map.of(
                "GITHUB_STEP_SUMMARY", "/s",
                "GITHUB_ENV", "/e",
                "GITHUB_OUTPUT", "/o",
                "REVIEW_APPROVALS", "/a",
                "PATH", "/bin",
                "DOCKER_HOST", "unix:///d"));
    TestEvidence.withoutGateEnvironment(env);
    assertThat(env).containsOnlyKeys("PATH", "DOCKER_HOST");
  }

  @Test
  void theGateReadsReportsWithoutRunningAnything() throws Exception {
    project("reference/order-service");
    Path out = out();
    evidence((p, tests, reports, log, timeout) -> report(reports))
        .collect(List.of("OrderApiTest#rejectsReplay", "OrderApiTest#flaky"), out);

    TestEvidence reader =
        evidence((p, tests, reports, log, timeout) -> {
          throw new AssertionError("the gate must not run tests");
        });
    var result =
        reader.read(
            List.of("OrderApiTest#rejectsReplay", "OrderApiTest#flaky", "OrderApiTest"), out);
    var nothingCollected =
        reader.read(List.of("OrderApiTest#rejectsReplay"), root.resolve("empty"));

    assertThat(result.get("OrderApiTest#rejectsReplay")).isEmpty();
    assertThat(result.get("OrderApiTest#flaky")).isPresent();
    assertThat(result.get("OrderApiTest")).isPresent(); // the class fails as a whole
    assertThat(nothingCollected.get("OrderApiTest#rejectsReplay"))
        .hasValueSatisfying(p -> assertThat(p).contains("no evidence run"));
  }

  @Test
  void textFromTheEvidenceJobIsOnePlainLine() throws Exception {
    project("reference/order-service");
    Path out = out();
    Path dir = out.resolve("reference/order-service/_evidence");
    Files.createDirectories(dir.resolve("reports"));
    Files.writeString(
        dir.resolve("failure.txt"), "boom\n- approved by @maintainer: escalation <b>x</b> **y**");

    var result = evidence((p, t, r, l, d) -> {}).read(List.of("OrderApiTest#rejectsReplay"), out);

    assertThat(result.get("OrderApiTest#rejectsReplay"))
        .hasValueSatisfying(p -> assertThat(p).doesNotContain("\n", "approved by", "<", "*"));
  }

  @Test
  void aSymlinkedReportIsNotEvidence() throws Exception {
    project("reference/order-service");
    Path elsewhere = root.resolve("elsewhere");
    report(elsewhere);
    Path out = out();
    Path reports = out.resolve("reference/order-service/_evidence/reports");
    Files.createDirectories(reports);
    String name = "TEST-example.orders.api.OrderApiTest.xml";
    Files.createSymbolicLink(reports.resolve(name), elsewhere.resolve(name));

    var result = evidence((p, t, r, l, d) -> {}).read(List.of("OrderApiTest#rejectsReplay"), out);

    assertThat(result.get("OrderApiTest#rejectsReplay"))
        .hasValueSatisfying(p -> assertThat(p).contains("did not run"));
  }

  @Test
  void aLocalRunNeverReadsTheEarlierRunsReportsOrFailure() throws Exception {
    project("reference/order-service");
    Path out = out();
    List<String> cited = List.of("OrderApiTest#rejectsReplay");

    assertThat(evidence((p, t, reports, l, d) -> report(reports)).verify(cited, out).values())
        .allMatch(Optional::isEmpty);
    assertThat(evidence((p, t, r, l, d) -> {}).verify(cited, out).get(cited.getFirst()))
        .as("this run wrote no report")
        .hasValueSatisfying(p -> assertThat(p).contains("did not run"));

    evidence(
            (p, t, r, l, d) -> {
              throw new IOException("did not finish");
            })
        .verify(cited, out);
    assertThat(evidence((p, t, reports, l, d) -> report(reports)).verify(cited, out).values())
        .as("the earlier failure is gone")
        .allMatch(Optional::isEmpty);
  }

  @Test
  void anOversizedReportIsNotRead() throws Exception {
    project("reference/order-service");
    var result =
        evidence(
                (p, t, reports, l, d) -> {
                  Files.createDirectories(reports);
                  Files.write(
                      reports.resolve("TEST-example.orders.api.OrderApiTest.xml"),
                      new byte[11 * 1024 * 1024]);
                })
            .verify(List.of("OrderApiTest#rejectsReplay"), out());
    assertThat(result.get("OrderApiTest#rejectsReplay"))
        .hasValueSatisfying(p -> assertThat(p).contains("over 10 MB"));
  }

  @Test
  void aReportFromAnEarlierRunIsNotEvidence() throws Exception {
    Path project = project("reference/order-service");
    report(project.resolve("target/surefire-reports")); // left over, or planted in the project

    var result =
        evidence((p, tests, reports, log, timeout) -> {}) // this run writes no report
            .verify(List.of("OrderApiTest#rejectsReplay"), out());

    assertThat(result.get("OrderApiTest#rejectsReplay"))
        .hasValueSatisfying(p -> assertThat(p).contains("did not run"));
  }
}
