package example.guardrails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * tools/fetch-maven.sh against a stub mvnw that fails a set number of times, with stub sleep and
 * timeout commands that record what they were asked to do.
 */
class FetchMavenScriptTest {
  /**
   * Prints a version to stdout as the real one does, and fails while the failures file still has
   * lines left, recording each call, MVNW_VERBOSE and MVNW_REPOURL.
   */
  private static final String MVNW =
      """
      #!/bin/bash
      echo "mvnw $* verbose=${MVNW_VERBOSE-} repo=${MVNW_REPOURL-}" >> "$STUB/calls"
      echo "Apache Maven (stub)"
      if [[ -s "$STUB/failures" ]]; then
        sed -i.bak 1d "$STUB/failures"
        exit 1
      fi
      """;

  private static final String SLEEP =
      """
      #!/bin/bash
      echo "sleep $*" >> "$STUB/calls"
      """;

  private static final String TIMEOUT =
      """
      #!/bin/bash
      echo "timeout $1" >> "$STUB/calls"
      shift
      exec "$@"
      """;

  /** Later tries download from Google's mirror of Maven Central; the wrapper checks the hash. */
  private static final String MIRROR =
      "https://maven-central.storage-download.googleapis.com/maven2";

  @TempDir Path dir;
  private Path stub;
  private Path project;
  private Path bin;

  @BeforeEach
  void setUp() throws Exception {
    assumeTrue(available("bash") && available("dirname") && available("sed"), "bash, dirname, sed");
    stub = Files.createDirectories(dir.resolve("stub"));
    project = Files.createDirectories(dir.resolve("project"));
    Files.createDirectories(project.resolve("tools"));
    Files.copy(Path.of("tools/fetch-maven.sh"), project.resolve("tools/fetch-maven.sh"));
    executable(project.resolve("mvnw"), MVNW);
    bin = Files.createDirectories(dir.resolve("bin"));
    executable(bin.resolve("sleep"), SLEEP);
    for (String tool : List.of("dirname", "sed")) {
      Files.createSymbolicLink(bin.resolve(tool), which(tool));
    }
  }

  private record Run(int exit, List<String> calls, String log) {}

  private Run run(int failures, boolean withTimeout) throws Exception {
    return run(failures, withTimeout, "");
  }

  private Run run(int failures, boolean withTimeout, String repoUrl) throws Exception {
    Files.writeString(stub.resolve("failures"), "x\n".repeat(failures));
    if (withTimeout) {
      executable(bin.resolve("timeout"), TIMEOUT);
    }
    // stdout and stderr apart: review.sh's stdout is read by callers (capacity --print-window), so
    // everything the script and mvnw print must go to stderr.
    Path stdout = dir.resolve("stdout");
    Path stderr = dir.resolve("stderr");
    ProcessBuilder pb =
        new ProcessBuilder(which("bash").toString(), "tools/fetch-maven.sh")
            .directory(project.toFile())
            .redirectOutput(stdout.toFile())
            .redirectError(stderr.toFile());
    // Only the stubs and the two tools the script needs: no real sleep or timeout can be reached.
    pb.environment().put("PATH", bin.toString());
    pb.environment().put("STUB", stub.toString());
    pb.environment().remove("MVNW_VERBOSE");
    pb.environment().remove("MVNW_REPOURL");
    if (!repoUrl.isEmpty()) {
      pb.environment().put("MVNW_REPOURL", repoUrl);
    }
    Process p = pb.start();
    assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
    String log = Files.readString(stderr);
    assertThat(Files.readString(stdout)).as("stdout").isEmpty();
    Path calls = stub.resolve("calls");
    return new Run(p.exitValue(), Files.exists(calls) ? Files.readAllLines(calls) : List.of(), log);
  }

  @Test
  void firstTrySucceedsQuietlyWithoutWaiting() throws Exception {
    Run run = run(0, true);
    assertThat(run.exit()).as(run.log()).isZero();
    assertThat(run.calls()).containsExactly("timeout 60", "mvnw -B -q --version verbose= repo=");
  }

  @Test
  void aFailedTryIsRetriedVerboselyAfterAWait() throws Exception {
    Run run = run(1, true);
    assertThat(run.exit()).as(run.log()).isZero();
    assertThat(run.calls())
        .containsExactly(
            "timeout 60",
            "mvnw -B -q --version verbose= repo=",
            "sleep 20",
            "timeout 60",
            "mvnw -B -q --version verbose=true repo=" + MIRROR);
    assertThat(run.log()).contains("try 1 of 3 failed; trying again in 20 seconds from " + MIRROR);
  }

  @Test
  void givesUpAfterThreeTriesWithoutWaitingAfterTheLast() throws Exception {
    Run run = run(3, true);
    assertThat(run.exit()).as(run.log()).isEqualTo(1);
    assertThat(run.calls())
        .containsExactly(
            "timeout 60",
            "mvnw -B -q --version verbose= repo=",
            "sleep 20",
            "timeout 60",
            "mvnw -B -q --version verbose=true repo=" + MIRROR,
            "sleep 40",
            "timeout 60",
            "mvnw -B -q --version verbose=true repo=" + MIRROR);
    assertThat(run.log()).contains("could not install Maven after 3 tries");
  }

  @Test
  void everyTryKeepsARepositoryTheCallerSet() throws Exception {
    // A network that reaches only its own repository: the public mirror is never tried.
    String own = "https://repo.example.invalid/maven2";
    Run run = run(3, true, own);
    assertThat(run.exit()).as(run.log()).isEqualTo(1);
    assertThat(run.calls())
        .containsExactly(
            "timeout 60",
            "mvnw -B -q --version verbose= repo=" + own,
            "sleep 20",
            "timeout 60",
            "mvnw -B -q --version verbose=true repo=" + own,
            "sleep 40",
            "timeout 60",
            "mvnw -B -q --version verbose=true repo=" + own);
    assertThat(run.log()).doesNotContain(MIRROR);
  }

  @Test
  void runsWithoutATimeoutCommand() throws Exception {
    // macOS has no timeout(1); each try then runs unlimited, under the CI step's own limit.
    Run run = run(1, false);
    assertThat(run.exit()).as(run.log()).isZero();
    assertThat(run.calls())
        .containsExactly(
            "mvnw -B -q --version verbose= repo=",
            "sleep 20",
            "mvnw -B -q --version verbose=true repo=" + MIRROR);
  }

  private static void executable(Path path, String text) throws IOException {
    Files.writeString(path, text);
    assertThat(path.toFile().setExecutable(true)).isTrue();
  }

  private static boolean available(String tool) {
    try {
      which(tool);
      return true;
    } catch (IOException | InterruptedException e) {
      return false;
    }
  }

  private static Path which(String tool) throws IOException, InterruptedException {
    Process p = new ProcessBuilder("sh", "-c", "command -v " + tool).start();
    String found = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    if (p.waitFor() != 0 || found.isEmpty()) {
      throw new IOException(tool + " not found");
    }
    return Path.of(found);
  }
}
