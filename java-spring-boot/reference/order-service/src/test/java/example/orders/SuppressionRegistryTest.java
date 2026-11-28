package example.orders;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Every suppression in source must be registered, for its file and rule, in the exclusion registry
 * (../../docs/static-analysis-exclusions.md). An unregistered suppression annotation or suppression
 * comment (PMD, Spotless, Checkstyle, Sonar) fails the build: silencing a finding needs human
 * approval.
 */
class SuppressionRegistryTest {
  private static final Path REGISTRY = Path.of("../../docs/static-analysis-exclusions.md");
  // Built from parts so this file does not match its own patterns.
  private static final Pattern ANNOTATION =
      Pattern.compile("@Suppress" + "(?:FB)?Warnings\\s*\\(([^)]*)\\)");
  private static final Pattern QUOTED = Pattern.compile("\"([^\"]+)\"");
  private static final List<String> COMMENTS =
      List.of("NO" + "PMD", "spotless" + ":off", "CHECKSTYLE" + ":OFF", "NO" + "SONAR");

  /** One suppression found in source: file relative to the project, and the rule it silences. */
  record Suppression(String file, String rule) {}

  @Test
  void everySuppressionIsRegistered() throws IOException {
    String registry = sourceSuppressionSection(Files.readString(REGISTRY, StandardCharsets.UTF_8));
    List<Suppression> unregistered = new ArrayList<>();
    for (Suppression s : findSuppressions()) {
      boolean listed =
          registry
              .lines()
              .anyMatch(row -> row.contains("`" + s.file() + "`") && row.contains(s.rule()));
      if (!listed) {
        unregistered.add(s);
      }
    }
    assertThat(unregistered)
        .as(
            "Suppressions missing from %s (need a row with file, rule, justification, approval)",
            REGISTRY)
        .isEmpty();
  }

  @Test
  void detectorFindsAnnotationsAndComments() {
    String source =
        "@Suppress"
            + "Warnings(\"unchecked\") int a; // NO"
            + "PMD\n@Suppress"
            + "FBWarnings(value = \"EI_EXPOSE_REP\")";
    assertThat(suppressionsIn("X.java", source))
        .containsExactlyInAnyOrder(
            new Suppression("X.java", "unchecked"),
            new Suppression("X.java", "NO" + "PMD"),
            new Suppression("X.java", "EI_EXPOSE_REP"));
  }

  private static List<Suppression> findSuppressions() throws IOException {
    List<Suppression> found = new ArrayList<>();
    for (String root : List.of("src/main/java", "src/test/java")) {
      if (!Files.isDirectory(Path.of(root))) {
        continue;
      }
      try (Stream<Path> files = Files.walk(Path.of(root))) {
        for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
          found.addAll(suppressionsIn(file.toString().replace('\\', '/'), Files.readString(file)));
        }
      }
    }
    return found;
  }

  static List<Suppression> suppressionsIn(String file, String source) {
    List<Suppression> found = new ArrayList<>();
    Matcher annotation = ANNOTATION.matcher(source);
    while (annotation.find()) {
      Matcher rule = QUOTED.matcher(annotation.group(1));
      while (rule.find()) {
        found.add(new Suppression(file, rule.group(1)));
      }
    }
    for (String comment : COMMENTS) {
      if (source.contains(comment)) {
        found.add(new Suppression(file, comment));
      }
    }
    return found;
  }

  private static String sourceSuppressionSection(String registry) {
    int start = registry.indexOf("## Source suppressions");
    assertThat(start).as("registry has a 'Source suppressions' section").isNotNegative();
    return registry.substring(start);
  }
}
