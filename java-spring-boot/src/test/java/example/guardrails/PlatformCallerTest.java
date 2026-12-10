package example.guardrails;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The project's CI either keeps its own guardrail workflows or calls every one of them from the
 * framework at one pinned commit (scripts/new-java-project.sh --platform), never a mix: a mix would
 * let a pull request edit some of the gates that judge it.
 */
class PlatformCallerTest {
  private static final Path WORKFLOWS = Path.of(".github/workflows");
  private static final List<String> LOCAL_COPIES =
      List.of("quality.yml", "security.yml", "codeql.yml", "review.yml");

  @Test
  void theGuardrailsAreLocalOrAllCalledAtOnePinnedCommit() throws IOException {
    Map<String, String> calls = PlatformCaller.ciCalls();
    if (calls.isEmpty()) {
      assertThat(WORKFLOWS.resolve("quality.yml")).as("a project that calls no platform").exists();
      assertThat(WORKFLOWS.resolve("security.yml")).as("a project that calls no platform").exists();
      return;
    }
    boolean review = Files.isDirectory(Path.of("tools/review"));
    Set<String> expected =
        review
            ? Set.of("quality.yml", "security.yml", "codeql.yml", "review.yml", "report.yml")
            : Set.of("quality.yml", "security.yml", "codeql.yml");
    assertThat(calls.keySet()).as("ci.yml calls every guardrail").isEqualTo(expected);
    String pin = calls.get("quality.yml");
    assertThat(pin).as("pinned to a full commit SHA").matches(PlatformCaller.COMMIT);
    assertThat(Set.copyOf(calls.values())).as("one commit for every call").containsExactly(pin);
    for (String copy : LOCAL_COPIES) {
      assertThat(WORKFLOWS.resolve(copy)).as("no local copy beside the call").doesNotExist();
    }
    String ci = Files.readString(WORKFLOWS.resolve("ci.yml"));
    assertThat(ci.split("\n      project-path: \\.\n", -1))
        .as("every call but the report runs on the whole repository")
        .hasSize(expected.size() - (review ? 1 : 0) + 1);
    assertThat(ci).doesNotContain("uses: ./.github/workflows/");

    Path scheduled = WORKFLOWS.resolve("scheduled-scans.yml");
    assertThat(scheduled).as("the scans also run on a schedule").exists();
    assertThat(PlatformCaller.calls(Files.readString(scheduled)))
        .isEqualTo(Map.of("security.yml", pin, "codeql.yml", pin));
  }

  @Test
  void onlyTheFrameworksWorkflowsCountAsCalls() {
    String f = PlatformCaller.FRAMEWORK;
    String sha = "0123456789abcdef0123456789abcdef01234567";
    assertThat(
            PlatformCaller.calls(
                "    uses: "
                    + f
                    + "/.github/workflows/quality.yml@"
                    + sha
                    + "  # v1\n    uses: ./.github/workflows/security.yml\n"
                    + "    uses: other/ai-engineering-guardrails/.github/workflows/codeql.yml@"
                    + sha
                    + "\n"))
        .isEqualTo(Map.of("quality.yml", sha));
    assertThat(PlatformCaller.calls("    uses: " + f + "/.github/workflows/review.yml@main\n"))
        .as("a branch is reported as it is, so the pin check rejects it")
        .isEqualTo(Map.of("review.yml", "main"));
    assertThat(
            PlatformCaller.calls(
                "    uses: "
                    + f
                    + "/.github/workflows/quality.yml@"
                    + sha
                    + "\n    uses: "
                    + f
                    + "/.github/workflows/quality.yml@main\n"))
        .as("two refs for one workflow are both reported")
        .isEqualTo(Map.of("quality.yml", sha + " and main"));
    assertThat(
            PlatformCaller.callsAtACommit(f + "/.github/workflows/review.yml@" + sha, "review.yml"))
        .isTrue();
    assertThat(
            PlatformCaller.callsAtACommit(f + "/.github/workflows/review.yml@main", "review.yml"))
        .isFalse();
    assertThat(
            PlatformCaller.callsAtACommit(
                "other/ai-engineering-guardrails/.github/workflows/review.yml@" + sha,
                "review.yml"))
        .isFalse();
  }
}
