package example.guardrails;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Drift check between the canonical registry (guardrails.yaml) and the configuration it describes.
 * Each test reports every difference at once, so one run shows everything to fix.
 */
class GuardrailsRegistryTest {
  private static final JsonNode REGISTRY = load();
  private static final Path TAXONOMY = Path.of("../shared-engineering-policies/defect-taxonomy.md");
  private static final Path CASES = Path.of("examples/defects");
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  private static JsonNode load() {
    try {
      return YAMLMapper.builder().build().readTree(Files.readString(Path.of("guardrails.yaml")));
    } catch (IOException e) {
      throw new IllegalStateException("guardrails.yaml is unreadable", e);
    }
  }

  private static List<String> strings(JsonNode array) {
    List<String> values = new ArrayList<>();
    array.forEach(node -> values.add(node.asString()));
    return values;
  }

  private static String read(String path) throws IOException {
    return Files.readString(Path.of(path), StandardCharsets.UTF_8);
  }

  // ---- Schemas: the registry is valid, and the template's schemas match the shared ones ----

  @Test
  void registryMatchesItsSchema() throws IOException {
    JsonNode schema = JsonMapper.builder().build().readTree(read("docs/guardrails.schema.json"));
    assertThat(SchemaValidator.validate(schema, REGISTRY))
        .as("guardrails.yaml vs docs/guardrails.schema.json")
        .isEmpty();
  }

  @Test
  void schemasMatchTheSharedCanonicalCopies() throws IOException {
    Path shared = Path.of("../shared-engineering-policies/schemas");
    if (!Files.isDirectory(shared)) {
      return; // a generated project: its copies are the contract
    }
    SoftAssertions soft = new SoftAssertions();
    for (String name : List.of("guardrails.schema.json", "review-result.schema.json")) {
      Path local = Path.of("docs", name);
      if (Files.isRegularFile(local)) {
        soft.assertThat(Files.readString(local))
            .as("docs/%s differs from the shared schema", name)
            .isEqualTo(Files.readString(shared.resolve(name)));
      }
    }
    soft.assertAll();
  }

  // ---- Agents and skills: one definition per assistant, identical content ----

  @Test
  void agentsAreIdenticalAcrossAssistants() throws IOException {
    List<String> agents = strings(REGISTRY.at("/assistants/agents"));
    SoftAssertions soft = new SoftAssertions();
    soft.assertThat(names(".claude/agents", ".md"))
        .as(".claude/agents")
        .containsExactlyInAnyOrderElementsOf(agents);
    soft.assertThat(names(".codex/agents", ".toml"))
        .as(".codex/agents")
        .containsExactlyInAnyOrderElementsOf(agents);
    soft.assertThat(names(".github/agents", ".agent.md"))
        .as(".github/agents")
        .containsExactlyInAnyOrderElementsOf(agents);
    for (String agent : agents) {
      String claude = afterFrontMatter(read(".claude/agents/" + agent + ".md"));
      soft.assertThat(afterFrontMatter(read(".github/agents/" + agent + ".agent.md")))
          .as("%s: Copilot instructions differ from Claude Code", agent)
          .isEqualTo(claude);
      soft.assertThat(codexInstructions(read(".codex/agents/" + agent + ".toml")))
          .as("%s: Codex instructions differ from Claude Code", agent)
          .isEqualTo(claude);
    }
    soft.assertAll();
  }

  @Test
  void skillsAreIdenticalAcrossAssistants() throws IOException {
    List<String> skills = strings(REGISTRY.at("/assistants/skills"));
    SoftAssertions soft = new SoftAssertions();
    for (String root : List.of(".claude/skills", ".agents/skills", ".github/skills")) {
      soft.assertThat(names(root, "")).as(root).containsExactlyInAnyOrderElementsOf(skills);
    }
    for (String skill : skills) {
      SortedMap<String, String> reference = files(Path.of(".claude/skills", skill));
      for (String root : List.of(".agents/skills", ".github/skills")) {
        soft.assertThat(files(Path.of(root, skill)))
            .as("%s/%s differs from .claude/skills/%s", root, skill, skill)
            .isEqualTo(reference);
      }
    }
    soft.assertAll();
  }

  // ---- Protected paths: registry, edit hook, shell guard and CODEOWNERS agree ----

  private static List<JsonNode> protectedEntries() {
    List<JsonNode> entries = new ArrayList<>();
    REGISTRY.at("/protected_paths").forEach(entries::add);
    REGISTRY.at("/framework_protected_paths").forEach(entries::add);
    return entries;
  }

  @Test
  void protectedPathsMatchTheHookAndCodeowners() throws IOException {
    Set<String> hook = new HashSet<>();
    Set<String> codeowners = new HashSet<>();
    for (JsonNode entry : protectedEntries()) {
      String path = entry.get("path").asString();
      if (entry.get("hook").asBoolean()) {
        hook.add(path.endsWith("/") ? path + "*" : path);
      }
      if (entry.get("codeowners").asBoolean()) {
        codeowners.add("/" + path);
      }
    }
    SoftAssertions soft = new SoftAssertions();
    soft.assertThat(hookPatterns())
        .as("protect-gates.sh patterns")
        .containsExactlyInAnyOrderElementsOf(hook);
    soft.assertThat(codeownerPaths())
        .as(".github/CODEOWNERS paths")
        .containsExactlyInAnyOrderElementsOf(codeowners);
    soft.assertAll();
  }

  @Test
  void shellGuardCoversEveryHookProtectedPath() throws IOException {
    Matcher m =
        Pattern.compile("(?m)^protected='([^']+)'").matcher(read(".claude/hooks/guard-bash.sh"));
    assertThat(m.find()).as("guard-bash.sh defines protected=").isTrue();
    Pattern guard = Pattern.compile(m.group(1));
    List<String> uncovered = new ArrayList<>();
    for (JsonNode entry : protectedEntries()) {
      String sample = entry.get("path").asString().replace("*", "x");
      if (entry.get("hook").asBoolean() && !guard.matcher("sed -i x " + sample).find()) {
        uncovered.add(sample);
      }
    }
    assertThat(uncovered).as("paths the edit hook protects but guard-bash.sh does not").isEmpty();
  }

  // ---- Quality floor ----

  @Test
  void qualityFloorMatchesThePom() throws IOException {
    String pom = read("pom.xml");
    SoftAssertions soft = new SoftAssertions();
    soft.assertThat(pom)
        .contains(
            String.format(
                "<coverage.line.minimum>%.2f</coverage.line.minimum>",
                REGISTRY.at("/quality/coverage/line").asInt() / 100.0));
    soft.assertThat(pom)
        .contains(
            String.format(
                "<coverage.branch.minimum>%.2f</coverage.branch.minimum>",
                REGISTRY.at("/quality/coverage/branch").asInt() / 100.0));
    soft.assertThat(pom)
        .contains(
            "<threshold>" + REGISTRY.at("/quality/spotbugs/threshold").asString() + "</threshold>");
    soft.assertThat(pom)
        .contains("<effort>" + REGISTRY.at("/quality/spotbugs/effort").asString() + "</effort>");
    if (pom.contains("<mutation.minimum>")) {
      soft.assertThat(pom)
          .contains(
              "<mutation.minimum>"
                  + REGISTRY.at("/quality/mutation").asInt()
                  + "</mutation.minimum>");
    }
    soft.assertAll();
  }

  // ---- Policies: every enforcement named in the registry exists and, where measured, works ----

  /**
   * Maven Central rate-limits CI (HTTP 429). PMD must not render a site page, which looks up the
   * parent POM's site descriptor, and Maven must retry with a bounded wait. Dropping either keeps
   * every other test green and brings back intermittent CI failures, so both are pinned here.
   */
  @Test
  void rateLimitedDownloadsAreRetriedAndPmdNeedsNoSiteDescriptor() throws IOException {
    for (Path pom : List.of(Path.of("pom.xml"), Path.of("reference/order-service/pom.xml"))) {
      if (!Files.exists(pom)) {
        continue; // a generated project has no reference service
      }
      String text = Files.readString(pom);
      int pmd = text.indexOf("<artifactId>maven-pmd-plugin</artifactId>");
      assertThat(pmd).as(pom + " configures PMD").isNotNegative();
      assertThat(text.substring(pmd, text.indexOf("</plugin>", pmd)))
          .as(pom + ": PMD renders a plain report, not a site page")
          .contains("<outputFormat>xdoc</outputFormat>");
    }
    List<String> config = Files.readAllLines(Path.of(".mvn/maven.config"));
    assertThat(setting(config, "count")).as("retries").isGreaterThanOrEqualTo(6);
    assertThat(setting(config, "intervalMax"))
        .as("each wait is capped, so a Retry-After cannot outlast the CI job")
        .isBetween(1L, 60_000L);
  }

  private static long setting(List<String> config, String name) {
    String prefix = "-Daether.transport.http.retryHandler." + name + "=";
    return config.stream()
        .map(String::strip)
        .filter(line -> line.startsWith(prefix))
        .mapToLong(line -> Long.parseLong(line.substring(prefix.length())))
        .findFirst()
        .orElse(-1L);
  }

  @Test
  void everyPolicyIsEnforcedAsDeclared() throws IOException {
    String ruleset = read("config/pmd/ruleset.xml");
    String pom = read("pom.xml");
    String spotbugsExclusions = read("config/spotbugs/exclude.xml");
    String architecture = Files.readString(findTestClass("ArchitectureTest"));
    String taxonomy = Files.isRegularFile(TAXONOMY) ? Files.readString(TAXONOMY) : null;
    List<String> agents = strings(REGISTRY.at("/assistants/agents"));
    List<String> defaultErrors = strings(REGISTRY.at("/quality/errorprone_default_errors"));
    Set<String> ids = new HashSet<>();
    SoftAssertions soft = new SoftAssertions();

    for (JsonNode policy : REGISTRY.at("/policies")) {
      String id = policy.get("id").asString();
      JsonNode enforcement = policy.get("enforcement");
      soft.assertThat(ids.add(id)).as("duplicate policy id %s", id).isTrue();
      soft.assertThat(
              enforcement.has("static") || enforcement.has("test") || enforcement.has("reviewer"))
          .as("%s has no enforcement", id)
          .isTrue();
      if (taxonomy != null) {
        soft.assertThat(taxonomy)
            .as("%s taxonomy", id)
            .contains("| `" + policy.get("taxonomy").asString() + "` |");
      }
      List<String> statics = strings(enforcement.path("static"));
      for (String ref : statics) {
        String tool = ref.substring(0, ref.indexOf(':'));
        String rule = ref.substring(ref.indexOf(':') + 1);
        switch (tool) {
          case "pmd" ->
              soft.assertThat(ruleset)
                  .as("%s: %s is not in config/pmd/ruleset.xml", id, ref)
                  .contains("/" + rule + "\"");
          case "errorprone" -> {
            soft.assertThat(pom.contains("-Xep:" + rule + ":ERROR") || defaultErrors.contains(rule))
                .as(
                    "%s: %s is not an error (pom.xml or quality.errorprone_default_errors)",
                    id, ref)
                .isTrue();
            soft.assertThat(pom)
                .as("%s: %s is turned down", id, ref)
                .doesNotContain("-Xep:" + rule + ":OFF")
                .doesNotContain("-Xep:" + rule + ":WARN");
          }
          case "spotbugs" ->
              soft.assertThat(spotbugsExclusions)
                  .as("%s: %s is excluded", id, ref)
                  .doesNotContain("pattern=\"" + rule + "\"");
          case "archunit" ->
              soft.assertThat(architecture)
                  .as("%s: %s is not an ArchitectureTest rule", id, ref)
                  .contains("ArchRule " + rule + " =");
          case "gitleaks" -> {
            // A project in platform mode runs the framework's security workflow (Gitleaks).
            Path security = Path.of(".github/workflows/security.yml");
            if (Files.exists(security) || !PlatformCaller.thin()) {
              soft.assertThat(security)
                  .as("%s: no Gitleaks workflow", id)
                  .content()
                  .contains("gitleaks");
            } else {
              soft.assertThat(Path.of(".github/workflows/ci.yml"))
                  .as("%s: ci.yml does not call the platform's security workflow", id)
                  .content()
                  .contains(PlatformCaller.FRAMEWORK + "/.github/workflows/security.yml@");
            }
          }
          default -> soft.fail("%s: unknown tool in %s", id, ref);
        }
      }
      String reviewer = enforcement.path("reviewer").asString("");
      if (!reviewer.isEmpty()) {
        soft.assertThat(agents).as("%s reviewer", id).contains(reviewer);
      }
      String test = enforcement.path("test").asString("");
      if (!test.isEmpty() && !"reviewer-required".equals(test)) {
        soft.assertThat(testClassExists(test)).as("%s: test %s not found", id, test).isTrue();
      }
      if (Files.isDirectory(CASES)) {
        Set<String> measured = new HashSet<>();
        for (String name : strings(policy.path("cases"))) {
          Path caseJson = CASES.resolve(name).resolve("case.json");
          soft.assertThat(caseJson).as("%s: seeded case %s", id, name).exists();
          if (Files.isRegularFile(caseJson)) {
            measured.addAll(
                strings(
                    JsonMapper.builder()
                        .build()
                        .readTree(Files.readString(caseJson))
                        .get("expect")));
          }
        }
        for (String ref : statics) {
          String expected =
              ref.startsWith("errorprone:")
                  ? "compile:" + ref.substring("errorprone:".length())
                  : ref;
          soft.assertThat(measured)
              .as("%s: %s did not catch any of its seeded cases", id, ref)
              .contains(expected);
        }
      }
    }
    for (JsonNode trigger : REGISTRY.at("/review/triggers")) {
      soft.assertThat(REGISTRY.at("/review/required_for").has(trigger.get("area").asString()))
          .as(
              "review trigger area %s has no reviewers in review.required_for",
              trigger.get("area").asString())
          .isTrue();
    }
    for (var area : REGISTRY.at("/review/required_for").properties()) {
      soft.assertThat(agents)
          .as("review.required_for.%s", area.getKey())
          .containsAll(strings(area.getValue()));
    }
    soft.assertAll();
  }

  // ---- Helpers ----

  private static List<String> names(String dir, String suffix) throws IOException {
    try (Stream<Path> entries = Files.list(Path.of(dir))) {
      return entries
          .map(p -> p.getFileName().toString())
          .filter(n -> suffix.isEmpty() || n.endsWith(suffix))
          .map(n -> suffix.isEmpty() ? n : n.substring(0, n.length() - suffix.length()))
          .toList();
    }
  }

  private static SortedMap<String, String> files(Path dir) throws IOException {
    SortedMap<String, String> content = new TreeMap<>();
    if (!Files.isDirectory(dir)) {
      return content;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      for (Path file : walk.filter(Files::isRegularFile).toList()) {
        content.put(dir.relativize(file).toString(), Files.readString(file));
      }
    }
    return content;
  }

  private static String afterFrontMatter(String markdown) {
    Matcher m = Pattern.compile("\\A---\\n.*?\\n---\\n(.*)\\z", Pattern.DOTALL).matcher(markdown);
    return (m.matches() ? m.group(1) : markdown).strip();
  }

  private static String codexInstructions(String toml) {
    Matcher m =
        Pattern.compile("developer_instructions = \"\"\"\\n(.*?)\"\"\"", Pattern.DOTALL)
            .matcher(toml);
    return m.find() ? m.group(1).strip() : "";
  }

  private static List<String> hookPatterns() throws IOException {
    Matcher m =
        Pattern.compile("case \"\\$rel\" in\\n(.*?)\\)\\n", Pattern.DOTALL)
            .matcher(read(".claude/hooks/protect-gates.sh"));
    assertThat(m.find()).as("protect-gates.sh has a case statement").isTrue();
    return Stream.of(m.group(1).replace("\\\n", " ").split("\\|"))
        .map(String::strip)
        .filter(s -> !s.isEmpty())
        .toList();
  }

  private static List<String> codeownerPaths() throws IOException {
    return read(".github/CODEOWNERS")
        .lines()
        .map(String::strip)
        .filter(l -> !l.isEmpty() && !l.startsWith("#"))
        .map(l -> WHITESPACE.split(l, 2)[0])
        .toList();
  }

  private static boolean testClassExists(String simpleName) throws IOException {
    try (Stream<Path> walk = Files.walk(Path.of("src/test/java"))) {
      return walk.anyMatch(p -> p.getFileName().toString().equals(simpleName + ".java"));
    }
  }

  /** Found by name, so the check survives a package rename (scripts/new-java-project.sh). */
  private static Path findTestClass(String simpleName) throws IOException {
    try (Stream<Path> walk = Files.walk(Path.of("src/test/java"))) {
      return walk.filter(p -> p.getFileName().toString().equals(simpleName + ".java"))
          .findFirst()
          .orElseThrow(() -> new IllegalStateException(simpleName + ".java not found"));
    }
  }
}
