package example.guardrails;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * The workflows read by a real YAML parser agree with what scripts/validate-configurations.py reads
 * line by line (rule 13), and only the Risk tier job can write to a pull request. The validator has
 * no YAML parser (standard library only); this cross-check fails the build if any YAML construct (a
 * tag, an anchor, an odd indentation) makes the two views of a workflow differ.
 */
class WorkflowPermissionsTest {
  private static final YAMLMapper YAML = YAMLMapper.builder().build();
  private static final Pattern JOB_LINE = Pattern.compile("(?m)^  ([\\w-]+):\\s*$");
  private static final Pattern PERMISSION_LINE =
      Pattern.compile("(?m)^      ([a-z-]+): (read|write|none)\\s*(?:#.*)?$");

  static List<Path> workflows() throws IOException {
    List<Path> found = new ArrayList<>();
    for (Path dir : List.of(Path.of(".github/workflows"), Path.of("../.github/workflows"))) {
      if (Files.isDirectory(dir)) {
        try (Stream<Path> files = Files.list(dir)) {
          files.filter(f -> f.toString().matches(".*\\.ya?ml$")).sorted().forEach(found::add);
        }
      }
    }
    return found;
  }

  /** The job ids and permission lines as the validator's line checks see them. */
  private static Map<String, Map<String, String>> lineView(String original) {
    // Comment lines are not YAML content (the validator drops them too).
    String text = original.replaceAll("(?m)^\\s*#.*\n", "");
    String jobs = text.substring(text.indexOf("\njobs:\n") + "\njobs:\n".length());
    Map<String, Map<String, String>> view = new TreeMap<>();
    Matcher job = JOB_LINE.matcher(jobs);
    List<int[]> spans = new ArrayList<>();
    List<String> ids = new ArrayList<>();
    while (job.find()) {
      ids.add(job.group(1));
      spans.add(new int[] {job.start(), 0});
    }
    for (int i = 0; i < ids.size(); i++) {
      int end = i + 1 < spans.size() ? spans.get(i + 1)[0] : jobs.length();
      String body = jobs.substring(spans.get(i)[0], end);
      Map<String, String> permissions = new TreeMap<>();
      int block = body.indexOf("\n    permissions:\n");
      if (block >= 0) {
        String rest = body.substring(block + "\n    permissions:\n".length());
        Matcher line = PERMISSION_LINE.matcher(rest);
        int expected = 0;
        while (line.find() && line.start() == expected) {
          permissions.put(line.group(1), line.group(2));
          expected = line.end() + 1;
        }
      }
      view.put(ids.get(i), permissions);
    }
    return view;
  }

  /** The same, from the parsed document. A permissions value that is not a mapping is refused. */
  private static Map<String, Map<String, String>> parsedView(Path workflow, JsonNode doc) {
    Map<String, Map<String, String>> view = new TreeMap<>();
    for (var job : doc.path("jobs").properties()) {
      Map<String, String> permissions = new TreeMap<>();
      JsonNode p = job.getValue().path("permissions");
      if (!p.isMissingNode()) {
        assertThat(p.isObject())
            .as(workflow + ": job " + job.getKey() + " permissions must be a mapping, not " + p)
            .isTrue();
        p.properties().forEach(e -> permissions.put(e.getKey(), e.getValue().asString()));
      }
      view.put(job.getKey(), permissions);
    }
    return view;
  }

  @Test
  void theParserAndTheLineChecksSeeTheSameJobsAndPermissions() throws IOException {
    List<Path> workflows = workflows();
    assertThat(workflows).isNotEmpty();
    for (Path workflow : workflows) {
      String text = Files.readString(workflow);
      JsonNode doc = YAML.readTree(text);
      assertThat(parsedView(workflow, doc)).as(workflow.toString()).isEqualTo(lineView(text));
      JsonNode top = doc.path("permissions");
      assertThat(top.isObject()).as(workflow + ": top-level permissions are a mapping").isTrue();
      top.properties()
          .forEach(e ->
              assertThat(
                      List.of("pull-requests", "issues").contains(e.getKey())
                          && "write".equals(e.getValue().asString()))
                  .as(workflow + ": workflow-level " + e.getKey())
                  .isFalse());
    }
  }

  /** Whether a workflow's parsed and line views agree (false when it does not parse, too). */
  private static boolean agrees(String text) {
    try {
      JsonNode doc = YAML.readTree(text);
      return parsedView(Path.of("probe.yml"), doc).equals(lineView(text));
    } catch (RuntimeException | AssertionError e) {
      return false;
    }
  }

  @Test
  void everyShapeThatHidesAGrantFromTheLineChecksMakesTheViewsDiffer() {
    String head = "name: P\non:\n  workflow_call:\npermissions:\n  contents: read\njobs:\n";
    String job =
        "  policy:\n    permissions:\n      contents: read\n    runs-on: ubuntu-latest\n"
            + "    steps:\n      - run: echo\n";
    assertThat(agrees(head + job)).as("the plain shape").isTrue();
    String grant = "    permissions:\n      contents: read\n";
    Map<String, String> hidden =
        Map.of(
            "tag on the key", "    !!str permissions: write-all\n",
            "anchor on the key", "    &p permissions: write-all\n",
            "flow mapping", "    permissions: {contents: read, pull-requests: write}\n",
            "quoted key", "    \"permissions\": write-all\n",
            "escaped quoted key", "    \"perm\\x69ssions\": write-all\n",
            "complex key", "    ? permissions\n    : write-all\n",
            "quoted value",
                "    permissions:\n      contents: read\n      \"pull-requests\": write\n");
    hidden.forEach(
        (name, shape) -> assertThat(agrees(head + job.replace(grant, shape))).as(name).isFalse());
    String oneLineJob =
        "  x: {runs-on: ubuntu-latest, permissions: write-all, steps: [{run: make}]}\n";
    assertThat(agrees(head + oneLineJob + job)).as("one-line job").isFalse();
    String underIndented =
        "    environment: \"x\n   foo: |\n     y\"\n    !!str permissions: write-all\n";
    assertThat(agrees(head + job.replace(grant, underIndented)))
        .as("a block-scalar key inside a multi-line quoted string")
        .isFalse();
  }

  @Test
  void onlyTheRiskTierJobCanWriteToAPullRequest() throws IOException {
    List<String> writers = new ArrayList<>();
    for (Path workflow : workflows()) {
      JsonNode doc = YAML.readTree(Files.readString(workflow));
      for (var job : doc.path("jobs").properties()) {
        JsonNode p = job.getValue().path("permissions");
        boolean writes =
            "write".equals(p.path("pull-requests").asString(""))
                || "write".equals(p.path("issues").asString(""));
        if (!writes) {
          continue;
        }
        String where = workflow.getFileName() + ":" + job.getKey();
        String uses = job.getValue().path("uses").asString("");
        if (uses.equals("./.github/workflows/review.yml")) {
          assertThat(p.properties().stream().map(e -> e.getKey() + ": " + e.getValue().asString()))
              .as(where + " passes on no more than the Risk tier job needs")
              .containsExactlyInAnyOrder("contents: read", "pull-requests: write");
        } else {
          assertThat(job.getValue().path("steps").toString())
              .as(where + " can write to the pull request, so it must be the Risk tier job")
              .contains("review.sh pr-status");
          writers.add(where);
        }
      }
    }
    assertThat(writers).allMatch(w -> w.endsWith("review.yml:risk-tier"));
  }
}
