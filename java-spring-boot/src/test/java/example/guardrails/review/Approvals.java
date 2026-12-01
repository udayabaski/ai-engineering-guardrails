package example.guardrails.review;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A maintainer's decisions that the gate cannot make: resolving an escalation, or accepting the
 * risk of a HIGH or CRITICAL finding set aside as not-applicable. Each is a pull request comment by
 * someone with admin or maintain permission who is not the pull request author, naming the exact
 * diff it approves:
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
   * The keys approved for {@code fingerprint}, each with its approver, from comments given as JSON
   * lines {@code {"author": ..., "body": ..., "created_at": ..., "updated_at": ...}}. The workflow
   * passes only comments by people with admin or maintain permission; this also ignores, as a
   * second line of defence, comments by the pull request author or a bot, edited comments (their
   * text may not be what the approver wrote), unreadable lines, and approvals for any other
   * fingerprint.
   */
  static Map<String, String> parse(String jsonLines, String fingerprint, String pullRequestAuthor) {
    JsonMapper json = JsonMapper.builder().build();
    Map<String, String> approved = new LinkedHashMap<>();
    for (String line : jsonLines.split("\n")) {
      if (line.isBlank()) {
        continue;
      }
      JsonNode comment;
      try {
        comment = json.readTree(line);
      } catch (JacksonException e) {
        continue;
      }
      String author = comment.path("author").asString("");
      boolean edited =
          comment.has("updated_at")
              && !comment
                  .path("updated_at")
                  .asString("")
                  .equals(comment.path("created_at").asString(""));
      if (author.isBlank()
          || author.equalsIgnoreCase(pullRequestAuthor)
          || author.endsWith("[bot]")
          || edited) {
        continue;
      }
      Matcher m = LINE.matcher(comment.path("body").asString("").replace("\r\n", "\n"));
      while (m.find()) {
        if (m.group(1).equals(fingerprint)) {
          approved.putIfAbsent(
              m.group(3) != null
                  ? escalation(m.group(3))
                  : finding(m.group(4).replaceAll("\\s+", " ")),
              author);
        }
      }
    }
    return approved;
  }
}
