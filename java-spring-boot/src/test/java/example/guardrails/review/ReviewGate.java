package example.guardrails.review;

import example.guardrails.SchemaValidator;
import example.guardrails.review.ReviewPlan.Plan;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/**
 * Review aggregator and engineering decision. A change passes only if every required reviewer has a
 * completed, schema-valid review, written by that reviewer and bound to the current diff, that
 * approves the change; no HIGH or CRITICAL finding is left unverified or set aside without a human;
 * every claimed verification names a test that ran and passed on this commit; and no reviewer
 * escalated unless a maintainer approved it for this exact diff (see {@link Approvals}).
 *
 * <table>
 *   <caption>Gate decision</caption>
 *   <tr><th>Review</th><th>Gate</th></tr>
 *   <tr><td>missing, invalid, stale, incomplete, or another reviewer's</td><td>block</td></tr>
 *   <tr><td>decision CHANGES_REQUIRED</td><td>block</td></tr>
 *   <tr><td>decision ESCALATE</td><td>block until a maintainer approves this diff</td></tr>
 *   <tr><td>HIGH or CRITICAL finding, verification required</td><td>block</td></tr>
 *   <tr><td>HIGH or CRITICAL finding, not-applicable</td><td>block until a maintainer approves
 *   this diff</td></tr>
 *   <tr><td>verification passed, but the named test does not exist, run or pass</td><td>block</td>
 *   </tr>
 *   <tr><td>APPROVED, every required verification passed</td><td>pass</td></tr>
 * </table>
 */
final class ReviewGate {
  private static final Set<String> BLOCKING = Set.of("CRITICAL", "HIGH");

  /** The outcome: passed or not, why, and the deduplicated findings. */
  record Decision(
      boolean passed, List<String> problems, List<String> warnings, List<String> findings) {}

  private ReviewGate() {}

  static Decision decide(
      Plan plan,
      Map<String, JsonNode> reviews,
      String fingerprint,
      JsonNode schema,
      Set<String> policyIds,
      Function<String, Optional<String>> evidenceProblem,
      Set<String> approvals) {
    List<String> problems = new ArrayList<>();
    List<String> warnings = new ArrayList<>();
    Map<String, String> findings = new LinkedHashMap<>();
    Map<String, String> severities = new LinkedHashMap<>();

    for (String reviewer : plan.reviewers().keySet()) {
      JsonNode review = reviews.get(reviewer);
      if (review == null) {
        problems.add(reviewer + ": required review is missing (.reviews/" + reviewer + ".json)");
        continue;
      }
      List<String> errors = SchemaValidator.validate(schema, review);
      if (!errors.isEmpty()) {
        problems.add(reviewer + ": invalid review: " + String.join("; ", errors));
        continue;
      }
      String bound = review.at("/binding/diff_fingerprint").asString("");
      if (!fingerprint.equals(bound)) {
        problems.add(
            reviewer
                + ": stale review: recorded for commit "
                + review.at("/binding/commit").asString("?")
                + "; the change has been modified since, review it again");
        continue;
      }
      String author = review.get("reviewer").asString();
      if (!reviewer.equals(author)) {
        problems.add(
            reviewer
                + ": review is written by "
                + author
                + ", not "
                + reviewer
                + "; record it with tools/review/review.sh record --reviewer "
                + reviewer);
        continue;
      }
      if (!"completed".equals(review.get("status").asString())) {
        problems.add(
            reviewer + ": review is incomplete; unverified: " + review.get("unverified_areas"));
        continue;
      }
      if (!review.get("unverified_areas").isEmpty()) {
        warnings.add(reviewer + ": did not verify " + review.get("unverified_areas"));
      }
      String verdict = review.get("decision").asString();
      if ("CHANGES_REQUIRED".equals(verdict)) {
        problems.add(
            reviewer + ": requested changes; fix them and record a new review of the changed code");
      }
      if ("ESCALATE".equals(verdict) && !approvals.contains(Approvals.escalation(reviewer))) {
        problems.add(
            reviewer
                + ": escalated to a human; a maintainer resolves it with a pull request comment: "
                + Approvals.comment(fingerprint, Approvals.escalation(reviewer)));
      }
      for (JsonNode finding : review.get("findings")) {
        String policy = finding.get("policy_id").asString();
        if (!"OTHER".equals(policy) && !policyIds.contains(policy)) {
          problems.add(reviewer + ": unknown policy_id " + policy + " (guardrails.yaml)");
        }
        String severity = finding.get("severity").asString();
        String where = finding.get("file").asString() + ":" + finding.get("line").asInt();
        String key = where + " " + finding.get("category").asString();
        String status = finding.at("/verification/status").asString();
        String evidence = finding.at("/verification/evidence").asString("");
        findings.merge(
            key,
            severity + " " + key + " (" + reviewer + ", " + status + ")",
            (a, b) -> a.substring(0, a.length() - 1) + ", " + reviewer + ")");
        severities.merge(key, severity, ReviewGate::higher);
        if ("passed".equals(status)) {
          Optional<String> problem =
              evidence.isBlank()
                  ? Optional.of("no evidence named")
                  : evidenceProblem.apply(evidence);
          problem.ifPresent(p ->
              problems.add(
                  reviewer
                      + ": "
                      + key
                      + " claims verification passed, but evidence \""
                      + evidence
                      + "\" does not hold on this commit: "
                      + p));
        } else if ("required".equals(status) && BLOCKING.contains(severity)) {
          problems.add(
              reviewer
                  + ": "
                  + severity
                  + " "
                  + key
                  + " is unverified: add the "
                  + finding.at("/verification/type").asString()
                  + " it requires and record the review again");
        } else if ("not-applicable".equals(status)
            && BLOCKING.contains(severity)
            && !approvals.contains(Approvals.finding(key))) {
          problems.add(
              reviewer
                  + ": "
                  + severity
                  + " "
                  + key
                  + " is set aside as not-applicable; prove the fix with a test, or a maintainer"
                  + " accepts the risk with a pull request comment: "
                  + Approvals.comment(fingerprint, Approvals.finding(key)));
        }
      }
    }
    return new Decision(problems.isEmpty(), problems, warnings, List.copyOf(findings.values()));
  }

  private static String higher(String a, String b) {
    List<String> order = List.of("LOW", "MEDIUM", "HIGH", "CRITICAL");
    return order.indexOf(a) >= order.indexOf(b) ? a : b;
  }
}
