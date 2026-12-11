package example.guardrails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The project's CI either keeps its own guardrail workflows or calls every one of them from the
 * framework at one pinned commit (scripts/new-java-project.sh --platform), never a mix; and its
 * gate needs every job and runs the one gate script. In the framework repository, the templates the
 * generator fills (scripts/platform/) are checked here too, with the edits that must fail.
 */
class PlatformCallerTest {
  private static final Path WORKFLOWS = Path.of(".github/workflows");
  private static final Path TEMPLATES = Path.of("../scripts/platform");
  private static final String SHA = "0123456789abcdef0123456789abcdef01234567";

  @Test
  void theGuardrailsAreLocalOrAllCalledAtOnePinnedCommit() throws IOException {
    String ci = Files.readString(WORKFLOWS.resolve("ci.yml"));
    boolean review = Files.isDirectory(Path.of("tools/review"));
    assertThat(PlatformCaller.ciProblems(ci, review)).isEmpty();
    if (!PlatformCaller.thin()) {
      assertThat(WORKFLOWS.resolve("quality.yml")).as("a project that calls no platform").exists();
      assertThat(WORKFLOWS.resolve("security.yml")).as("a project that calls no platform").exists();
      return;
    }
    for (String copy : List.of("quality.yml", "security.yml", "codeql.yml", "review.yml")) {
      assertThat(WORKFLOWS.resolve(copy)).as("no local copy beside the call").doesNotExist();
    }
    String uses = ci.lines().filter(l -> l.contains("/quality.yml@")).findFirst().orElseThrow();
    String pin = uses.substring(uses.indexOf('@') + 1).split("\\s")[0];
    Path scheduled = WORKFLOWS.resolve("scheduled-scans.yml");
    assertThat(scheduled).as("the scans also run on a schedule").exists();
    assertThat(PlatformCaller.scheduledProblems(Files.readString(scheduled), pin)).isEmpty();
    Path source = WORKFLOWS.resolve("platform-commit");
    Optional<String> recorded =
        Files.isRegularFile(source) ? Optional.of(Files.readString(source)) : Optional.empty();
    assertThat(PlatformCaller.sourceProblems(recorded, pin)).isEmpty();
  }

  /** The recorded source commit must be one full SHA, equal to the pin. */
  @Test
  void theProjectFilesComeFromThePinnedCommit() {
    String other = SHA.replace('0', 'f');
    assertThat(PlatformCaller.sourceProblems(Optional.of(SHA + "\n"), SHA)).isEmpty();
    assertThat(PlatformCaller.sourceProblems(Optional.of(SHA), SHA)).isEmpty();
    assertThat(PlatformCaller.sourceProblems(Optional.empty(), SHA)).isNotEmpty();
    assertThat(PlatformCaller.sourceProblems(Optional.of(other + "\n"), SHA))
        .singleElement()
        .asString()
        .contains("bring the project files to the new commit");
    // Malformed: refused for its form, even where it equals the pin.
    for (String recorded :
        List.of(
            SHA.substring(0, 12) + "\n",
            SHA.toUpperCase(java.util.Locale.ROOT) + "\n",
            SHA + "\n" + other + "\n",
            SHA + " \n",
            SHA + "\r\n",
            "main\n",
            "")) {
      assertThat(PlatformCaller.sourceProblems(Optional.of(recorded), SHA))
          .as(recorded)
          .singleElement()
          .asString()
          .contains("is not one full commit SHA");
    }
    assertThat(PlatformCaller.sourceProblems(Optional.of("main\n"), "main"))
        .as("a branch pin that equals the record")
        .isNotEmpty();
  }

  /** This repository's own CI, outside the project, has the same gate. */
  @Test
  void theRepositorysOwnGateIsTheSame() throws IOException {
    Path root = Path.of("../.github/workflows/ci.yml");
    assumeTrue(Files.isRegularFile(root), "only in the framework repository");
    assertThat(PlatformCaller.ciProblems(Files.readString(root), true)).isEmpty();
  }

  /** The generator's templates, filled as it fills them, for both profiles that use them. */
  @Test
  void theTemplatesPassAndEveryWeakeningFails() throws IOException {
    assumeTrue(
        Files.isDirectory(TEMPLATES), "the templates exist only in the framework repository");
    for (boolean enterprise : List.of(true, false)) {
      String ci = fill(Files.readString(TEMPLATES.resolve("ci.yml")), enterprise, SHA);
      assertThat(ci).doesNotContain("__").doesNotContain("platform:enterprise");
      assertThat(PlatformCaller.ciProblems(ci, enterprise))
          .as("enterprise " + enterprise)
          .isEmpty();
      assertThat(PlatformCaller.thin()).as("the framework's project keeps its workflows").isFalse();
      assertThat(PlatformCaller.callsOut(ci)).isTrue();
      String tagged =
          fill(Files.readString(TEMPLATES.resolve("ci.yml")), enterprise, SHA + " # v1.2.0");
      assertThat(PlatformCaller.ciProblems(tagged, enterprise)).as("a tag comment").isEmpty();
      assertThat(PlatformCaller.ciProblems(ci, !enterprise))
          .as("the other profile's jobs")
          .isNotEmpty();
    }
    String ci = fill(Files.readString(TEMPLATES.resolve("ci.yml")), true, SHA);
    String quality = "uses: " + PlatformCaller.FRAMEWORK + "/.github/workflows/quality.yml@" + SHA;
    Map<String, String> weakened =
        Map.ofEntries(
            Map.entry(
                "review dropped from needs",
                ci.replace("codeql, review, report]", "codeql, report]")),
            Map.entry(
                "a gate that always passes",
                ci.replace("echo \"$RESULTS\" | jq -e", "true || echo \"$RESULTS\" | jq -e")),
            Map.entry(
                "any skip allowed",
                ci.replace(
                    "(.key == \"review\" and ($event | IN(\"pull_request\", \"pull_request_review\") | not)"
                        + " and .value.result == \"skipped\")",
                    ".value.result == \"skipped\"")),
            Map.entry(
                "a skipped review allowed on a review event",
                ci.replace(
                    "IN(\"pull_request\", \"pull_request_review\")", "IN(\"pull_request\")")),
            Map.entry(
                "no re-run on a review",
                ci.replace("  pull_request_review:\n    types: [submitted, dismissed]\n", "")),
            Map.entry(
                "a re-run on comments only",
                ci.replace("types: [submitted, dismissed]", "types: [submitted]")),
            Map.entry("no merge queue", ci.replace("  merge_group:\n", "")),
            Map.entry(
                "every review cancels the run in progress",
                ci.replace(
                    "cancel-in-progress: " + PlatformCaller.CANCEL, "cancel-in-progress: true")),
            Map.entry(
                "a request for changes waits while a green run finishes",
                ci.replace(
                    " || (github.event.review.state == 'changes_requested' && contains(fromJSON("
                        + "'[\"OWNER\",\"MEMBER\",\"COLLABORATOR\"]'),"
                        + " github.event.review.author_association))",
                    "")),
            Map.entry(
                "anyone's request for changes cancels",
                ci.replace(
                    " && contains(fromJSON('[\"OWNER\",\"MEMBER\",\"COLLABORATOR\"]'),"
                        + " github.event.review.author_association)",
                    "")),
            Map.entry(
                "only a push cancels",
                ci.replace(
                    "cancel-in-progress: " + PlatformCaller.CANCEL,
                    "cancel-in-progress: ${{ github.event_name == 'pull_request' }}")),
            Map.entry(
                "reviews in a group of their own",
                ci.replace(
                    " || github.event_name == 'pull_request_review') && github.ref",
                    ") && github.ref")),
            Map.entry(
                "a disabled call",
                ci.replace("    name: Quality\n", "    name: Quality\n    if: false\n")),
            Map.entry(
                "a quoted branch pin",
                ci.replace(
                    quality,
                    "uses: '" + PlatformCaller.FRAMEWORK + "/.github/workflows/quality.yml@main'")),
            Map.entry(
                "a short pin", ci.replace(quality, quality.substring(0, quality.length() - 28))),
            Map.entry(
                "an uppercase pin",
                ci.replace(
                    quality, quality.toUpperCase(java.util.Locale.ROOT).replace("USES:", "uses:"))),
            Map.entry(
                "another owner", ci.replace(quality, quality.replace("udayabaski/", "someone/"))),
            Map.entry("a local copy", ci.replace(quality, "uses: ./.github/workflows/quality.yml")),
            Map.entry("two pins", ci.replace(quality, quality.replace(SHA, SHA.replace('0', 'f')))),
            Map.entry("a path outside", ci.replaceFirst("project-path: \\.", "project-path: ../x")),
            Map.entry(
                "a wider grant",
                ci.replace(
                    "      pull-requests: write\n",
                    "      pull-requests: write\n      issues: write\n")),
            Map.entry(
                "every secret",
                ci.replace(
                    "    secrets:\n      AI_REVIEW_API_KEY: ${{ secrets.AI_REVIEW_API_KEY }}",
                    "    secrets: inherit")),
            Map.entry(
                "an extra job",
                ci.replace(
                    "  gate:\n", "  extra:\n    uses: ./.github/workflows/x.yml\n  gate:\n")),
            Map.entry(
                "a gate that may fail",
                ci.replace(
                    "      - name: Require every guardrail\n",
                    "      - name: Require every guardrail\n        continue-on-error: true\n")),
            Map.entry(
                "a gate without if: always()",
                ci.replace(
                    "    if: always()\n    needs: [quality, security, codeql, review, report]\n",
                    "    needs: [quality, security, codeql, review, report]\n")),
            Map.entry(
                "a gate on success()",
                ci.replace(
                    "    if: always()\n    needs: [quality, security, codeql, review, report]\n",
                    "    if: success()\n    needs: [quality, security, codeql, review, report]\n")),
            Map.entry(
                "a skipped gate step",
                ci.replace(
                    "      - name: Require every guardrail\n",
                    "      - name: Require every guardrail\n        if: false\n")),
            Map.entry(
                "another event", ci.replace("EVENT: ${{ github.event_name }}", "EVENT: push")),
            Map.entry("a second gate step", ci + "      - run: echo done\n"),
            Map.entry(
                "a gate shell that ignores the script",
                ci.replace(
                    "    runs-on: ubuntu-latest\n    timeout-minutes: 5\n",
                    "    runs-on: ubuntu-latest\n    defaults:\n      run:\n        shell: true {0}\n    timeout-minutes: 5\n")),
            Map.entry(
                "a step shell",
                ci.replace(
                    "      - name: Require every guardrail\n",
                    "      - name: Require every guardrail\n        shell: true {0}\n")),
            Map.entry(
                "workflow defaults",
                ci.replace(
                    "permissions:\n  contents: read\nconcurrency:",
                    "permissions:\n  contents: read\ndefaults:\n  run:\n    shell: true {0}\nconcurrency:")),
            Map.entry(
                "an extra environment",
                ci.replace(
                    "          EVENT: ${{ github.event_name }}\n",
                    "          EVENT: ${{ github.event_name }}\n          BASH_ENV: x\n")),
            Map.entry(
                "another runner",
                ci.replace(
                    "    runs-on: ubuntu-latest\n    timeout-minutes: 5\n",
                    "    runs-on: self-hosted\n    timeout-minutes: 5\n")),
            Map.entry(
                "workflow write-all",
                ci.replace(
                    "permissions:\n  contents: read\nconcurrency:",
                    "permissions: write-all\nconcurrency:")),
            Map.entry(
                "a scan without security-events",
                ci.replaceFirst("      security-events: write\n", "")),
            Map.entry(
                "a scan with contents: write",
                ci.replaceFirst(
                    "      contents: read\n      security-events: write",
                    "      contents: write\n      security-events: write")),
            Map.entry(
                "a report that hides results",
                ci.replace("results: ${{ toJSON(needs) }}", "results: '{}'")));
    weakened.forEach((what, text) -> {
      assertThat(text).as(what).isNotEqualTo(ci);
      assertThat(PlatformCaller.ciProblems(text, true)).as(what).isNotEmpty();
    });

    String scheduled = fill(Files.readString(TEMPLATES.resolve("scheduled-scans.yml")), true, SHA);
    assertThat(PlatformCaller.scheduledProblems(scheduled, SHA)).isEmpty();
    Map<String, String> unscheduled =
        Map.of(
            "a cron with no job", scheduled.replace("- cron: '23 5 * * 1'", "- cron: '23 6 * * 1'"),
            "a job with no cron", scheduled.replace("== '23 5 * * 1'", "== '23 6 * * 1'"),
            "both on one cron", scheduled.replace("== '23 5 * * 1'", "== '17 4 * * *'"),
            "a path outside", scheduled.replaceFirst("project-path: \\.", "project-path: ../x"),
            "another pin", scheduled.replaceFirst(SHA, SHA.replace('0', 'f')),
            "no CodeQL", scheduled.substring(0, scheduled.indexOf("  codeql:\n")));
    unscheduled.forEach((what, text) -> {
      assertThat(text).as(what).isNotEqualTo(scheduled);
      assertThat(PlatformCaller.scheduledProblems(text, SHA)).as(what).isNotEmpty();
    });
  }

  @Test
  void onlyAFullCommitOfTheFrameworkCounts() {
    String call = PlatformCaller.FRAMEWORK + "/.github/workflows/review.yml@";
    assertThat(PlatformCaller.callsAtACommit(call + SHA, "review.yml")).isTrue();
    for (String ref :
        List.of(
            "main",
            "v1.2.0",
            SHA.substring(0, 12),
            SHA.substring(1),
            SHA + "0",
            SHA.toUpperCase(java.util.Locale.ROOT))) {
      assertThat(PlatformCaller.callsAtACommit(call + ref, "review.yml")).as(ref).isFalse();
    }
    assertThat(PlatformCaller.callsAtACommit(call + SHA, "quality.yml")).isFalse();
    assertThat(
            PlatformCaller.callsAtACommit(
                "other/ai-engineering-guardrails/.github/workflows/review.yml@" + SHA,
                "review.yml"))
        .isFalse();
  }

  /** The template filled by scripts/platform/fill.sh, the script the generator runs. */
  static String fill(String template, boolean enterprise, String pin) throws IOException {
    Process fill =
        new ProcessBuilder(
                "bash",
                TEMPLATES.resolve("fill.sh").toString(),
                enterprise ? "enterprise" : "standard",
                pin,
                "21",
                PlatformCaller.FRAMEWORK)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start();
    try (var in = fill.getOutputStream()) {
      in.write(template.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    String out =
        new String(fill.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    try {
      assertThat(fill.waitFor()).as("fill.sh").isZero();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException(e);
    }
    return out;
  }
}
