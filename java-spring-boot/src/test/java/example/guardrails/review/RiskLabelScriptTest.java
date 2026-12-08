package example.guardrails.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** tools/review/risk-label.sh against a stub gh that records each API call and serves responses. */
class RiskLabelScriptTest {
  private static final String HEAD = "a".repeat(40);
  private static final String MARKER = PullRequestStatus.MARKER;

  /**
   * The stub: "gh api [-X METHOD] [--paginate] PATH [-f|-F field]...". It appends "METHOD PATH" to
   * calls, the body file of a -F body=@file to bodies, answers from resp_<key> ({} when none) and
   * fails when fail_<key> exists; the key is the method and path (without the query), with / and
   * spaces as _.
   */
  private static final String STUB =
      """
      #!/usr/bin/env bash
      printf '%s\n' "$*" >> "$STUB/args"
      shift
      method=""; path=""; fields=0
      while [[ $# -gt 0 ]]; do
        case "$1" in
          -X) method=$2; shift 2 ;;
          --paginate) shift ;;
          -f|-F) fields=1
                 if [[ "$2" == body=@* ]]; then cat "${2#body=@}" >> "$STUB/bodies"; fi
                 shift 2 ;;
          *) path=$1; shift ;;
        esac
      done
      [[ -n "$method" ]] || { [[ $fields == 1 ]] && method=POST || method=GET; }
      echo "$method $path" >> "$STUB/calls"
      key=$(printf '%s %s' "$method" "${path%%\\?*}" | tr '/ ' '__')
      [[ -f "$STUB/fail_$key" ]] && exit 1
      if [[ -f "$STUB/resp_$key" ]]; then cat "$STUB/resp_$key"; else echo '{}'; fi
      """;

  @TempDir Path dir;
  private Path stub;
  private Path out;

  @BeforeEach
  void setUp() throws Exception {
    assumeTrue(available("bash") && available("jq"), "bash and jq are required");
    stub = Files.createDirectories(dir.resolve("stub"));
    Path bin = Files.createDirectories(dir.resolve("bin"));
    Files.writeString(bin.resolve("gh"), STUB);
    bin.resolve("gh").toFile().setExecutable(true);
    out = Files.createDirectories(dir.resolve("out"));
    respond("GET repos/o/r/pulls/1", "{\"head\": {\"sha\": \"" + HEAD + "\"}}");
  }

  private void respond(String call, String json) throws IOException {
    Files.writeString(stub.resolve("resp_" + call.replace('/', '_').replace(' ', '_')), json);
  }

  private void fail(String call) throws IOException {
    Files.writeString(stub.resolve("fail_" + call.replace('/', '_').replace(' ', '_')), "");
  }

  private void classified(String label, String comment) throws IOException {
    Files.writeString(out.resolve("label"), label + "\n");
    Files.writeString(out.resolve("comment.md"), comment);
  }

  private record Run(int exit, List<String> calls, String bodies, String summary, String args) {}

  private Run run() throws Exception {
    return run(Map.of());
  }

  private Run run(Map<String, String> overrides) throws Exception {
    Path summary = dir.resolve("summary.md");
    ProcessBuilder pb =
        new ProcessBuilder("bash", Path.of("tools/review/risk-label.sh").toString(), out.toString())
            .redirectErrorStream(true);
    Map<String, String> env = pb.environment();
    env.put("PATH", dir.resolve("bin") + ":" + env.get("PATH"));
    env.put("STUB", stub.toString());
    env.put("REPO", "o/r");
    env.put("PR", "1");
    env.put("HEAD_SHA", HEAD);
    env.put("GITHUB_STEP_SUMMARY", summary.toString());
    env.putAll(overrides);
    Process p = pb.start();
    String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(p.waitFor(60, TimeUnit.SECONDS)).as(log).isTrue();
    Path calls = stub.resolve("calls");
    Path bodies = stub.resolve("bodies");
    Path args = stub.resolve("args");
    return new Run(
        p.exitValue(),
        Files.exists(calls) ? Files.readAllLines(calls) : List.of(),
        Files.exists(bodies) ? Files.readString(bodies) : "",
        Files.exists(summary) ? Files.readString(summary) : "",
        Files.exists(args) ? Files.readString(args) : "");
  }

  @Test
  void relabelsAddingFirstAndKeepsOneComment() throws Exception {
    classified("risk:low", MARKER + "\n### Risk tier: low\n");
    respond(
        "GET repos/o/r/issues/1/labels",
        "[{\"name\": \"risk:high\"}, {\"name\": \"bug\"}, {\"name\": \"risk:low\"},"
            + " {\"name\": \"risk:accepted\"}, {\"name\": \"risky\"}]");
    respond(
        "GET repos/o/r/issues/1/comments",
        "[{\"id\": 5, \"user\": {\"login\": \"someone\"}, \"body\": \""
            + MARKER
            + " not ours\"},"
            + " {\"id\": 7, \"user\": {\"login\": \"github-actions[bot]\"}, \"body\": \""
            + MARKER
            + "\\nold\"},"
            + " {\"id\": 9, \"user\": {\"login\": \"github-actions[bot]\"}, \"body\": \""
            + MARKER
            + "\\nduplicate\"},"
            + " {\"id\": 11, \"user\": {\"login\": \"github-actions[bot]\"}, \"body\": \"other\"},"
            + " {\"id\": 13, \"user\": {\"login\": \"github-actions[bot]\"}, \"body\": \"quoted:\\n"
            + MARKER
            + "\"}]");

    Run run = run();

    assertThat(run.exit()).isZero();
    assertThat(run.calls())
        .containsExactly(
            "GET repos/o/r/pulls/1",
            "POST repos/o/r/labels",
            "POST repos/o/r/issues/1/labels",
            "GET repos/o/r/issues/1/labels?per_page=100",
            "DELETE repos/o/r/issues/1/labels/risk:high",
            "GET repos/o/r/issues/1/comments?per_page=100",
            "DELETE repos/o/r/issues/comments/9",
            "PATCH repos/o/r/issues/comments/7");
    assertThat(run.bodies())
        .isEqualTo(MARKER + "\n### Risk tier: low\n\n<sub>For commit " + HEAD + ".</sub>\n");
    assertThat(run.summary()).contains("Updated the risk tier comment (7): risk:low.");
    assertThat(run.args())
        .as("coloured label, and both listings paginated")
        .contains("api repos/o/r/labels -f name=risk:low -f color=c2e0c6")
        .contains("api --paginate repos/o/r/issues/1/labels?per_page=100")
        .contains("api --paginate repos/o/r/issues/1/comments?per_page=100");
  }

  @Test
  void eachTierHasItsColour() throws Exception {
    Map<String, String> colours =
        Map.of(
            "very-low", "0e8a16",
            "low", "c2e0c6",
            "medium", "fbca04",
            "high", "d93f0b",
            "critical", "b60205");
    respond("GET repos/o/r/issues/1/labels", "[]");
    respond("GET repos/o/r/issues/1/comments", "[]");
    for (var tier : colours.entrySet()) {
      Files.deleteIfExists(stub.resolve("args"));
      classified("risk:" + tier.getKey(), MARKER + "\n");
      assertThat(run().args())
          .contains("-f name=risk:" + tier.getKey() + " -f color=" + tier.getValue() + " ");
    }
  }

  @Test
  void aLabelOrCommentAlreadyGoneIsNotAnError() throws Exception {
    classified("risk:low", MARKER + "\n");
    respond("GET repos/o/r/issues/1/labels", "[{\"name\": \"risk:high\"}]");
    respond(
        "GET repos/o/r/issues/1/comments",
        "[{\"id\": 7, \"user\": {\"login\": \"github-actions[bot]\"}, \"body\": \""
            + MARKER
            + "\"}, {\"id\": 9, \"user\": {\"login\": \"github-actions[bot]\"}, \"body\": \""
            + MARKER
            + "\"}]");
    fail("DELETE repos/o/r/issues/1/labels/risk:high");
    fail("DELETE repos/o/r/issues/comments/9");

    Run run = run();

    assertThat(run.exit()).isZero();
    assertThat(run.calls()).last().isEqualTo("PATCH repos/o/r/issues/comments/7");
  }

  @Test
  void unreadableLabelsStillUpdateTheComment() throws Exception {
    classified("risk:low", MARKER + "\n");
    fail("GET repos/o/r/issues/1/labels");
    respond("GET repos/o/r/issues/1/comments", "[]");

    Run run = run();

    assertThat(run.exit()).isZero();
    assertThat(run.calls()).last().isEqualTo("POST repos/o/r/issues/1/comments");
    assertThat(run.summary()).contains("Could not list the labels");
  }

  @Test
  void aFailedCommentIsReportedNotFailed() throws Exception {
    classified("risk:low", MARKER + "\n");
    respond("GET repos/o/r/issues/1/labels", "[]");
    respond("GET repos/o/r/issues/1/comments", "[]");
    fail("POST repos/o/r/issues/1/comments");
    assertThat(run().summary()).contains("Not commented: posting the comment failed.");

    Files.delete(stub.resolve("calls"));
    fail("GET repos/o/r/issues/1/comments");
    Run unreadable = run();
    assertThat(unreadable.exit()).isZero();
    assertThat(unreadable.summary()).contains("Not commented: the comments could not be read.");
    assertThat(unreadable.calls())
        .as("no second comment when the first cannot be found")
        .noneMatch(c -> c.startsWith("POST repos/o/r/issues/1/comments"));
  }

  @Test
  void aFailedUpdateIsReportedNotFailed() throws Exception {
    classified("risk:low", MARKER + "\n");
    respond("GET repos/o/r/issues/1/labels", "[]");
    respond(
        "GET repos/o/r/issues/1/comments",
        "[{\"id\": 7, \"user\": {\"login\": \"github-actions[bot]\"}, \"body\": \""
            + MARKER
            + "\"}]");
    fail("PATCH repos/o/r/issues/comments/7");

    Run run = run();

    assertThat(run.exit()).isZero();
    assertThat(run.summary()).contains("Not commented: updating comment 7 failed.");
  }

  @Test
  void anUnreadablePullRequestWritesNothing() throws Exception {
    classified("risk:low", MARKER + "\n");
    fail("GET repos/o/r/pulls/1");

    Run run = run();

    assertThat(run.exit()).isZero();
    assertThat(run.calls()).containsExactly("GET repos/o/r/pulls/1");
    assertThat(run.summary()).contains("Not labelled: the pull request could not be read.");
  }

  @Test
  void aWriteFailureOutsideAForkStillCommentsAndKeepsTheOldLabel() throws Exception {
    classified("risk:high", MARKER + "\n");
    fail("POST repos/o/r/issues/1/labels");
    respond("GET repos/o/r/issues/1/labels", "[{\"name\": \"risk:low\"}]");
    respond("GET repos/o/r/issues/1/comments", "[]");

    Run run = run();

    assertThat(run.exit()).isZero();
    assertThat(run.summary())
        .contains("Not labelled (risk:high):")
        .contains("Any older risk label is kept.")
        .doesNotContain("fork");
    assertThat(run.calls()).noneMatch(c -> c.startsWith("DELETE"));
    assertThat(run.calls()).last().isEqualTo("POST repos/o/r/issues/1/comments");
  }

  @Test
  void badInputsWriteNothing() throws Exception {
    classified("risk:low", MARKER + "\n");
    for (var bad :
        List.of(Map.of("HEAD_SHA", "x"), Map.of("PR", "1; rm -rf /"), Map.of("REPO", "o/r/../x"))) {
      Run run = run(bad);
      assertThat(run.exit()).as(bad.toString()).isEqualTo(2);
      assertThat(run.calls()).as(bad.toString()).isEmpty();
    }
  }

  @Test
  void postsTheFirstComment() throws Exception {
    classified("risk:critical", MARKER + "\n### Risk tier: critical\n");
    respond("GET repos/o/r/issues/1/labels", "[]");
    respond("GET repos/o/r/issues/1/comments", "[]");

    Run run = run();

    assertThat(run.exit()).isZero();
    assertThat(run.calls()).last().isEqualTo("POST repos/o/r/issues/1/comments");
    assertThat(run.calls()).noneMatch(c -> c.startsWith("DELETE"));
    assertThat(run.summary()).contains("Posted the risk tier comment: risk:critical.");
  }

  @Test
  void anOlderRunNeverOverwritesANewerHead() throws Exception {
    classified("risk:very-low", MARKER + "\n");
    respond("GET repos/o/r/pulls/1", "{\"head\": {\"sha\": \"" + "b".repeat(40) + "\"}}");

    Run run = run();

    assertThat(run.exit()).isZero();
    assertThat(run.calls()).containsExactly("GET repos/o/r/pulls/1");
    assertThat(run.summary()).contains("moved on to " + "b".repeat(40));
  }

  @Test
  void aFailedClassificationRemovesTheStaleLabel() throws Exception {
    respond("GET repos/o/r/issues/1/labels", "[{\"name\": \"risk:very-low\"}]");
    respond("GET repos/o/r/issues/1/comments", "[]");

    Run run = run();

    assertThat(run.exit()).isZero();
    assertThat(run.calls())
        .containsExactly(
            "GET repos/o/r/pulls/1",
            "GET repos/o/r/issues/1/labels?per_page=100",
            "DELETE repos/o/r/issues/1/labels/risk:very-low",
            "GET repos/o/r/issues/1/comments?per_page=100",
            "POST repos/o/r/issues/1/comments");
    assertThat(run.bodies()).startsWith(MARKER + "\n### Risk tier: unavailable\n");
  }

  @Test
  void aForksReadOnlyTokenIsReportedNotFailed() throws Exception {
    classified("risk:high", MARKER + "\n");
    fail("POST repos/o/r/issues/1/labels");

    Run run = run(Map.of("FORK", "true"));

    assertThat(run.exit()).isZero();
    assertThat(run.calls())
        .containsExactly(
            "GET repos/o/r/pulls/1", "POST repos/o/r/labels", "POST repos/o/r/issues/1/labels");
    assertThat(run.summary())
        .contains("Not labelled: a fork's pull request gets a read-only token.");
  }

  @Test
  void anUnexpectedLabelOrCommentWritesNothing() throws Exception {
    for (String label : List.of("risk:none", "risk:lowx", "xrisk:low")) {
      Files.deleteIfExists(stub.resolve("calls"));
      classified(label, MARKER + "\n");
      Run bad = run();
      assertThat(bad.exit()).as(label).isEqualTo(1);
      assertThat(bad.calls()).as(label).containsExactly("GET repos/o/r/pulls/1");
    }

    Files.delete(stub.resolve("calls"));
    classified("risk:low", "no marker\n");
    Run unmarked = run();
    assertThat(unmarked.exit()).isEqualTo(1);
    assertThat(unmarked.calls()).containsExactly("GET repos/o/r/pulls/1");
  }

  @Test
  void anOlderBaseLabelsNothing() throws Exception {
    Files.writeString(out.resolve("predates"), "");
    Run run = run();
    assertThat(run.exit()).isZero();
    assertThat(run.calls()).isEmpty();
  }

  private static boolean available(String tool) {
    try {
      Process p = new ProcessBuilder(tool, "--version").redirectErrorStream(true).start();
      p.getInputStream().readAllBytes();
      return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
    } catch (IOException | InterruptedException e) {
      return false;
    }
  }
}
