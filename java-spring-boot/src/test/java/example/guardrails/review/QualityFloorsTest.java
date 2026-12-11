package example.guardrails.review;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

class QualityFloorsTest {
  private static final String BASE =
      """
      quality:
        coverage: {line: 80, branch: 70}
        mutation: 70
        spotbugs: {threshold: Low, effort: Max}
      """;

  @Test
  void unchangedOrRaisedFloorsAreNotLowered() {
    assertThat(QualityFloors.lowered(yaml(BASE), yaml(BASE))).isEmpty();
    assertThat(
            QualityFloors.lowered(
                yaml(BASE),
                yaml(
                    """
                    quality:
                      coverage: {line: 85, branch: 70.5}
                      mutation: 75
                      spotbugs: {threshold: low, effort: max}
                    """)))
        .isEmpty();
  }

  @Test
  void everyLoweredFloorIsReported() {
    JsonNode head =
        yaml(
            """
            quality:
              coverage: {line: 79, branch: 50}
              mutation: 69
              spotbugs: {threshold: Medium, effort: Default}
            """);

    assertThat(QualityFloors.lowered(yaml(BASE), head))
        .containsExactly(
            "quality.coverage.line: 80 -> 79",
            "quality.coverage.branch: 70 -> 50",
            "quality.mutation: 70 -> 69",
            "quality.spotbugs.threshold: Low -> Medium",
            "quality.spotbugs.effort: Max -> Default");
  }

  /** Stricter SpotBugs settings raise the floor; Default and More are the same effort. */
  @Test
  void stricterSpotBugsSettingsAreNotLowered() {
    JsonNode base = yaml("quality:\n  spotbugs: {threshold: High, effort: Default}\n");

    assertThat(
            QualityFloors.lowered(
                base, yaml("quality:\n  spotbugs: {threshold: Medium, effort: More}\n")))
        .isEmpty();
    assertThat(
            QualityFloors.lowered(
                base, yaml("quality:\n  spotbugs: {threshold: Low, effort: Max}\n")))
        .isEmpty();
    assertThat(
            QualityFloors.lowered(
                yaml("quality:\n  spotbugs: {effort: More}\n"),
                yaml("quality:\n  spotbugs: {effort: Min}\n")))
        .containsExactly("quality.spotbugs.effort: More -> Min");
  }

  /** A base value the check cannot read fails closed: it is reported, never skipped. */
  @Test
  void anUnreadableBaseFloorCountsAsLowered() {
    JsonNode base =
        yaml("quality:\n  coverage: {line: \"80\", branch: 70}\n  spotbugs: {effort: Extreme}\n");
    JsonNode head =
        yaml("quality:\n  coverage: {line: 10, branch: 70}\n  spotbugs: {effort: Max}\n");

    assertThat(QualityFloors.lowered(base, head))
        .containsExactly(
            "quality.coverage.line: 80 -> 10", "quality.spotbugs.effort: Extreme -> Max");
  }

  /** Deleting a floor, or replacing it with something that is not a floor, lowers it. */
  @Test
  void aRemovedOrUnreadableFloorCountsAsLowered() {
    JsonNode head =
        yaml(
            """
            quality:
              coverage: {line: "eighty"}
              spotbugs: {threshold: None}
            """);

    assertThat(QualityFloors.lowered(yaml(BASE), head))
        .containsExactly(
            "quality.coverage.line: 80 -> eighty",
            "quality.coverage.branch: 70 -> (removed)",
            "quality.mutation: 70 -> (removed)",
            "quality.spotbugs.threshold: Low -> None",
            "quality.spotbugs.effort: Max -> (removed)");
  }

  /** A floor the base did not have (the standard profile has no mutation floor) is new. */
  @Test
  void aFloorTheBaseDidNotHaveIsNeverLowered() {
    JsonNode base = yaml("quality:\n  coverage: {line: 80, branch: 70}\n");

    assertThat(QualityFloors.lowered(base, yaml("quality:\n  coverage: {line: 80, branch: 70}\n")))
        .isEmpty();
    assertThat(QualityFloors.lowered(base, yaml(BASE))).isEmpty();
  }

  @Test
  void aMaintainerCanApproveLoweringAFloorForOneDiff() {
    String current = "sha256:" + "1".repeat(64);
    String other = "sha256:" + "0".repeat(64);
    String comments =
        "{\"author\":\"maintainer\",\"body\":\"/approve-review "
            + current
            + " floor quality.coverage.branch\\nreason: legacy module removed\"}\n"
            + "{\"author\":\"maintainer\",\"body\":\"/approve-review "
            + current
            + " floor coverage.line\"}\n"
            + "{\"author\":\"author\",\"body\":\"/approve-review "
            + current
            + " floor quality.mutation\"}\n";

    // not under quality., or by the pull request author: neither counts
    assertThat(Approvals.parse(comments, current, "author"))
        .containsExactly(
            Map.entry(
                Approvals.floor(QualityFloors.key("/quality/coverage/branch")), "maintainer"));
    assertThat(Approvals.parse(comments, other, "author")).isEmpty();
  }

  private static JsonNode yaml(String text) {
    return YAMLMapper.builder().build().readTree(text);
  }
}
