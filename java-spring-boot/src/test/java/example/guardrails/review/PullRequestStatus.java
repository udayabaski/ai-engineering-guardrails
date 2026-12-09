package example.guardrails.review;

import example.guardrails.review.ReviewPlan.Plan;
import java.util.ArrayList;
import java.util.List;

/**
 * The risk tier as the pull request shows it: a {@code risk:<tier>} label and one comment that the
 * workflow updates on every push. It explains; the Risk policy and Review coverage checks decide.
 */
final class PullRequestStatus {
  /** The first line of the comment, so the workflow finds and updates its own comment. */
  static final String MARKER = "<!-- guardrails:risk-tier -->";

  /** Reasons listed in the comment; the rest are counted. */
  static final int MAX_REASONS = 10;

  private PullRequestStatus() {}

  /** The label for a tier: risk:very-low, risk:low, ... risk:critical. */
  static String label(ReviewPlan.Risk risk) {
    return "risk:" + risk.key().replace('_', '-');
  }

  /**
   * The comment. Reasons quote paths and lines of the pull request, which its author controls: each
   * is one inline code span with control and format characters removed, so nothing in it renders
   * (no mention, link, image or HTML) and it cannot break out of its list item.
   */
  static String comment(Plan plan, RiskPolicy.Route route) {
    StringBuilder c = new StringBuilder(MARKER).append('\n');
    c.append("### Risk tier: ").append(plan.risk().key().replace('_', ' ')).append("\n\n");
    c.append("**Route:** ").append(route(route));
    if (!plan.reviewers().isEmpty()) {
      List<String> names = new ArrayList<>();
      plan.reviewers().keySet().forEach(r -> names.add(code(r)));
      c.append("; AI reviewers: ").append(String.join(", ", names));
    }
    c.append("\n\n");
    if (!route.enforce()) {
      c.append(
          "The risk policy is in advisory mode: it reports what is missing and does not block.\n\n");
    }
    List<String> reasons = plan.reasons();
    c.append("<details><summary>Why (")
        .append(reasons.size())
        .append(reasons.size() == 1 ? " reason" : " reasons")
        .append(")</summary>\n\n");
    reasons.stream().limit(MAX_REASONS).forEach(r -> c.append("- ").append(code(r)).append('\n'));
    if (reasons.size() > MAX_REASONS) {
      c.append("- and ").append(reasons.size() - MAX_REASONS).append(" more\n");
    }
    c.append("\n</details>\n\n");
    c.append(
        "<sub>Classified by the base branch's harness and guardrails.yaml, so a pull request cannot"
            + " change its own tier. Updated on every push.</sub>\n");
    return c.toString();
  }

  private static String route(RiskPolicy.Route route) {
    List<String> parts = new ArrayList<>();
    if (route.approvals() == 0) {
      parts.add("no human approval");
    } else {
      parts.add(
          route.approvals()
              + (route.approvals() == 1 ? " human approval" : " human approvals")
              + (route.maintainer() ? ", one by a maintainer" : ""));
    }
    if (route.designProposal()) {
      parts.add("a design proposal");
    }
    if (route.autoMerge()) {
      parts.add("may merge on green checks alone");
    }
    return String.join("; ", parts);
  }

  /** Longest reason shown, in code points. */
  static final int MAX_REASON = 200;

  /**
   * One inline code span of {@code text}: whitespace runs flattened to one space, control, format,
   * unassigned and private-use characters removed, backticks replaced (nothing can close the span),
   * and cut at {@link #MAX_REASON} code points, never inside a surrogate pair. In a list item a
   * {@code |} is plain text, so it is not escaped.
   */
  static String code(String text) {
    StringBuilder plain = new StringBuilder();
    int[] kept = {0};
    boolean[] space = {false};
    text.strip()
        .codePoints()
        .forEach(cp -> {
          if (kept[0] > MAX_REASON) {
            return;
          }
          int type = Character.getType(cp);
          if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
            space[0] = plain.length() > 0;
            return;
          }
          if (type == Character.CONTROL
              || type == Character.FORMAT
              || type == Character.UNASSIGNED
              || type == Character.PRIVATE_USE
              || type == Character.SURROGATE) {
            return;
          }
          if (space[0]) {
            plain.append(' ');
            kept[0]++;
            space[0] = false;
          }
          plain.appendCodePoint(cp == '`' ? '\'' : cp);
          kept[0]++;
        });
    String flat = plain.toString();
    if (flat.codePointCount(0, flat.length()) > MAX_REASON) {
      flat = flat.substring(0, flat.offsetByCodePoints(0, MAX_REASON)) + "...";
    }
    return "`" + (flat.isEmpty() ? " " : flat) + "`";
  }
}
