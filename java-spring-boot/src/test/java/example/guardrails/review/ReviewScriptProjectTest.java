package example.guardrails.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * tools/review/review.sh with GUARDRAILS_PROJECT: the harness is built where the script lives, and
 * runs from the project directory. A stub java records where it ran and with which classpath.
 */
class ReviewScriptProjectTest {
  private static final String JAVA =
      """
      #!/bin/bash
      { echo "pwd=$(pwd -P)"; echo "cp=$2"; echo "main=$3"; echo "args=${*:4}"; } > "$STUB/java"
      """;

  @TempDir Path dir;
  private Path harness;
  private Path project;
  private Path bin;
  private Path stub;

  @BeforeEach
  void setUp() throws Exception {
    assumeTrue(available("bash") && available("git"), "bash and git are required");
    harness = Files.createDirectories(dir.resolve("framework/java-spring-boot")).toRealPath();
    Files.createDirectories(harness.resolve("tools/review"));
    Files.copy(Path.of("tools/review/review.sh"), harness.resolve("tools/review/review.sh"));
    // A built harness: review.sh only builds when the class or the classpath file is missing.
    Path classes = Files.createDirectories(harness.resolve("target/test-classes/example/review"));
    Files.writeString(classes.resolve("ReviewCli.class"), "");
    Files.writeString(harness.resolve("target/review-classpath.txt"), "/repo/a.jar:/repo/b.jar");
    git(harness, "init", "-q");
    project = Files.createDirectories(dir.resolve("caller/service")).toRealPath();
    bin = Files.createDirectories(dir.resolve("bin"));
    stub = Files.createDirectories(dir.resolve("stub"));
    Files.writeString(bin.resolve("java"), JAVA);
    assertThat(bin.resolve("java").toFile().setExecutable(true)).isTrue();
  }

  private record Run(int exit, String log, Map<String, String> java) {}

  private Run run(Path cwd, Map<String, String> env) throws Exception {
    ProcessBuilder pb =
        new ProcessBuilder(
                "bash", harness.resolve("tools/review/review.sh").toString(), "plan", "--x")
            .directory(cwd.toFile())
            .redirectErrorStream(true);
    pb.environment().put("PATH", bin + ":" + pb.environment().get("PATH"));
    pb.environment().put("STUB", stub.toString());
    pb.environment().remove("GUARDRAILS_PROJECT");
    pb.environment().putAll(env);
    Process p = pb.start();
    String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(p.waitFor(30, TimeUnit.SECONDS)).as(log).isTrue();
    Path recorded = stub.resolve("java");
    Map<String, String> java = new HashMap<>();
    if (Files.exists(recorded)) {
      for (String line : Files.readAllLines(recorded)) {
        java.put(line.substring(0, line.indexOf('=')), line.substring(line.indexOf('=') + 1));
      }
    }
    return new Run(p.exitValue(), log, java);
  }

  @Test
  void withoutAProjectTheHarnessRunsInItsOwnDirectory() throws Exception {
    Run run = run(project, Map.of());
    assertThat(run.exit()).as(run.log()).isZero();
    assertThat(run.java())
        .containsEntry("pwd", harness.toString())
        .containsEntry("cp", "/repo/a.jar:/repo/b.jar:" + harness + "/target/test-classes")
        .containsEntry("main", "example.review.ReviewCli")
        .containsEntry("args", "plan --x");
  }

  @Test
  void withAProjectTheHarnessBuiltHereRunsThere() throws Exception {
    Run run = run(harness, Map.of("GUARDRAILS_PROJECT", project.toString()));
    assertThat(run.exit()).as(run.log()).isZero();
    assertThat(run.java())
        .containsEntry("pwd", project.toString())
        .containsEntry("cp", "/repo/a.jar:/repo/b.jar:" + harness + "/target/test-classes")
        .containsEntry("args", "plan --x");
  }

  @Test
  void aRelativeProjectIsResolvedFromWhereTheScriptWasStarted() throws Exception {
    Run run = run(dir.resolve("caller").toRealPath(), Map.of("GUARDRAILS_PROJECT", "service"));
    assertThat(run.exit()).as(run.log()).isZero();
    assertThat(run.java()).containsEntry("pwd", project.toString());
  }

  @Test
  void aMissingProjectStopsBeforeTheHarnessRuns() throws Exception {
    Run run = run(harness, Map.of("GUARDRAILS_PROJECT", dir.resolve("absent").toString()));
    assertThat(run.exit()).isEqualTo(2);
    assertThat(run.log()).contains("is not a directory");
    assertThat(run.java()).isEmpty();
  }

  private static void git(Path cwd, String... args) throws Exception {
    Process p =
        new ProcessBuilder(Stream.concat(Stream.of("git"), Stream.of(args)).toList())
            .directory(cwd.toFile())
            .redirectErrorStream(true)
            .start();
    p.getInputStream().readAllBytes();
    assertThat(p.waitFor()).isZero();
  }

  private static boolean available(String tool) {
    try {
      Process p = new ProcessBuilder("sh", "-c", "command -v " + tool).start();
      return p.waitFor() == 0;
    } catch (IOException e) {
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
