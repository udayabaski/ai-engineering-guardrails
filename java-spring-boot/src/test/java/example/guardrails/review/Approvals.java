package example.guardrails.review;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A maintainer's decisions that the gate cannot make: resolving an escalation, or accepting the
 * risk of a HIGH or CRITICAL finding set aside as not-applicable. Each is a pull request comment by
 * a maintainer (the workflow keeps only comments by owners, members and collaborators) that names
 * the exact diff it approves:
 *
 * <pre>
 *   /approve-review sha256:&lt;diff fingerprint&gt; escalation &lt;reviewer&gt;
 *   /approve-review sha256:&lt;diff fingerprint&gt; finding &lt;file&gt;:&lt;line&gt; &lt;CATEGORY&gt;
 * </pre>
 *
 * Text after the approval line (a reason) is kept in the comment, not parsed. Any change to the
 * pull request changes the fingerprint, so an approval never carries over to code it was not given
 * for. The gate prints the exact line to post.
 */
final class Approvals {
  private static final Pattern LINE =
      Pattern.compile(
          "^/approve-review\\s+(sha256:[0-9a-f]{64})\\s+(escalation\\s+(\\S+)|finding\\s+(\\S+:\\d+\\s+[A-Z0-9_]+))\\s*$",
          Pattern.MULTILINE);

  private Approvals() {}

  /** The approval key for an escalation by {@code reviewer}. */
  static String escalation(String reviewer) {
    return "escalation " + reviewer;
  }

  /** The approval key for a finding ({@code file:line CATEGORY}). */
  static String finding(String key) {
    return "finding " + key;
  }

  /** The comment line that approves {@code key} for the diff with {@code fingerprint}. */
  static String comment(String fingerprint, String key) {
    return "/approve-review " + fingerprint + " " + key;
  }

  /**
   * The keys approved for {@code fingerprint}, from comments given as JSON lines {@code {"author":
   * ..., "body": ...}}. Approvals for any other fingerprint are ignored.
   */
  static Set<String> parse(String jsonLines, String fingerprint) {
    JsonMapper json = JsonMapper.builder().build();
    Set<String> approved = new LinkedHashSet<>();
    for (String line : jsonLines.split("\n")) {
      if (line.isBlank()) {
        continue;
      }
      JsonNode comment = json.readTree(line);
      Matcher m = LINE.matcher(comment.path("body").asString(""));
      while (m.find()) {
        if (m.group(1).equals(fingerprint)) {
          approved.add(
              m.group(3) != null
                  ? escalation(m.group(3))
                  : finding(m.group(4).replaceAll("\\s+", " ")));
        }
      }
    }
    return approved;
  }
}
