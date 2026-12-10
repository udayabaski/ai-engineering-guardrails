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

  /**
   * The job ids and permission lines as the validator's line checks see them. This mirrors
   * workflow_jobs and permission_block in scripts/validate-configurations.py by convention (the
   * validator only exists in the framework repository, and generated projects have no Python
   * dependency): change both together.
   */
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
    }
  }

  /**
   * What the parsed workflow grants that it must not: a workflow-level permissions value that is
   * not a mapping or that writes to pull requests or issues, and any job other than the Risk tier
   * job (steps running review.sh pr-status in review.yml) that can write to a pull request, except
   * ci.yml's call of review.yml (its own, or the platform's at a full commit SHA) with exactly
   * contents: read and pull-requests: write.
   */
  static List<String> grantProblems(String fileName, String text) {
    List<String> problems = new ArrayList<>();
    JsonNode doc = YAML.readTree(text);
    JsonNode top = doc.path("permissions");
    if (!top.isObject()) {
      problems.add(fileName + ": workflow-level permissions are not a mapping: " + top);
    } else {
      top.properties()
          .forEach(e -> {
            if (List.of("pull-requests", "issues").contains(e.getKey())
                && "write".equals(e.getValue().asString(""))) {
              problems.add(fileName + ": workflow-level " + e.getKey() + ": write");
            }
          });
    }
    for (var job : doc.path("jobs").properties()) {
      String where = fileName + ":" + job.getKey();
      JsonNode p = job.getValue().path("permissions");
      if (!p.isMissingNode() && !p.isObject()) {
        problems.add(where + " permissions are not a mapping: " + p);
        continue;
      }
      boolean writes =
          "write".equals(p.path("pull-requests").asString(""))
              || "write".equals(p.path("issues").asString(""));
      if (!writes) {
        continue;
      }
      String uses = job.getValue().path("uses").asString("");
      if (fileName.equals("ci.yml")
          && (uses.equals("./.github/workflows/review.yml")
              || PlatformCaller.callsAtACommit(uses, "review.yml"))) {
        List<String> granted = new ArrayList<>();
        p.properties().forEach(e -> granted.add(e.getKey() + ": " + e.getValue().asString("")));
        if (!new java.util.HashSet<>(granted)
            .equals(java.util.Set.of("contents: read", "pull-requests: write"))) {
          problems.add(where + " passes on more than the Risk tier job needs: " + granted);
        }
      } else if (!(fileName.equals("review.yml")
          && job.getKey().equals("risk-tier")
          && job.getValue().path("steps").toString().contains("review.sh pr-status"))) {
        problems.add(where + " can write to a pull request but is not the Risk tier job");
      }
    }
    return problems;
  }

  @Test
  void onlyTheRiskTierJobCanWriteToAPullRequest() throws IOException {
    for (Path workflow : workflows()) {
      assertThat(grantProblems(workflow.getFileName().toString(), Files.readString(workflow)))
          .as(workflow.toString())
          .isEmpty();
    }
  }

  @Test
  void everyGrantOutsideTheRiskTierJobIsReported() {
    String head = "name: P\non:\n  workflow_call:\npermissions:\n  contents: read\njobs:\n";
    String tier =
        "  risk-tier:\n    permissions:\n      contents: read\n      pull-requests: write\n"
            + "    runs-on: ubuntu-latest\n    steps:\n      - run: tools/review/review.sh pr-status\n";
    assertThat(grantProblems("review.yml", head + tier)).as("the Risk tier job").isEmpty();
    assertThat(grantProblems("other.yml", head + tier))
        .as("the same job in another workflow")
        .containsExactly(
            "other.yml:risk-tier can write to a pull request but is not the Risk tier job");
    assertThat(grantProblems("review.yml", head + tier.replace("review.sh pr-status", "make")))
        .as("named risk-tier but not running pr-status")
        .hasSize(1);
    assertThat(grantProblems("review.yml", head + tier.replace("  risk-tier:", "  policy:")))
        .containsExactly(
            "review.yml:policy can write to a pull request but is not the Risk tier job");
    assertThat(
            grantProblems(
                "review.yml",
                head
                    + tier.replace("  risk-tier:", "  policy:").replace("pull-requests", "issues")))
        .containsExactly(
            "review.yml:policy can write to a pull request but is not the Risk tier job");
    assertThat(
            grantProblems(
                "review.yml",
                head
                    + tier.replace("      contents: read\n      pull-requests: write\n", "")
                        .replace("    permissions:\n", "    permissions: write-all\n")))
        .containsExactly("review.yml:risk-tier permissions are not a mapping: \"write-all\"");
    String call =
        "  review:\n    uses: ./.github/workflows/review.yml\n    permissions:\n"
            + "      contents: read\n      pull-requests: write\n";
    assertThat(grantProblems("ci.yml", head + call)).as("ci.yml's allow-listed call").isEmpty();
    assertThat(grantProblems("ci.yml", head + call + "      issues: write\n"))
        .singleElement()
        .asString()
        .contains("passes on more than the Risk tier job needs");
    assertThat(grantProblems("ci.yml", head + call.replace("contents: read", "contents: write")))
        .singleElement()
        .asString()
        .contains("passes on more than the Risk tier job needs");
    assertThat(grantProblems("other.yml", head + call))
        .as("only ci.yml may pass the grant on")
        .containsExactly(
            "other.yml:review can write to a pull request but is not the Risk tier job");
    assertThat(
            grantProblems(
                "ci.yml",
                head
                    + call.replace(
                        "./.github/workflows/review.yml", "./.github/workflows/not-review.yml")))
        .containsExactly("ci.yml:review can write to a pull request but is not the Risk tier job");
    assertThat(
            grantProblems(
                "ci.yml",
                head
                    + call.replace(
                        "./.github/workflows/review.yml",
                        "org/repo/.github/workflows/review.yml@" + "a".repeat(40))))
        .containsExactly("ci.yml:review can write to a pull request but is not the Risk tier job");
    // A platform-mode project passes the grant to the framework's review.yml, at a full commit
    // only.
    String platform =
        call.replace(
            "./.github/workflows/review.yml",
            PlatformCaller.FRAMEWORK + "/.github/workflows/review.yml@" + "a".repeat(40));
    assertThat(grantProblems("ci.yml", head + platform)).as("the platform's review call").isEmpty();
    assertThat(grantProblems("ci.yml", head + platform + "      issues: write\n"))
        .singleElement()
        .asString()
        .contains("passes on more than the Risk tier job needs");
    for (String ref : List.of("main", "a".repeat(12), "A".repeat(40))) {
      assertThat(grantProblems("ci.yml", head + platform.replace("a".repeat(40), ref)))
          .as(ref)
          .containsExactly(
              "ci.yml:review can write to a pull request but is not the Risk tier job");
    }
    assertThat(
            grantProblems(
                "review.yml",
                head
                    + tier.replace("review.sh pr-status", "make")
                        .replace(
                            "    runs-on: ubuntu-latest\n",
                            "    name: review.sh pr-status\n    runs-on: ubuntu-latest\n")))
        .as("pr-status named outside its steps")
        .containsExactly(
            "review.yml:risk-tier can write to a pull request but is not the Risk tier job");
    assertThat(grantProblems("ci.yml", head + call.replace("review.yml", "java-spring-boot.yml")))
        .containsExactly("ci.yml:review can write to a pull request but is not the Risk tier job");
    assertThat(
            grantProblems(
                "review.yml",
                head.replace("  contents: read\n", "  contents: read\n  pull-requests: write\n")))
        .containsExactly("review.yml: workflow-level pull-requests: write");
    assertThat(grantProblems("review.yml", head.replace("  contents: read\n", "  issues: write\n")))
        .containsExactly("review.yml: workflow-level issues: write");
    assertThat(
            grantProblems(
                "review.yml",
                head.replace("permissions:\n  contents: read\n", "permissions: write-all\n")))
        .containsExactly("review.yml: workflow-level permissions are not a mapping: \"write-all\"");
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
            "single-quoted string over lines",
                "    environment: 'x\n   foo: |\n     y'\n    !!str permissions: write-all\n",
            "escaped quote in a string over lines",
                "    environment: \"x\\\"\n   foo: |\n     y\"\n    !!str permissions: write-all\n",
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
}
