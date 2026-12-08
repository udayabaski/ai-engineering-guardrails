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

  private record Run(int exit, List<String> calls, String bodies, String summary) {}

  private Run run() throws Exception {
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
    Process p = pb.start();
    String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(p.waitFor(60, TimeUnit.SECONDS)).as(log).isTrue();
    Path calls = stub.resolve("calls");
    Path bodies = stub.resolve("bodies");
    return new Run(
        p.exitValue(),
        Files.exists(calls) ? Files.readAllLines(calls) : List.of(),
        Files.exists(bodies) ? Files.readString(bodies) : "",
        Files.exists(summary) ? Files.readString(summary) : "");
  }

  @Test
  void relabelsAddingFirstAndKeepsOneComment() throws Exception {
    classified("risk:low", MARKER + "\n### Risk tier: low\n");
    respond(
        "GET repos/o/r/issues/1/labels",
        "[{\"name\": \"risk:high\"}, {\"name\": \"bug\"}, {\"name\": \"risk:low\"}]");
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
            + " {\"id\": 11, \"user\": {\"login\": \"github-actions[bot]\"}, \"body\": \"other\"}]");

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
  void aReadOnlyTokenIsReportedNotFailed() throws Exception {
    classified("risk:high", MARKER + "\n");
    fail("POST repos/o/r/issues/1/labels");

    Run run = run();

    assertThat(run.exit()).isZero();
    assertThat(run.calls())
        .containsExactly(
            "GET repos/o/r/pulls/1", "POST repos/o/r/labels", "POST repos/o/r/issues/1/labels");
    assertThat(run.summary()).contains("Not labelled: the token cannot write to this pull request");
  }

  @Test
  void anUnexpectedLabelOrCommentWritesNothing() throws Exception {
    classified("risk:none", MARKER + "\n");
    Run bad = run();
    assertThat(bad.exit()).isEqualTo(1);
    assertThat(bad.calls()).containsExactly("GET repos/o/r/pulls/1");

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
