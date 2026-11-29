package example.guardrails;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Discovery compatibility: each assistant finds agents and skills by file location and metadata,
 * and silently ignores a definition whose metadata is wrong. These checks catch that before a user
 * does: file names match declared names, descriptions exist, reviewers stay read-only in every
 * format, and every hook command points at an executable file. Runtime invocation is checked per
 * assistant as described in docs/agent-security.md (the sandbox check) and the README.
 */
class AssistantCompatibilityTest {
  private static final Pattern FRONT_MATTER =
      Pattern.compile("\\A---\\n(.*?)\\n---\\n", Pattern.DOTALL);
  private static final Set<String> CLAUDE_READ_ONLY_TOOLS = Set.of("Read", "Grep", "Glob");
  private static final Set<String> COPILOT_READ_ONLY_TOOLS = Set.of("read", "search");

  private static Map<String, String> frontMatter(Path file) throws IOException {
    Matcher m = FRONT_MATTER.matcher(Files.readString(file));
    Map<String, String> fields = new LinkedHashMap<>();
    if (m.find()) {
      for (String line : m.group(1).split("\\n", -1)) {
        int colon = line.indexOf(':');
        if (colon > 0) {
          fields.put(line.substring(0, colon).strip(), line.substring(colon + 1).strip());
        }
      }
    }
    return fields;
  }

  private static List<Path> files(String dir, String suffix) throws IOException {
    if (!Files.isDirectory(Path.of(dir))) {
      return List.of(); // the essential profile has no reviewer agents
    }
    try (Stream<Path> list = Files.list(Path.of(dir))) {
      return list.filter(p -> p.getFileName().toString().endsWith(suffix)).sorted().toList();
    }
  }

  @Test
  void claudeCodeAgentsAreDiscoverableAndReadOnly() throws IOException {
    SoftAssertions soft = new SoftAssertions();
    for (Path file : files(".claude/agents", ".md")) {
      Map<String, String> meta = frontMatter(file);
      String name = file.getFileName().toString().replace(".md", "");
      soft.assertThat(meta.get("name")).as("%s name", file).isEqualTo(name);
      soft.assertThat(meta.get("description")).as("%s description", file).isNotBlank();
      soft.assertThat(Set.of(meta.getOrDefault("tools", "").split("\\s*,\\s*")))
          .as("%s tools must be read-only", file)
          .isSubsetOf(CLAUDE_READ_ONLY_TOOLS);
    }
    soft.assertAll();
  }

  @Test
  void copilotAgentsAreDiscoverableAndReadOnly() throws IOException {
    SoftAssertions soft = new SoftAssertions();
    for (Path file : files(".github/agents", ".agent.md")) {
      Map<String, String> meta = frontMatter(file);
      String name = file.getFileName().toString().replace(".agent.md", "");
      soft.assertThat(meta.get("name")).as("%s name", file).isEqualTo(name);
      soft.assertThat(meta.get("description")).as("%s description", file).isNotBlank();
      String tools = meta.getOrDefault("tools", "").replaceAll("[\\[\\]\\s]", "");
      soft.assertThat(Set.of(tools.split(",")))
          .as("%s tools must be read-only", file)
          .isSubsetOf(COPILOT_READ_ONLY_TOOLS);
    }
    soft.assertAll();
  }

  @Test
  void codexAgentsAreDiscoverableAndReadOnly() throws IOException {
    SoftAssertions soft = new SoftAssertions();
    for (Path file : files(".codex/agents", ".toml")) {
      String toml = Files.readString(file);
      String name = file.getFileName().toString().replace(".toml", "");
      soft.assertThat(toml).as("%s name", file).contains("name = \"" + name + "\"");
      soft.assertThat(toml)
          .as("%s description", file)
          .containsPattern("(?m)^description = \"[^\"]+\"");
      soft.assertThat(toml).as("%s sandbox", file).contains("sandbox_mode = \"read-only\"");
      soft.assertThat(toml).as("%s instructions", file).contains("developer_instructions = \"\"\"");
    }
    soft.assertAll();
  }

  @Test
  void skillsAreDiscoverableByEveryAssistant() throws IOException {
    SoftAssertions soft = new SoftAssertions();
    for (String root : List.of(".claude/skills", ".agents/skills", ".github/skills")) {
      try (Stream<Path> skills = Files.list(Path.of(root))) {
        for (Path dir : skills.filter(Files::isDirectory).toList()) {
          Path skill = dir.resolve("SKILL.md");
          soft.assertThat(skill).as("%s/SKILL.md", dir).exists();
          if (Files.isRegularFile(skill)) {
            Map<String, String> meta = frontMatter(skill);
            soft.assertThat(meta.get("name"))
                .as("%s name", skill)
                .isEqualTo(dir.getFileName().toString());
            soft.assertThat(meta.get("description")).as("%s description", skill).isNotBlank();
          }
        }
      }
    }
    soft.assertAll();
  }

  @Test
  void instructionsAndHooksAreWired() throws IOException {
    assertThat(Files.readString(Path.of("CLAUDE.md")))
        .as("CLAUDE.md imports the shared contract")
        .contains("@AGENTS.md");
    assertThat(Path.of("AGENTS.md")).exists();
    assertThat(Path.of(".github/copilot-instructions.md")).exists();
    JsonNode hooks =
        JsonMapper.builder()
            .build()
            .readTree(Files.readString(Path.of(".claude/settings.json")))
            .at("/hooks");
    SoftAssertions soft = new SoftAssertions();
    for (JsonNode event : hooks) {
      for (JsonNode matcher : event) {
        for (JsonNode hook : matcher.get("hooks")) {
          String command = hook.get("command").asString().replace("\"$CLAUDE_PROJECT_DIR\"/", "");
          soft.assertThat(Files.isExecutable(Path.of(command)))
              .as("hook %s is an executable file", command)
              .isTrue();
        }
      }
    }
    soft.assertAll();
  }
}
