package example.guardrails;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * The project's CI workflows as GitHub reads them (parsed YAML, so quoting and layout do not
 * matter). In platform mode (scripts/new-java-project.sh --platform) ci.yml calls the framework's
 * workflows at one pinned commit instead of keeping copies; either way, its gate job must need
 * every other job and run the one gate script. These checks catch mistakes in the generator's
 * templates and in honest edits. They cannot stop a hostile edit of ci.yml, which runs as the pull
 * request wrote it: code-owner review of .github/ and the ruleset do that.
 */
public final class PlatformCaller {
  /** The repository that serves the platform workflows (FRAMEWORK_REPOSITORY in the validator). */
  public static final String FRAMEWORK = "udayabaski/ai-engineering-guardrails";

  /** A full commit SHA: the only ref a call may be pinned to. */
  public static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");

  /**
   * The one gate script: every result must be success, or a skipped review outside a PR or review.
   */
  public static final String GATE_SCRIPT =
      """
      { echo '## Engineering Guardrails Gate'; echo '| Workflow | Result |'; echo '|---|---|'
        echo "$RESULTS" | jq -r 'to_entries[] | "| \\(.key) | \\(.value.result) |"'; } >> "$GITHUB_STEP_SUMMARY"
      # Only the review may be skipped, and only outside pull requests (no diff to review).
      echo "$RESULTS" | jq -e --arg event "$EVENT" '
        to_entries | length > 0 and all(.[]; .value.result == "success"
          or (.key == "review" and ($event | IN("pull_request", "pull_request_review") | not) and .value.result == "skipped"))'
      """;

  /**
   * A pull request and its reviews share a group; every other run (main, the queue) has its own.
   */
  public static final String CONCURRENCY_GROUP =
      "${{ github.workflow }}-${{ (github.event_name == 'pull_request'"
          + " || github.event_name == 'pull_request_review') && github.ref || github.sha }}";

  /**
   * What cancels a run in progress: a push, or a review that can only make the result stricter (a
   * dismissal, or a request for changes from someone whose review counts: anyone else's would
   * cancel runs without changing the route). An approval or a comment waits instead.
   */
  public static final String CANCEL =
      "${{ github.event_name == 'pull_request' || (github.event_name == 'pull_request_review'"
          + " && (github.event.action == 'dismissed'"
          + " || (github.event.review.state == 'changes_requested'"
          + " && contains(fromJSON('[\"OWNER\",\"MEMBER\",\"COLLABORATOR\"]'),"
          + " github.event.review.author_association)))) }}";

  private static final YAMLMapper YAML = YAMLMapper.builder().build();
  private static final Map<String, String> SCAN_PERMISSIONS =
      Map.of("contents", "read", "security-events", "write", "actions", "read");

  private PlatformCaller() {}

  /** Whether a job's uses: value calls the given framework workflow at a full commit SHA. */
  public static boolean callsAtACommit(String uses, String workflow) {
    String prefix = FRAMEWORK + "/.github/workflows/" + workflow + "@";
    return uses.startsWith(prefix) && COMMIT.matcher(uses.substring(prefix.length())).matches();
  }

  /** Whether a workflow calls anything other than this repository's own workflows. */
  public static boolean callsOut(String workflow) {
    for (var job : YAML.readTree(workflow).path("jobs").properties()) {
      String uses = job.getValue().path("uses").asString("");
      if (!uses.isEmpty() && !uses.startsWith("./")) {
        return true;
      }
    }
    return false;
  }

  /** Whether this project's CI calls the platform workflows. */
  public static boolean thin() throws IOException {
    Path ci = Path.of(".github/workflows/ci.yml");
    return Files.isRegularFile(ci) && callsOut(Files.readString(ci));
  }

  /**
   * What is wrong with a ci.yml: in any mode, the gate; in platform mode, also every call. {@code
   * review} says whether the project has review orchestration (the enterprise profile).
   */
  public static List<String> ciProblems(String ci, boolean review) {
    List<String> problems = new ArrayList<>();
    JsonNode doc = YAML.readTree(ci);
    JsonNode jobs = doc.path("jobs");
    Set<String> ids = new TreeSet<>();
    jobs.properties().forEach(e -> ids.add(e.getKey()));
    JsonNode gate = jobs.path("gate");
    if (gate.isMissingNode()) {
      return List.of("no gate job");
    }
    Set<String> others = new TreeSet<>(ids);
    others.remove("gate");
    Set<String> needs = new TreeSet<>();
    gate.path("needs").forEach(n -> needs.add(n.asString()));
    if (!needs.equals(others)) {
      problems.add("the gate needs " + needs + ", not every other job " + others);
    }
    if (!"always()".equals(gate.path("if").asString(""))) {
      problems.add("the gate does not run if: always()");
    }
    // Exactly the gate: no shell, defaults or environment that could change what the script does.
    if (!Set.of("name", "if", "needs", "runs-on", "timeout-minutes", "steps")
            .containsAll(keys(gate))
        || !"ubuntu-latest".equals(gate.path("runs-on").asString(""))) {
      problems.add("the gate job has settings besides its name, needs, runner, timeout and step");
    }
    // Triggers: a review runs the checks again (the Risk policy sees it), a merge queue gets the
    // gate
    // on its commit, and only a push to a pull request cancels a run in progress.
    JsonNode on = doc.path("on");
    Set<String> reviewTypes = new TreeSet<>();
    on.path("pull_request_review").path("types").forEach(t -> reviewTypes.add(t.asString()));
    if (!on.has("pull_request")
        || !reviewTypes.equals(Set.of("submitted", "dismissed"))
        || !on.has("merge_group")) {
      problems.add(
          "ci.yml does not run on pull_request, pull_request_review [submitted, dismissed] and"
              + " merge_group");
    }
    if (!CONCURRENCY_GROUP.equals(doc.path("concurrency").path("group").asString(""))
        || !CANCEL.equals(doc.path("concurrency").path("cancel-in-progress").asString(""))) {
      problems.add(
          "the concurrency is not one group per pull request, cancelled by a push, a request for"
              + " changes or a dismissal");
    }
    if (doc.has("defaults") || doc.has("env")) {
      problems.add("the workflow sets defaults or env, which the gate's step would inherit");
    }
    JsonNode steps = gate.path("steps");
    JsonNode step = steps.path(0);
    JsonNode env = step.path("env");
    if (steps.size() != 1
        || !Set.of("name", "env", "run").containsAll(keys(step))
        || !GATE_SCRIPT.equals(step.path("run").asString(""))
        || !Set.of("RESULTS", "EVENT").equals(keys(env))
        || !"${{ toJSON(needs) }}".equals(env.path("RESULTS").asString(""))
        || !"${{ github.event_name }}".equals(env.path("EVENT").asString(""))) {
      problems.add("the gate does not run exactly the gate script on toJSON(needs)");
    }
    if (!callsOut(ci)) {
      return problems;
    }
    if (!Map.of("contents", "read").equals(strings(doc.path("permissions")))) {
      problems.add("workflow permissions are not exactly contents: read");
    }
    Set<String> expected =
        review
            ? Set.of("quality", "security", "codeql", "review", "report")
            : Set.of("quality", "security", "codeql");
    if (!others.equals(expected)) {
      problems.add("the jobs besides the gate are " + others + ", not " + new TreeSet<>(expected));
    }
    Set<String> pins = new TreeSet<>();
    for (String id : others) {
      JsonNode job = jobs.path(id);
      String uses = job.path("uses").asString("");
      if (!callsAtACommit(uses, id + ".yml")) {
        problems.add(id + " does not call the framework's " + id + ".yml at a full commit SHA");
      } else {
        pins.add(uses.substring(uses.indexOf('@') + 1));
      }
      problems.addAll(callProblems(id, job));
      if (id.equals("report")) {
        if (!"always()".equals(job.path("if").asString(""))
            || !"${{ toJSON(needs) }}".equals(job.path("with").path("results").asString(""))) {
          problems.add("report does not run if: always() on toJSON(needs)");
        }
      } else if (job.has("if")) {
        problems.add(id + " has an if: condition");
      }
      Map<String, String> secrets = strings(job.path("secrets"));
      boolean keyOnly =
          secrets.equals(Map.of("AI_REVIEW_API_KEY", "${{ secrets.AI_REVIEW_API_KEY }}"));
      if (job.has("secrets") && !(id.equals("review") && keyOnly)) {
        problems.add(id + " is passed secrets other than review's AI_REVIEW_API_KEY");
      }
    }
    if (pins.size() > 1) {
      problems.add("the calls are pinned to more than one commit: " + pins);
    }
    return problems;
  }

  /** What is wrong with scheduled-scans.yml: each scan on its own cron, at the given pin. */
  public static List<String> scheduledProblems(String scheduled, String pin) {
    List<String> problems = new ArrayList<>();
    JsonNode doc = YAML.readTree(scheduled);
    Set<String> crons = new TreeSet<>();
    doc.path("on").path("schedule").forEach(c -> crons.add(c.path("cron").asString()));
    JsonNode jobs = doc.path("jobs");
    Set<String> ids = new TreeSet<>();
    jobs.properties().forEach(e -> ids.add(e.getKey()));
    if (!ids.equals(Set.of("security", "codeql"))) {
      problems.add("the scheduled jobs are " + ids + ", not [codeql, security]");
    }
    Set<String> used = new TreeSet<>();
    for (String id : ids) {
      JsonNode job = jobs.path(id);
      if (!job.path("uses")
          .asString("")
          .equals(FRAMEWORK + "/.github/workflows/" + id + ".yml@" + pin)) {
        problems.add(id + " does not call the framework's " + id + ".yml at " + pin);
      }
      problems.addAll(callProblems(id, job));
      var condition =
          Pattern.compile("github\\.event\\.schedule == '([^']+)'")
              .matcher(job.path("if").asString(""));
      if (!condition.matches()
          || !crons.contains(condition.group(1))
          || !used.add(condition.group(1))) {
        problems.add(id + " does not run on a cron of its own");
      }
    }
    if (!used.equals(crons)) {
      problems.add("crons " + crons + " but the jobs run on " + used);
    }
    return problems;
  }

  /**
   * What is wrong with .github/workflows/platform-commit, the commit the project files were copied
   * from (empty when there is none): it must be exactly that one full SHA and equal the pin.
   */
  public static List<String> sourceProblems(Optional<String> file, String pin) {
    if (file.isEmpty()) {
      return List.of(
          "no .github/workflows/platform-commit: the commit the project files came from is not recorded");
    }
    String recorded = file.get();
    String commit =
        recorded.endsWith("\n") ? recorded.substring(0, recorded.length() - 1) : recorded;
    if (!COMMIT.matcher(commit).matches()) {
      return List.of(".github/workflows/platform-commit is not one full commit SHA");
    }
    if (!commit.equals(pin)) {
      return List.of(
          "the calls are pinned to "
              + pin
              + " but the project files came from "
              + commit
              + ": bring the project files to the new commit (the framework's docs, Upgrading the"
              + " pin), then record it in .github/workflows/platform-commit");
    }
    return List.of();
  }

  /** A call's permissions and inputs: what the called workflow needs, on the whole repository. */
  private static List<String> callProblems(String id, JsonNode job) {
    List<String> problems = new ArrayList<>();
    Map<String, String> permissions = strings(job.path("permissions"));
    Map<String, String> wanted =
        switch (id) {
          case "security", "codeql" -> SCAN_PERMISSIONS;
          case "review" -> Map.of("contents", "read", "pull-requests", "write");
          default -> Map.of();
        };
    if (!permissions.equals(wanted)) {
      problems.add(id + " is granted " + permissions + ", not " + new TreeMap<>(wanted));
    }
    if (!id.equals("report") && !".".equals(job.path("with").path("project-path").asString(""))) {
      problems.add(id + " does not run on project-path: .");
    }
    return problems;
  }

  private static Set<String> keys(JsonNode node) {
    Set<String> keys = new TreeSet<>();
    node.properties().forEach(e -> keys.add(e.getKey()));
    return keys;
  }

  private static Map<String, String> strings(JsonNode node) {
    Map<String, String> map = new TreeMap<>();
    node.properties().forEach(e -> map.put(e.getKey(), e.getValue().asString("")));
    return map;
  }
}
