package example.guardrails.review;

import example.guardrails.review.ReviewPlan.Plan;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Risk-based routing: what a change's tier requires before it may merge (guardrails.yaml:
 * review.tiers), and whether the pull request meets it.
 *
 * <ul>
 *   <li><b>Approvals</b>: distinct human approvals of the current head commit, from people with
 *       write, maintain or admin permission who are not the pull request author. An approval of an
 *       earlier commit is stale. A request for changes from such a person blocks.
 *   <li><b>Maintainer</b>: at least one of those approvals is from someone with maintain or admin
 *       permission (the stand-in for domain and architecture review until approvers are teams).
 *   <li><b>Design proposal</b>: the pull request description links a proposal in the proposal
 *       directory that exists in the change's tree and has every required section.
 *   <li><b>Auto-merge</b>: whether the tier may merge without a human once every check passes.
 * </ul>
 *
 * In {@code advisory} mode the check reports what is missing and passes; in {@code enforce} mode it
 * fails. Advisory mode is how a team starts (measure first), and how a repository with a single
 * maintainer, who cannot approve their own pull requests, runs it.
 */
final class RiskPolicy {
  /** What the tier requires. */
  record Route(
      String tier,
      int approvals,
      boolean maintainer,
      boolean designProposal,
      boolean autoMerge,
      boolean enforce) {}

  /** One reviewer's latest decisive review, as the workflow passes it. */
  record Review(String author, String state, String commit, String role) {}

  /** The outcome: what was required, what held, what is missing. */
  record Result(
      Route route,
      List<String> approvers,
      List<String> satisfied,
      List<String> missing,
      boolean passed) {}

  private static final Set<String> WRITE = Set.of("write", "maintain", "admin");
  private static final Set<String> MAINTAIN = Set.of("maintain", "admin");
  private static final Pattern FENCE = Pattern.compile("(?ms)^\\s*(```|~~~).*?^\\s*\\1[^\\n]*$");
  private static final Pattern HEADING = Pattern.compile("(?m)^#{1,6}\\s+(.+?)\\s*#*\\s*$");

  private final JsonNode review;

  RiskPolicy(JsonNode registry) {
    this.review = registry.at("/review");
  }

  Route route(Plan plan) {
    JsonNode tier = review.at("/tiers/" + plan.risk().key());
    return new Route(
        plan.risk().key(),
        tier.path("approvals").asInt(1),
        tier.path("maintainer").asBoolean(false),
        tier.path("design_proposal").asBoolean(false),
        tier.path("auto_merge").asBoolean(false),
        "enforce".equals(review.path("policy_mode").asString("advisory")));
  }

  /**
   * Checks {@code plan}'s route against the pull request: its reviews (JSON lines {@code {author,
   * state, commit_id, role}}, one per review), its author, its head commit and description, and the
   * change's tree for the design proposal.
   */
  Result check(
      Plan plan,
      String reviewLines,
      String pullRequestAuthor,
      String headCommit,
      String description,
      Path project) {
    Route route = route(plan);
    List<String> satisfied = new ArrayList<>();
    List<String> missing = new ArrayList<>();
    Map<String, Review> latest = latestDecisive(reviewLines, pullRequestAuthor);
    List<String> approvers = new ArrayList<>();
    boolean maintainerApproved = false;
    for (Review r : latest.values()) {
      boolean qualified = WRITE.contains(r.role());
      if (!qualified) {
        continue;
      }
      if ("CHANGES_REQUESTED".equals(r.state())) {
        missing.add("@" + r.author() + " requested changes");
      } else if ("APPROVED".equals(r.state())) {
        if (r.commit().equals(headCommit)) {
          approvers.add(r.author());
          maintainerApproved |= MAINTAIN.contains(r.role());
        } else {
          missing.add("@" + r.author() + " approved an earlier commit (stale; approve the head)");
        }
      }
    }
    if (approvers.size() >= route.approvals()) {
      satisfied.add(
          route.approvals() == 0
              ? "no human approval required"
              : approvers.size() + " of " + route.approvals() + " approval(s) on the head commit");
    } else {
      missing.add(
          route.approvals()
              + " approval(s) of the head commit required by someone with write access other than"
              + " the author; have "
              + approvers.size());
    }
    if (route.maintainer()) {
      if (maintainerApproved) {
        satisfied.add("approved by a maintainer");
      } else {
        missing.add("an approval by a maintainer (maintain or admin permission) is required");
      }
    }
    if (route.designProposal()) {
      checkProposal(description, project)
          .ifPresentOrElse(
              missing::add,
              () -> satisfied.add("design proposal linked with every required section"));
    }
    boolean ok = missing.isEmpty();
    return new Result(route, approvers, satisfied, missing, ok || !route.enforce());
  }

  /**
   * The problem with the linked design proposal, if any. Any link ending in {@code
   * <directory><name>.md} counts (a relative path, a repository-root path, a Markdown link or a
   * GitHub URL); the file is looked up in the change's tree (the pull request's head, so a proposal
   * merged earlier also counts). The first link that holds satisfies the check; otherwise the first
   * link's problem is reported.
   */
  Optional<String> checkProposal(String description, Path project) {
    String dir = review.at("/design_proposal/directory").asString("docs/proposals/");
    Matcher link =
        Pattern.compile("(?<![\\w.-])" + Pattern.quote(dir) + "([\\w.-]+\\.md)")
            .matcher(description);
    Optional<String> first = Optional.empty();
    boolean any = false;
    while (link.find()) {
      any = true;
      Optional<String> problem = checkProposalFile(dir + link.group(1), project);
      if (problem.isEmpty()) {
        return problem;
      }
      if (first.isEmpty()) {
        first = problem;
      }
    }
    return any
        ? first
        : Optional.of(
            "a design proposal is required: link "
                + dir
                + "<name>.md in the pull request description");
  }

  private Optional<String> checkProposalFile(String name, Path project) {
    Path file = project.resolve(name).normalize();
    String text;
    try {
      // Real paths: a symbolic link in the proposal directory must not point outside it.
      Path root = project.resolve(name).getParent().toRealPath();
      if (!Files.isRegularFile(file) || !file.toRealPath().startsWith(root)) {
        return Optional.of("design proposal " + name + " does not exist in this change");
      }
      text = Files.readString(file);
    } catch (IOException e) {
      return Optional.of("design proposal " + name + " does not exist in this change");
    }
    // Headings inside fenced code blocks are examples, not sections.
    String prose = FENCE.matcher(text).replaceAll("");
    Set<String> headings = new TreeSet<>();
    Matcher m = HEADING.matcher(prose);
    while (m.find()) {
      headings.add(m.group(1).strip().toLowerCase(Locale.ROOT));
    }
    List<String> absent = new ArrayList<>();
    for (JsonNode section : review.at("/design_proposal/sections")) {
      if (!headings.contains(section.asString().toLowerCase(Locale.ROOT))) {
        absent.add(section.asString());
      }
    }
    return absent.isEmpty()
        ? Optional.empty()
        : Optional.of(
            "design proposal " + name + " lacks section(s): " + String.join(", ", absent));
  }

  /**
   * Each reviewer's latest decisive review (approved, changes requested or dismissed; a comment
   * does not change a decision). Ignores the pull request author, bots and unreadable lines.
   * "Latest" is by submitted_at, then review id, never by line order: an older approval must not
   * replace a newer request for changes however the API pages arrive. Lines without either field
   * fall back to their order.
   */
  static Map<String, Review> latestDecisive(String reviewLines, String pullRequestAuthor) {
    JsonMapper json = JsonMapper.builder().build();
    Map<String, Review> latest = new LinkedHashMap<>();
    Map<String, String> latestAt = new LinkedHashMap<>();
    for (String line : reviewLines.split("\n")) {
      if (line.isBlank()) {
        continue;
      }
      JsonNode node;
      try {
        node = json.readTree(line);
      } catch (JacksonException e) {
        continue;
      }
      String author = node.path("author").asString("");
      String state = node.path("state").asString("");
      if (author.isBlank()
          || author.equalsIgnoreCase(pullRequestAuthor)
          || author.endsWith("[bot]")
          || !Set.of("APPROVED", "CHANGES_REQUESTED", "DISMISSED").contains(state)) {
        continue;
      }
      String key = author.toLowerCase(Locale.ROOT);
      // ISO-8601 UTC timestamps sort as text; the id (zero-padded) breaks ties.
      String at =
          node.path("submitted_at").asString("")
              + String.format(Locale.ROOT, "%020d", node.path("id").asLong(0));
      String previous = latestAt.get(key);
      if (previous != null && at.compareTo(previous) < 0) {
        continue;
      }
      latestAt.put(key, at);
      latest.put(
          key,
          new Review(
              author,
              state,
              node.path("commit_id").asString(""),
              node.path("role").asString("none")));
    }
    return latest;
  }

  /** The route and the check as Markdown, for the job summary. */
  static String report(Plan plan, Result result) {
    Route route = result.route();
    StringBuilder out = new StringBuilder("## Risk policy\n\n");
    out.append("Tier: **").append(route.tier().toUpperCase(Locale.ROOT)).append("**");
    out.append(plan.areas().isEmpty() ? "\n" : " (" + String.join(", ", plan.areas()) + ")\n");
    // A reason quotes the change (an added line), so it renders as code, never as Markdown.
    plan.reasons()
        .forEach(r -> out.append("- because ").append(IndependentReview.safe(r, 300)).append('\n'));
    out.append("\nRoute: ")
        .append(
            route.approvals() == 0 ? "no human approval" : route.approvals() + " human approval(s)")
        .append(route.maintainer() ? ", one by a maintainer" : "")
        .append(route.designProposal() ? ", design proposal" : "")
        .append(route.autoMerge() ? ", eligible for auto-merge" : "")
        .append(
            plan.reviewers().isEmpty()
                ? ""
                : "; AI reviewers: " + String.join(", ", plan.reviewers().keySet()))
        .append('\n');
    result.satisfied().forEach(s -> out.append("- held: ").append(s).append('\n'));
    result.missing().forEach(m -> out.append("- **missing:** ").append(m).append('\n'));
    out.append("\nMode: ").append(route.enforce() ? "enforce" : "advisory").append(". ");
    if (result.missing().isEmpty()) {
      out.append("Decision: **route satisfied**\n");
    } else if (route.enforce()) {
      out.append("Decision: **blocked** (re-run this job after the approvals arrive)\n");
    } else {
      out.append("Decision: **would block in enforce mode** (passes in advisory mode)\n");
    }
    return out.toString();
  }
}
