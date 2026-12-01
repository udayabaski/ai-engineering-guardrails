package example.guardrails.review;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jspecify.annotations.Nullable;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Verifies that a reviewer's evidence holds on this commit: the named test exists, runs, and
 * passes. "The test file exists" is not evidence: the method may not exist, may not run, or may
 * fail. So each cited test is run here, in its own Maven project, and its Surefire report is read
 * from a fresh directory the gate created for that run (an earlier report is never read).
 *
 * <p>Evidence names a test class, optionally with a method: {@code OrderApiTest#rejectsReplay},
 * {@code OrderApiTest.rejectsReplay}, {@code example.orders.api.OrderApiTest#rejectsReplay} or
 * {@code OrderApiTest}. A class alone must run at least one test, all passing, including its
 * {@code @Nested} classes (Surefire selects nested tests only through their outer class, so cite
 * the outer class for them). Anything after the name (a space or parenthesis) is ignored.
 *
 * <p>All runs share one time budget. A run that fails or times out makes its evidence not hold,
 * with the reason, instead of failing the gate: the gate still reports every other problem.
 */
final class TestEvidence {
  /** Runs tests (Surefire -Dtest syntax) in a project, writing reports to {@code reports}. */
  @FunctionalInterface
  interface Runner {
    void run(Path project, String tests, Path reports, Path log, Duration timeout)
        throws IOException, InterruptedException;
  }

  /** A test the evidence names: its project, fully qualified class and optional method. */
  record Target(Path project, String className, @Nullable String method) {
    String name() {
      return method == null ? className : className + "#" + method;
    }
  }

  private static final Pattern NAME =
      Pattern.compile("^([A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*)(?:#([A-Za-z_$][\\w$]*))?");

  private final Path root;
  private final Runner runner;
  private final Path logs;
  private final Duration budget;

  /**
   * {@code logs}: where each project's Maven output is kept; {@code budget}: the time all runs
   * share.
   */
  TestEvidence(Path root, Runner runner, Path logs, Duration budget) {
    this.root = root;
    this.runner = runner;
    this.logs = logs;
    this.budget = budget;
  }

  /** A runner that calls the project's Maven wrapper. */
  static Runner maven() {
    return (project, tests, reports, log, timeout) -> {
      ProcessBuilder builder =
          new ProcessBuilder(
                  wrapper(project).toString(),
                  "-B",
                  "-f",
                  project.resolve("pom.xml").toString(),
                  "test",
                  "-Dtest=" + tests,
                  "-Dsurefire.failIfNoSpecifiedTests=false",
                  "-Dsurefire.reportsDirectory=" + reports)
              .redirectErrorStream(true)
              .redirectOutput(log.toFile());
      withoutGateEnvironment(builder.environment());
      Process process = builder.start();
      if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
        process.destroyForcibly();
        throw new IOException("did not finish within " + timeout.toMinutes() + " min");
      }
      // A non-zero exit is expected when a cited test fails; the reports say which.
    };
  }

  /**
   * The code under test must not write the job summary, outputs or environment, nor see the gate's
   * inputs: drop GitHub's step files and the REVIEW_* variables.
   */
  static void withoutGateEnvironment(Map<String, String> env) {
    env.keySet()
        .removeIf(name ->
            name.startsWith("REVIEW_")
                || List.of(
                        "GITHUB_STEP_SUMMARY",
                        "GITHUB_ENV",
                        "GITHUB_OUTPUT",
                        "GITHUB_PATH",
                        "GITHUB_STATE",
                        "GH_TOKEN",
                        "GITHUB_TOKEN")
                    .contains(name));
  }

  /**
   * Checks every piece of evidence; the result maps each one to the reason it does not hold, or to
   * empty when the test ran and passed.
   */
  Map<String, Optional<String>> verify(List<String> evidence) throws IOException {
    Instant deadline = Instant.now().plus(budget);
    Map<String, Optional<String>> result = new LinkedHashMap<>();
    Map<String, Target> targets = new LinkedHashMap<>();
    for (String text : evidence) {
      if (result.containsKey(text) || targets.containsKey(text)) {
        continue;
      }
      Resolution resolution = resolve(text);
      if (resolution.problem() != null) {
        result.put(text, Optional.of(resolution.problem()));
      } else {
        targets.put(text, resolution.target());
      }
    }
    Map<Path, List<Target>> byProject = new TreeMap<>();
    targets
        .values()
        .forEach(t -> byProject.computeIfAbsent(t.project(), p -> new ArrayList<>()).add(t));
    Map<Path, Path> reportsOf = new LinkedHashMap<>();
    Map<Path, String> failureOf = new LinkedHashMap<>();
    Files.createDirectories(logs);
    for (Map.Entry<Path, List<Target>> entry : byProject.entrySet()) {
      Path project = entry.getKey();
      String label = root.relativize(project).toString().replace('/', '_');
      Path log = logs.resolve((label.isEmpty() ? "root" : label) + "-evidence.log");
      Duration left = Duration.between(Instant.now(), deadline);
      if (left.isNegative() || left.isZero()) {
        failureOf.put(
            project,
            "not run: the evidence time budget (" + budget.toMinutes() + " min) was used up");
        continue;
      }
      Path reports = Files.createTempDirectory("review-evidence-");
      reportsOf.put(project, reports);
      try {
        runner.run(
            project,
            String.join(",", entry.getValue().stream().map(Target::name).distinct().toList()),
            reports,
            log,
            left);
      } catch (IOException e) {
        failureOf.put(project, "the test run failed (" + e.getMessage() + "); see " + log);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        failureOf.put(project, "the test run was interrupted; see " + log);
      }
    }
    targets.forEach((text, target) -> {
      String failure = failureOf.get(target.project());
      result.put(
          text,
          failure != null
              ? Optional.of(target.name() + ": " + failure)
              : outcome(target, reportsOf.get(target.project())));
    });
    return result;
  }

  private record Resolution(@Nullable Target target, @Nullable String problem) {}

  private Resolution resolve(String evidence) throws IOException {
    Matcher m = NAME.matcher(evidence.strip());
    if (!m.find()) {
      return new Resolution(null, "evidence must name a test, e.g. OrderApiTest#method");
    }
    String name = m.group(1);
    String method = m.group(2);
    List<String> parts = List.of(name.split("\\."));
    if (method == null && parts.size() > 1 && Character.isLowerCase(parts.getLast().charAt(0))) {
      // Class.method, or a.b.Class.method
      method = parts.getLast();
      name = String.join(".", parts.subList(0, parts.size() - 1));
    }
    String className = name;
    boolean qualified = className.contains(".");
    String simple = className.substring(className.lastIndexOf('.') + 1);
    String qualifiedPath = className.replace('.', '/') + ".java";
    List<Path> sources;
    try (Stream<Path> walk = Files.walk(root, 16)) {
      sources =
          walk.filter(p -> p.getFileName().toString().equals(simple + ".java"))
              .filter(p -> isTestSource(root.relativize(p).toString()))
              .filter(p -> !qualified || p.toString().endsWith("/" + qualifiedPath))
              .toList();
    }
    if (sources.isEmpty()) {
      return new Resolution(null, "no test class " + className + " in this repository");
    }
    if (sources.size() > 1) {
      return new Resolution(
          null, "test class " + className + " is ambiguous; name it fully qualified: " + sources);
    }
    Path source = sources.getFirst();
    Path testRoot = source;
    while (!testRoot.endsWith(Path.of("src", "test", "java"))) {
      testRoot = testRoot.getParent();
    }
    String fqn = testRoot.relativize(source).toString().replace(".java", "").replace('/', '.');
    return new Resolution(
        new Target(testRoot.getParent().getParent().getParent(), fqn, method), null);
  }

  /**
   * Test sources of real projects: not build output, and not the seeded-defect fixtures under an
   * examples/ directory, which are deliberately broken.
   */
  private static boolean isTestSource(String relative) {
    return relative.contains("src/test/java/")
        && !relative.contains("/target/")
        && !relative.startsWith("target/")
        && !relative.startsWith("examples/")
        && !relative.contains("/examples/");
  }

  /** Empty if the named test (or every test of the class and its nested classes) passed. */
  static Optional<String> outcome(Target target, @Nullable Path reports) {
    List<Path> files = new ArrayList<>();
    if (reports != null) {
      Path main = reports.resolve("TEST-" + target.className() + ".xml");
      if (Files.isRegularFile(main)) {
        files.add(main);
      }
      try (Stream<Path> nested = Files.list(reports)) {
        nested
            .filter(p -> p.getFileName().toString().startsWith("TEST-" + target.className() + "$"))
            .forEach(files::add);
      } catch (IOException e) {
        return Optional.of(target.name() + ": unreadable test reports: " + e.getMessage());
      }
    }
    if (files.isEmpty()) {
      return Optional.of(target.name() + " did not run (no test report; does it compile?)");
    }
    int ran = 0;
    for (Path report : files) {
      try {
        // The JDK's own parser: newInstance() would consult META-INF/services and system
        // properties.
        var factory = DocumentBuilderFactory.newDefaultInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        NodeList cases =
            factory.newDocumentBuilder().parse(report.toFile()).getElementsByTagName("testcase");
        for (int i = 0; i < cases.getLength(); i++) {
          Element testcase = (Element) cases.item(i);
          if (!matches(target.method(), testcase.getAttribute("name"))) {
            continue;
          }
          ran++;
          for (String bad : List.of("failure", "error", "skipped")) {
            NodeList found = testcase.getElementsByTagName(bad);
            if (found.getLength() > 0) {
              String message = ((Element) found.item(0)).getAttribute("message");
              return Optional.of(
                  target.name()
                      + " ran but did not pass ("
                      + bad
                      + (message.isBlank() ? "" : ": " + abbreviate(message))
                      + ")");
            }
          }
        }
      } catch (Exception e) {
        return Optional.of(target.name() + ": unreadable test report " + report + ": " + e);
      }
    }
    return ran == 0 ? Optional.of(target.name() + " did not run (no such test)") : Optional.empty();
  }

  /** A report entry for {@code method}, including parameterized runs: method(String)[1]. */
  private static boolean matches(@Nullable String method, String caseName) {
    return method == null
        || caseName.equals(method)
        || caseName.startsWith(method + "(")
        || caseName.startsWith(method + "[");
  }

  private static String abbreviate(String text) {
    String line = text.strip().lines().findFirst().orElse("");
    return line.length() > 160 ? line.substring(0, 157) + "..." : line;
  }

  private static Path wrapper(Path project) throws IOException {
    for (Path dir = project.toAbsolutePath(); dir != null; dir = dir.getParent()) {
      Path mvnw = dir.resolve("mvnw");
      if (Files.isExecutable(mvnw)) {
        return mvnw;
      }
    }
    throw new IOException("no Maven wrapper (mvnw) at or above " + project);
  }
}
