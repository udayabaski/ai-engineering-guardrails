package example.guardrails.review;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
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
 * fail. So each cited test is run here, in its own Maven project, and its Surefire report is read.
 *
 * <p>Evidence names a test class, optionally with a method: {@code OrderApiTest#rejectsReplay},
 * {@code OrderApiTest.rejectsReplay}, {@code example.orders.api.OrderApiTest#rejectsReplay} or
 * {@code OrderApiTest}. A class alone must run at least one test, all passing. Anything after the
 * name (a space or parenthesis) is ignored.
 */
final class TestEvidence {
  /** Runs the given tests (Surefire -Dtest syntax) in a Maven project. */
  @FunctionalInterface
  interface Runner {
    void run(Path project, String tests) throws IOException, InterruptedException;
  }

  /** A test the evidence names: its project, fully qualified class and optional method. */
  record Target(Path project, String className, @Nullable String method) {}

  private static final Pattern NAME =
      Pattern.compile("^([A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*)(?:#([A-Za-z_$][\\w$]*))?");

  private final Path root;
  private final Runner runner;

  TestEvidence(Path root, Runner runner) {
    this.root = root;
    this.runner = runner;
  }

  /** A runner that calls the project's Maven wrapper. */
  static Runner maven() {
    return (project, tests) -> {
      Path wrapper = wrapper(project);
      Process process =
          new ProcessBuilder(
                  wrapper.toString(),
                  "-B",
                  "-q",
                  "-f",
                  project.resolve("pom.xml").toString(),
                  "test",
                  "-Dtest=" + tests,
                  "-Dsurefire.failIfNoSpecifiedTests=false")
              .inheritIO()
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .start();
      if (!process.waitFor(30, java.util.concurrent.TimeUnit.MINUTES)) {
        process.destroyForcibly();
        throw new IOException("tests did not finish in 30 minutes: " + tests);
      }
      // A non-zero exit is expected when a cited test fails; the reports say which.
    };
  }

  /**
   * Checks every piece of evidence; the result maps each one to the reason it does not hold, or to
   * empty when the test ran and passed.
   */
  Map<String, Optional<String>> verify(List<String> evidence)
      throws IOException, InterruptedException {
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
    for (Map.Entry<Path, List<Target>> entry : byProject.entrySet()) {
      for (Target target : entry.getValue()) {
        Files.deleteIfExists(report(target)); // a report left from an earlier run is not evidence
      }
      runner.run(
          entry.getKey(),
          String.join(
              ",",
              entry.getValue().stream()
                  .map(t -> t.method() == null ? t.className() : t.className() + "#" + t.method())
                  .distinct()
                  .toList()));
    }
    targets.forEach((text, target) -> result.put(text, outcome(target)));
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
      return new Resolution(null, "no test class " + name + " in this repository");
    }
    if (sources.size() > 1) {
      return new Resolution(
          null, "test class " + name + " is ambiguous; name it fully qualified: " + sources);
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

  /** Test sources of real projects: not build output, not the seeded-defect fixtures. */
  private static boolean isTestSource(String relative) {
    return relative.contains("src/test/java/")
        && !relative.contains("/target/")
        && !relative.startsWith("target/")
        && !relative.contains("examples/");
  }

  private static Path report(Target target) {
    return target.project().resolve("target/surefire-reports/TEST-" + target.className() + ".xml");
  }

  /** Empty if the named test (or every test of the class) ran and passed. */
  static Optional<String> outcome(Target target) {
    Path report = report(target);
    String name =
        target.method() == null ? target.className() : target.className() + "#" + target.method();
    if (!Files.isRegularFile(report)) {
      return Optional.of(name + " did not run (no test report; does it compile?)");
    }
    try {
      var factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      NodeList cases =
          factory.newDocumentBuilder().parse(report.toFile()).getElementsByTagName("testcase");
      int ran = 0;
      for (int i = 0; i < cases.getLength(); i++) {
        Element testcase = (Element) cases.item(i);
        String caseName = testcase.getAttribute("name");
        if (target.method() != null
            && !caseName.equals(target.method())
            && !caseName.startsWith(target.method() + "(")
            && !caseName.startsWith(target.method() + "[")) {
          continue;
        }
        ran++;
        for (String bad : List.of("failure", "error", "skipped")) {
          if (testcase.getElementsByTagName(bad).getLength() > 0) {
            return Optional.of(name + " ran but did not pass (" + bad + ")");
          }
        }
      }
      return ran == 0 ? Optional.of(name + " did not run (no such test)") : Optional.empty();
    } catch (Exception e) {
      return Optional.of(name + ": unreadable test report " + report + ": " + e.getMessage());
    }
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
