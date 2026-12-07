package example.guardrails.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import example.guardrails.review.Capacity.Config;
import example.guardrails.review.Capacity.Decision;
import example.guardrails.review.Capacity.Memory;
import example.guardrails.review.Capacity.PullRequest;
import example.guardrails.review.Capacity.Signals;
import example.guardrails.review.Capacity.State;
import example.guardrails.review.ReviewPlan.Risk;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** The capacity controller: bands, hysteresis, signals, and the command that runs it. */
class CapacityTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final JsonNode REGISTRY = registry();
  private static final Config CONFIG = Config.from(REGISTRY);

  /** A Monday, so working-day arithmetic is easy to follow. */
  private static final Instant MONDAY_9AM = Instant.parse("2026-12-07T09:00:00Z");

  private static JsonNode registry() {
    try {
      return YAMLMapper.builder().build().readTree(Files.readString(Path.of("guardrails.yaml")));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Instant at(int hour) {
    return MONDAY_9AM.plus(Duration.ofHours(hour - 9));
  }

  @Nested
  class Controller {
    /**
     * The illustrative day from "AI Can Write Code Faster Than Humans Can Review It. Now What?"
     * (Layer seven): the controller throttles on the way up at once, keeps throttling at 82%, opens
     * the recovery window at 68% and resumes normal concurrency at 62% an hour later.
     */
    @Test
    void theIllustrativeDayFromTheArticle() {
      int[][] day = {{9, 55}, {10, 78}, {11, 92}, {12, 115}, {14, 82}, {15, 68}, {16, 62}};
      State[] expected = {
        State.NORMAL,
        State.FINISH,
        State.THROTTLE,
        State.PAUSE,
        State.THROTTLE,
        State.RECOVERING,
        State.NORMAL
      };
      Memory memory = Memory.START;
      List<State> states = new ArrayList<>();
      for (int[] reading : day) {
        Decision d = Capacity.decide(CONFIG, memory, reading[1], at(reading[0]));
        states.add(d.state());
        memory = d.memory();
      }
      assertThat(states).containsExactly(expected);
    }

    @Test
    void theBandsMatchTheArticle() {
      assertThat(Capacity.band(CONFIG, 59.9)).isEqualTo(State.NORMAL);
      assertThat(Capacity.band(CONFIG, 60)).isEqualTo(State.HOLD);
      assertThat(Capacity.band(CONFIG, 75)).isEqualTo(State.FINISH);
      assertThat(Capacity.band(CONFIG, 85)).isEqualTo(State.THROTTLE);
      assertThat(Capacity.band(CONFIG, 100)).isEqualTo(State.THROTTLE);
      assertThat(Capacity.band(CONFIG, 100.1)).isEqualTo(State.PAUSE);
      assertThat(State.PAUSE.admission).isEqualTo("paused");
      assertThat(State.RECOVERING.admission)
          .as("recovering still throttles")
          .isEqualTo("throttled");
    }

    @Test
    void itDoesNotFlipFlopAroundTheThrottleBand() {
      Memory memory = Memory.START;
      List<State> states = new ArrayList<>();
      double[] pressures = {86, 84, 86, 84, 80, 76};
      for (int i = 0; i < pressures.length; i++) {
        Decision d = Capacity.decide(CONFIG, memory, pressures[i], at(9).plusSeconds(600L * i));
        states.add(d.state());
        memory = d.memory();
      }
      assertThat(states).containsOnly(State.THROTTLE);
    }

    @Test
    void theRecoveryWindowRestartsWhenPressureRisesAgain() {
      Memory memory = new Memory(State.THROTTLE, null);
      Decision below = Capacity.decide(CONFIG, memory, 65, at(13));
      assertThat(below.state()).isEqualTo(State.RECOVERING);
      assertThat(below.recoverySince()).isEqualTo(at(13));
      Decision tooEarly = Capacity.decide(CONFIG, below.memory(), 60, at(13).plusSeconds(1800));
      assertThat(tooEarly.state()).as("30 of 60 minutes").isEqualTo(State.RECOVERING);
      assertThat(tooEarly.recoverySince()).as("the window keeps its start").isEqualTo(at(13));
      Decision rise = Capacity.decide(CONFIG, tooEarly.memory(), 72, at(14));
      assertThat(rise.state()).isEqualTo(State.THROTTLE);
      assertThat(rise.recoverySince()).isNull();
      Decision again = Capacity.decide(CONFIG, rise.memory(), 50, at(14).plusSeconds(600));
      assertThat(again.state()).isEqualTo(State.RECOVERING);
      assertThat(again.recoverySince()).as("a new window").isEqualTo(at(14).plusSeconds(600));
      Decision spike = Capacity.decide(CONFIG, again.memory(), 130, at(15));
      assertThat(spike.state()).isEqualTo(State.PAUSE);
    }

    @Test
    void withoutThrottlingTheStateFollowsTheBandBothWays() {
      Decision up = Capacity.decide(CONFIG, Memory.START, 80, at(9));
      assertThat(up.state()).isEqualTo(State.FINISH);
      Decision down = Capacity.decide(CONFIG, up.memory(), 40, at(10));
      assertThat(down.state())
          .as("finish-first is not throttling: no window")
          .isEqualTo(State.NORMAL);
    }

    @Test
    void bandsThatDoNotRiseOrARecoveryAtTheThrottleBandAreRejected() {
      assertThatThrownBy(() ->
              Config.from(
                  YAMLMapper.builder()
                      .build()
                      .readTree("capacity:\n  bands: {hold: 80, finish: 75, throttle: 85}\n")))
          .hasMessageContaining("must rise");
      assertThatThrownBy(() ->
              Config.from(
                  YAMLMapper.builder().build().readTree("capacity:\n  recovery_below: 85\n")))
          .hasMessageContaining("recovery_below");
      assertThatThrownBy(() ->
              Config.from(YAMLMapper.builder().build().readTree("capacity:\n  reviewers: 0\n")))
          .hasMessageContaining("positive");
    }
  }

  @Nested
  class Demand {
    private List<PullRequest> perDay(int count, Risk tier, Instant day) {
      List<PullRequest> prs = new ArrayList<>();
      for (int i = 0; i < count; i++) {
        prs.add(new PullRequest(i, day.minusSeconds(60L * i), tier, true));
      }
      return prs;
    }

    private Config team(int reviewers) {
      return Config.from(
          YAMLMapper.builder()
              .build()
              .readTree(
                  "capacity:\n  reviewers: "
                      + reviewers
                      + "\n  review_minutes_per_day: 60\n  window_days: 1\n"));
    }

    @Test
    void theArticlesTeamGoesFrom67To267PercentWhenAiQuadruplesArrivals() {
      // Ten reviewers, an hour a day each, 20 minutes per (medium) review: 30 PRs of capacity.
      Instant friday = Instant.parse("2026-12-11T17:00:00Z");
      Signals before =
          Capacity.signals(team(10), perDay(20, Risk.MEDIUM, friday), List.of(), List.of(), friday);
      Signals after =
          Capacity.signals(team(10), perDay(80, Risk.MEDIUM, friday), List.of(), List.of(), friday);
      assertThat(Math.round(before.review().percent())).isEqualTo(67);
      assertThat(Math.round(after.review().percent())).isEqualTo(267);
      assertThat(Capacity.band(CONFIG, after.pressure())).isEqualTo(State.PAUSE);
    }

    @Test
    void riskRoutingLowersDemandBecauseVeryLowChangesNeedNoReviewer() {
      Instant friday = Instant.parse("2026-12-11T17:00:00Z");
      List<PullRequest> mix = new ArrayList<>(perDay(40, Risk.VERY_LOW, friday));
      mix.addAll(perDay(40, Risk.MEDIUM, friday));
      Signals s = Capacity.signals(team(10), mix, List.of(), List.of(), friday);
      assertThat(Math.round(s.review().percent()))
          .as("80 PRs, but only the 40 medium ones cost review time")
          .isEqualTo(133);
    }

    @Test
    void demandIsPerWorkingDayAndOnlyCountsTheWindow() {
      Instant monday = Instant.parse("2026-12-14T12:00:00Z");
      List<PullRequest> prs =
          List.of(
              new PullRequest(1, monday.minus(Duration.ofDays(1)), Risk.MEDIUM, true), // Sunday
              new PullRequest(2, monday.minus(Duration.ofDays(30)), Risk.CRITICAL, false));
      Signals s = Capacity.signals(CONFIG, prs, List.of(), List.of(), monday);
      assertThat(s.review().measured()).startsWith("1 PR(s) in");
      assertThat(Capacity.workingDays(monday, 3)).as("Monday, Sunday, Saturday").isEqualTo(1);
      assertThat(Capacity.workingDays(monday, 5)).as("Thursday to Monday").isEqualTo(3);
      assertThat(Capacity.workingDays(Instant.parse("2026-12-13T12:00:00Z"), 2))
          .as("a weekend-only window still divides by one")
          .isEqualTo(1);
      assertThat(s.backlog()).isEqualTo(1);
    }

    @Test
    void ciQueueAndFailureRateCountAndTheHighestSignalDrives() {
      List<Duration> waits = new ArrayList<>();
      for (int i = 1; i <= 10; i++) {
        waits.add(Duration.ofMinutes(i)); // p90 = 9 minutes
      }
      Collections.shuffle(waits);
      Signals s =
          Capacity.signals(
              CONFIG, List.of(), waits, List.of(true, false, false, false), MONDAY_9AM);
      assertThat(Math.round(s.ciQueue().percent())).isEqualTo(90);
      assertThat(Math.round(s.changeFailure().percent())).as("25% against 15%").isEqualTo(167);
      assertThat(s.driver()).isEqualTo("change failure rate");
      assertThat(Math.round(s.pressure())).isEqualTo(167);
    }

    @Test
    void unknownSignalsDoNotCount() {
      Signals s = Capacity.signals(CONFIG, List.of(), List.of(), List.of(), MONDAY_9AM);
      assertThat(s.ciQueue().known()).isFalse();
      assertThat(s.changeFailure().known()).isFalse();
      assertThat(s.pressure()).isZero();
      assertThat(s.driver()).isEqualTo("review demand");
    }

    @Test
    void onlyTheProjectsFilesCountInAMonorepo() {
      List<Git.ChangedFile> files =
          Git.parse(
              """
              diff --git a/java-spring-boot/src/main/java/a/Orders.java b/java-spring-boot/src/main/java/a/Orders.java
              --- a/java-spring-boot/src/main/java/a/Orders.java
              +++ b/java-spring-boot/src/main/java/a/Orders.java
              @@ -1 +1,2 @@
              +  @Transactional
              diff --git a/go/main.go b/go/main.go
              --- a/go/main.go
              +++ b/go/main.go
              @@ -1 +1,2 @@
              +x
              """);
      List<Git.ChangedFile> inside = Capacity.within(files, "java-spring-boot/");
      assertThat(inside)
          .extracting(Git.ChangedFile::path)
          .containsExactly("src/main/java/a/Orders.java");
      assertThat(new ReviewPlan(REGISTRY).classify(inside).risk()).isEqualTo(Risk.MEDIUM);
    }
  }

  @Nested
  class Command {
    @TempDir Path dir;

    private ObjectNode input(Instant now) throws IOException {
      Files.createDirectories(dir.resolve("diffs"));
      Files.writeString(
          dir.resolve("diffs/1.diff"),
          """
          diff --git a/java-spring-boot/src/main/java/a/Orders.java b/java-spring-boot/src/main/java/a/Orders.java
          --- a/java-spring-boot/src/main/java/a/Orders.java
          +++ b/java-spring-boot/src/main/java/a/Orders.java
          @@ -1 +1,2 @@
          +  @Transactional
          """);
      Files.writeString(
          dir.resolve("diffs/2.diff"),
          """
          diff --git a/java-spring-boot/README.md b/java-spring-boot/README.md
          --- a/java-spring-boot/README.md
          +++ b/java-spring-boot/README.md
          @@ -1 +1,2 @@
          +typo
          """);
      ObjectNode in = JSON.createObjectNode();
      in.put("now", now.toString());
      var prs = in.putArray("pull_requests");
      prs.addObject()
          .put("number", 1)
          .put("created_at", now.minusSeconds(3600).toString())
          .put("state", "OPEN")
          .put("diff", "diffs/1.diff");
      prs.addObject()
          .put("number", 2)
          .put("created_at", now.minusSeconds(3600).toString())
          .put("state", "MERGED")
          .put("diff", "diffs/2.diff");
      prs.addObject()
          .put("number", 3)
          .put("created_at", now.minusSeconds(3600).toString())
          .put("state", "OPEN")
          .put("draft", true)
          .put("diff", "diffs/1.diff");
      prs.addObject() // a diff outside the input directory is never read: counted as low
          .put("number", 4)
          .put("created_at", now.minusSeconds(3600).toString())
          .put("state", "OPEN")
          .put("diff", "../../etc/passwd");
      in.putArray("ci_waits_seconds").add(60).add(120);
      in.putArray("main_runs").addObject().put("conclusion", "success");
      Files.writeString(dir.resolve("input.json"), in.toString());
      return in;
    }

    private int run(String... extra) throws Exception {
      List<String> args =
          new ArrayList<>(
              List.of(
                  "capacity",
                  "--input",
                  dir.resolve("input.json").toString(),
                  "--out",
                  dir.resolve("out").toString(),
                  "--prefix",
                  "java-spring-boot/"));
      args.addAll(List.of(extra));
      return ReviewCli.run(
          Path.of("").toAbsolutePath(),
          args.toArray(String[]::new),
          new ByteArrayInputStream(new byte[0]),
          new ReviewCli.Env(
              (p, t, r, l, d) -> {},
              "",
              "",
              Duration.ofMinutes(1),
              dir.resolve("logs"),
              "",
              "",
              "",
              Map.of(),
              new IndependentReviewTest.Fake()));
    }

    @Test
    void itClassifiesEachPullRequestAndWritesTheState() throws Exception {
      input(MONDAY_9AM);
      assertThat(run()).isZero();
      JsonNode state = JSON.readTree(Files.readString(dir.resolve("out/capacity.json")));
      // Medium (20) + very low (0) + low for the unreadable diff (10), the draft not counted:
      // 30 minutes over the window's working days, against 60 minutes a day.
      assertThat(state.path("signals").path("review_demand").path("measured").asString())
          .startsWith("3 PR(s)");
      assertThat(state.path("state").asString()).isEqualTo("normal");
      assertThat(state.path("admission").asString()).isEqualTo("open");
      assertThat(state.path("open_pull_requests").asInt()).isEqualTo(2);
      assertThat(state.path("history")).hasSize(1);
      assertThat(Files.readString(dir.resolve("out/capacity.md")))
          .contains("## Agent capacity")
          .contains("below 60% normal, 60%-75% hold, 75%-85% finish first, 85%-100% throttle");
    }

    @Test
    void itRemembersThrottlingAcrossRuns() throws Exception {
      input(MONDAY_9AM);
      ObjectNode previous = JSON.createObjectNode();
      previous.put("state", "throttle");
      previous
          .putArray("history")
          .addObject()
          .put("at", "x")
          .put("pressure", 90)
          .put("state", "throttle");
      Files.writeString(dir.resolve("previous.json"), previous.toString());
      assertThat(run("--state", dir.resolve("previous.json").toString())).isZero();
      JsonNode state = JSON.readTree(Files.readString(dir.resolve("out/capacity.json")));
      assertThat(state.path("state").asString())
          .as("low pressure after throttling opens the recovery window, it does not snap back")
          .isEqualTo("recovering");
      assertThat(state.path("recovery_since").asString()).isEqualTo(MONDAY_9AM.toString());
      assertThat(state.path("history")).hasSize(2);
    }

    @Test
    void anUnreadablePreviousStateStartsFromNormal() throws Exception {
      input(MONDAY_9AM);
      Files.writeString(dir.resolve("previous.json"), "{\"state\":\"bogus\"}");
      assertThat(run("--state", dir.resolve("previous.json").toString())).isZero();
      assertThat(
              JSON.readTree(Files.readString(dir.resolve("out/capacity.json")))
                  .path("state")
                  .asString())
          .isEqualTo("normal");
    }

    @Test
    void itNeedsAnInputAndAnOutput() throws Exception {
      assertThat(
              ReviewCli.run(
                  Path.of("").toAbsolutePath(),
                  new String[] {"capacity"},
                  new ByteArrayInputStream(new byte[0]),
                  new ReviewCli.Env(
                      (p, t, r, l, d) -> {}, "", "", Duration.ofMinutes(1), dir.resolve("l"))))
          .isEqualTo(2);
    }
  }
}
