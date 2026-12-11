package example.guardrails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * tools/fetch-maven.sh against a stub mvnw that fails a set number of times, with stub sleep and
 * timeout commands that record what they were asked to do; and, where a try from the mirror
 * succeeds, against the real mvnw with a stub wget, so where the wrapper installs Maven is mvnw's
 * own logic and not the test's.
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

  /** The distribution the wrapper pins, from Maven Central and from the mirror. */
  private static final String CENTRAL_ZIP = pinnedDistribution();

  private static final String MIRROR_ZIP =
      MIRROR + CENTRAL_ZIP.substring(CENTRAL_ZIP.indexOf("/org/apache/maven/"));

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
    environment(pb, repoUrl);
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
    Wrapper wrapper = realWrapper();
    Run run = run(0, true);
    assertThat(run.exit()).as(run.log()).isZero();
    assertThat(run.calls())
        .containsExactly(
            "timeout 60",
            "wget " + CENTRAL_ZIP,
            "sleep 20",
            "timeout 60",
            "mvn -B -q --version",
            "timeout 60",
            "mvn -B -q --version");
    assertThat(run.log())
        .contains("try 1 of 3 failed; trying again in 20 seconds from " + MIRROR)
        .contains("found existing MAVEN_HOME at " + wrapper.mirrorHome());
  }

  /**
   * The wrapper installs Maven in a directory named after a hash of the URL it came from, so a copy
   * from the mirror is not where a plain ./mvnw looks. Without the link, the caller's next ./mvnw
   * (review.sh, the CodeQL build) downloads from Maven Central again and fails as the first try
   * did.
   */
  @Test
  void theCallersPlainMvnwFindsTheCopyFromTheMirror() throws Exception {
    Wrapper wrapper = realWrapper();
    assertThat(run(0, true).exit()).isZero();
    assertThat(Files.readSymbolicLink(wrapper.plainHome())).isEqualTo(wrapper.mirrorHome());

    Files.delete(stub.resolve("calls"));
    ProcessBuilder plain =
        new ProcessBuilder(which("bash").toString(), "mvnw", "-B", "-q", "--version")
            .directory(project.toFile())
            .redirectErrorStream(true);
    environment(plain, "");
    Process p = plain.start();
    assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
    assertThat(p.exitValue()).isZero();
    // No download at all: the plain ./mvnw ran the copy from the mirror.
    assertThat(Files.readAllLines(stub.resolve("calls"))).containsExactly("mvn -B -q --version");
  }

  /**
   * A plain ./mvnw that still cannot run Maven fails the script, rather than the caller's build.
   */
  @Test
  void failsWhenAPlainMvnwStillCannotRunTheCopy() throws Exception {
    Wrapper wrapper = realWrapper();
    // Something already at the plain directory, and not Maven: nothing is linked over it.
    Files.createDirectories(wrapper.plainHome());
    Run run = run(0, true);
    assertThat(run.exit()).as(run.log()).isEqualTo(1);
    assertThat(run.log())
        .contains("Maven came from " + MIRROR + ", but a plain ./mvnw does not find it");
    assertThat(Files.isSymbolicLink(wrapper.plainHome())).isFalse();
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
    realWrapper();
    Run run = run(0, false);
    assertThat(run.exit()).as(run.log()).isZero();
    assertThat(run.calls())
        .containsExactly(
            "wget " + CENTRAL_ZIP, "sleep 20", "mvn -B -q --version", "mvn -B -q --version");
  }

  /** A link an earlier run left at the plain directory, whose copy is gone, is replaced. */
  @Test
  void aDanglingLinkAtThePlainDirectoryIsReplaced() throws Exception {
    Wrapper wrapper = realWrapper();
    Files.createDirectories(wrapper.plainHome().getParent());
    Files.createSymbolicLink(wrapper.plainHome(), dir.resolve("gone"));
    Run run = run(0, true);
    assertThat(run.exit()).as(run.log()).isZero();
    assertThat(Files.readSymbolicLink(wrapper.plainHome())).isEqualTo(wrapper.mirrorHome());
  }

  /**
   * A repository the caller set is where its own ./mvnw looks too: nothing to link, no extra run.
   */
  @Test
  void aCopyFromTheCallersRepositoryNeedsNoLink() throws Exception {
    String own = "https://repo.example.invalid/maven2";
    Run run = run(1, true, own);
    assertThat(run.exit()).as(run.log()).isZero();
    assertThat(run.calls())
        .containsExactly(
            "timeout 60",
            "mvnw -B -q --version verbose= repo=" + own,
            "sleep 20",
            "timeout 60",
            "mvnw -B -q --version verbose=true repo=" + own);
  }

  /**
   * The real mvnw and its properties, a stub wget that fails, and a copy of Maven as if from the
   * mirror.
   */
  private record Wrapper(Path mirrorHome, Path plainHome) {}

  private Wrapper realWrapper() throws Exception {
    List<String> tools = List.of("uname", "basename", "tr", "mktemp", "mkdir", "rm", "ln", "unzip");
    List<String> missing = tools.stream().filter(tool -> !available(tool)).toList();
    // On a developer machine a missing tool skips these tests; on CI it fails them, so the only
    // tests that run the real wrapper cannot quietly stop running.
    if (System.getenv("CI") != null) {
      assertThat(missing).as("tools the real-wrapper tests need on CI").isEmpty();
    }
    assumeTrue(missing.isEmpty(), "missing " + missing);
    Files.copy(Path.of("mvnw"), project.resolve("mvnw"), StandardCopyOption.REPLACE_EXISTING);
    Path props = Path.of(".mvn/wrapper/maven-wrapper.properties");
    Files.createDirectories(project.resolve(props).getParent());
    Files.copy(props, project.resolve(props));
    // unzip as on CI: without it the wrapper asks for the .tar.gz instead.
    for (String tool : tools) {
      Files.createSymbolicLink(bin.resolve(tool), which(tool));
    }
    // Every download fails, so the only Maven there is the copy below.
    // The URL is the argument before -O; quiet runs add a flag before it.
    executable(
        bin.resolve("wget"),
        "#!/bin/bash\nwhile [[ $2 != -O ]]; do shift; done\necho \"wget $1\" >> \"$STUB/calls\"\nexit 1\n");
    // As mvnw computes MAVEN_HOME: ~/.m2/wrapper/dists/<name>/<String.hashCode of the URL, hex>.
    String name = CENTRAL_ZIP.substring(CENTRAL_ZIP.lastIndexOf('/') + 1).replace("-bin.zip", "");
    Path dists = dir.resolve("m2/wrapper/dists").resolve(name);
    Path mirrorHome = dists.resolve(Integer.toHexString(MIRROR_ZIP.hashCode()));
    Path mvn = Files.createDirectories(mirrorHome.resolve("bin")).resolve("mvn");
    executable(mvn, "#!/bin/bash\necho \"mvn $*\" >> \"$STUB/calls\"\n");
    return new Wrapper(mirrorHome, dists.resolve(Integer.toHexString(CENTRAL_ZIP.hashCode())));
  }

  private static String pinnedDistribution() {
    try {
      return Files.readAllLines(Path.of(".mvn/wrapper/maven-wrapper.properties")).stream()
          .filter(line -> line.startsWith("distributionUrl="))
          .map(line -> line.substring("distributionUrl=".length()).strip())
          .findFirst()
          .orElseThrow();
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  private void environment(ProcessBuilder pb, String repoUrl) {
    // Only the stubs and the tools the scripts need: no real sleep, timeout or download can be
    // reached.
    pb.environment().put("PATH", bin.toString());
    pb.environment().put("STUB", stub.toString());
    pb.environment().put("MAVEN_USER_HOME", dir.resolve("m2").toString());
    pb.environment().remove("MVNW_VERBOSE");
    pb.environment().remove("MVNW_REPOURL");
    pb.environment().remove("JAVA_HOME");
    if (!repoUrl.isEmpty()) {
      pb.environment().put("MVNW_REPOURL", repoUrl);
    }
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
