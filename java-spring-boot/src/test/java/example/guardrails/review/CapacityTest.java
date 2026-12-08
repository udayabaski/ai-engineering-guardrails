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

  private static final String POM_DIFF =
      """
      diff --git a/java-spring-boot/pom.xml b/java-spring-boot/pom.xml
      --- a/java-spring-boot/pom.xml
      +++ b/java-spring-boot/pom.xml
      @@ -1 +1,2 @@
      +  <version>2</version>
      """;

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
    void exactlyAtTheRecoveryThresholdKeepsThrottling() {
      Memory throttling = new Memory(State.THROTTLE, null);
      Decision at70 = Capacity.decide(CONFIG, throttling, 70, at(9));
      assertThat(at70.state()).isEqualTo(State.THROTTLE);
      assertThat(at70.recoverySince()).isNull();
      assertThat(Capacity.decide(CONFIG, throttling, 69.9, at(9)).state())
          .isEqualTo(State.RECOVERING);
    }

    @Test
    void recoveryNeedsReadingsNotJustTime() {
      // One reading below 70%, then the next one 2 hours later: the window has passed, but only
      // with two readings does it count; a single long-ago reading is not enough on its own.
      Decision first = Capacity.decide(CONFIG, new Memory(State.THROTTLE, null), 60, at(9));
      assertThat(first.readingsBelow()).isEqualTo(1);
      Decision second = Capacity.decide(CONFIG, first.memory(), 60, at(11));
      assertThat(second.state()).isEqualTo(State.NORMAL);
      Config three =
          Config.from(
              YAMLMapper.builder().build().readTree("capacity:\n  min_recovery_readings: 3\n"));
      Decision notYet = Capacity.decide(three, first.memory(), 60, at(11));
      assertThat(notYet.state())
          .as("an hour passed, two of three readings")
          .isEqualTo(State.RECOVERING);
      assertThat(notYet.readingsBelow()).isEqualTo(2);
    }

    @Test
    void aLongSilenceRestartsTheRecoveryWindow() {
      // Friday 23:17 below 70%, the next reading Monday 00:17: pressure was not observed in
      // between.
      Instant friday = Instant.parse("2026-12-11T23:17:00Z");
      Decision first = Capacity.decide(CONFIG, new Memory(State.THROTTLE, null), 60, friday);
      Decision monday =
          Capacity.decide(CONFIG, first.memory(), 60, Instant.parse("2026-12-14T00:17:00Z"));
      assertThat(monday.state()).isEqualTo(State.RECOVERING);
      assertThat(monday.recoverySince()).isEqualTo(Instant.parse("2026-12-14T00:17:00Z"));
      assertThat(monday.readingsBelow()).isEqualTo(1);
      assertThat(monday.why()).contains("restarted");
    }

    @Test
    void aGapOfExactlyTheLimitContinuesTheWindowAndOneSecondMoreRestartsIt() {
      Decision first = Capacity.decide(CONFIG, new Memory(State.THROTTLE, null), 60, at(9));
      Instant limit = at(9).plus(Duration.ofMinutes(180));
      Decision onTime = Capacity.decide(CONFIG, first.memory(), 60, limit);
      assertThat(onTime.state()).isEqualTo(State.NORMAL); // 180 min and two readings
      Config longWindow =
          Config.from(
              YAMLMapper.builder().build().readTree("capacity:\n  recovery_window_minutes: 600\n"));
      Decision firstLong = Capacity.decide(longWindow, new Memory(State.THROTTLE, null), 60, at(9));
      Decision continued = Capacity.decide(longWindow, firstLong.memory(), 60, limit);
      assertThat(continued.recoverySince()).as("exactly 180 min: continues").isEqualTo(at(9));
      assertThat(continued.readingsBelow()).isEqualTo(2);
      Decision restarted =
          Capacity.decide(longWindow, firstLong.memory(), 60, limit.plusSeconds(1));
      assertThat(restarted.recoverySince())
          .as("one second more: restarts")
          .isEqualTo(limit.plusSeconds(1));
      assertThat(restarted.readingsBelow()).isEqualTo(1);
    }

    @Test
    void incompleteDataMayTightenButNeverRelaxOrCountTowardRecovery() {
      Memory throttling = new Memory(State.THROTTLE, null, 0, at(9));
      Decision low = Capacity.decide(CONFIG, throttling, 30, at(10));
      assertThat(low.state()).isEqualTo(State.RECOVERING);
      Decision held = Capacity.onIncompleteData(low, throttling, at(10), List.of("ci_queue"));
      assertThat(held.state())
          .as("a missing signal might be the high one")
          .isEqualTo(State.THROTTLE);
      assertThat(held.why()).contains("incomplete data (ci_queue)");

      Memory recovering = new Memory(State.RECOVERING, at(9), 1, at(9));
      Decision next = Capacity.decide(CONFIG, recovering, 30, at(10));
      assertThat(next.state()).isEqualTo(State.NORMAL);
      Decision notCounted =
          Capacity.onIncompleteData(next, recovering, at(10), List.of("change_failure"));
      assertThat(notCounted.state()).isEqualTo(State.RECOVERING);
      assertThat(notCounted.readingsBelow()).as("this reading does not count").isEqualTo(1);
      assertThat(notCounted.recoverySince()).isEqualTo(at(9));

      Decision up = Capacity.decide(CONFIG, Memory.START, 92, at(10));
      assertThat(Capacity.onIncompleteData(up, Memory.START, at(10), List.of("ci_queue")).state())
          .as("tightening is allowed")
          .isEqualTo(State.THROTTLE);
      assertThat(Capacity.onIncompleteData(low, throttling, at(10), List.of())).isSameAs(low);

      // Each step up is allowed on incomplete data: normal to hold, throttle to pause.
      Decision hold = Capacity.decide(CONFIG, Memory.START, 65, at(10));
      assertThat(Capacity.onIncompleteData(hold, Memory.START, at(10), List.of("x")).state())
          .isEqualTo(State.HOLD);
      Decision pause = Capacity.decide(CONFIG, throttling, 120, at(10));
      assertThat(Capacity.onIncompleteData(pause, throttling, at(10), List.of("x")).state())
          .isEqualTo(State.PAUSE);
    }

    @Test
    void anIncompleteReadingAboveTheThresholdStillRestartsRecovery() {
      Memory recovering = new Memory(State.RECOVERING, at(9), 1, at(9));
      Decision high = Capacity.decide(CONFIG, recovering, 80, at(9).plusSeconds(1800));
      Decision kept =
          Capacity.onIncompleteData(high, recovering, at(9).plusSeconds(1800), List.of("ci_queue"));
      assertThat(kept.state())
          .as("80% was observed: the window restarts")
          .isEqualTo(State.THROTTLE);
      assertThat(kept.recoverySince()).isNull();
      Decision next = Capacity.decide(CONFIG, kept.memory(), 60, at(10));
      assertThat(next.state()).as("a new window, not normal").isEqualTo(State.RECOVERING);
    }

    @Test
    void incompleteReadingsAreNotObservationsForTheGapRule() {
      // Recovering from Friday 23:17; the CI query fails every hour over the weekend.
      Instant friday = Instant.parse("2026-12-11T23:17:00Z");
      Memory memory =
          Capacity.decide(CONFIG, new Memory(State.THROTTLE, null), 60, friday).memory();
      for (int h = 1; h <= 48; h++) {
        Instant t = friday.plus(Duration.ofHours(h));
        memory =
            Capacity.onIncompleteData(
                    Capacity.decide(CONFIG, memory, 60, t), memory, t, List.of("ci_queue"))
                .memory();
      }
      assertThat(memory.lastReading()).as("still the last complete reading").isEqualTo(friday);
      Instant monday = friday.plus(Duration.ofHours(49));
      Decision complete = Capacity.decide(CONFIG, memory, 60, monday);
      assertThat(complete.state())
          .as("the full pressure was not observed: restart")
          .isEqualTo(State.RECOVERING);
      assertThat(complete.recoverySince()).isEqualTo(monday);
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
      for (String bad :
          List.of(
              "reviewers: 0",
              "review_minutes_per_day: 0",
              "window_days: 0",
              "min_recovery_readings: 0",
              "min_recovery_readings: -1",
              "max_reading_gap_minutes: 0",
              "max_reading_gap_minutes: -5")) {
        assertThatThrownBy(() ->
                Config.from(YAMLMapper.builder().build().readTree("capacity:\n  " + bad + "\n")))
            .as(bad)
            .hasMessageContaining("positive");
      }
      assertThatThrownBy(() ->
              Config.from(
                  YAMLMapper.builder()
                      .build()
                      .readTree("capacity:\n  bands: {hold: 60, finish: 85, throttle: 85}\n")))
          .hasMessageContaining("must rise");
      assertThat(
              Config.from(
                      YAMLMapper.builder()
                          .build()
                          .readTree("capacity:\n  bands: {throttle: 90, pause: 90}\n"))
                  .pause())
          .as("throttle may equal pause")
          .isEqualTo(90);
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
    void demandIsDividedByWorkingDaysNotCalendarDays() {
      // Default 5-day window ending Monday noon: Thursday, Friday, Monday are working days.
      Instant monday = Instant.parse("2026-12-14T12:00:00Z");
      List<PullRequest> prs =
          List.of(
              new PullRequest(1, monday.minusSeconds(3600), Risk.MEDIUM, true),
              new PullRequest(2, monday.minusSeconds(7200), Risk.MEDIUM, true),
              new PullRequest(3, monday.minusSeconds(10800), Risk.MEDIUM, true));
      Signals s = Capacity.signals(CONFIG, prs, List.of(), List.of(), monday);
      assertThat(Math.round(s.review().percent())).as("60 min / 3 days / 60").isEqualTo(33);
    }

    @Test
    void theWindowIncludesItsStartAndExcludesTheFuture() {
      Instant now = Instant.parse("2026-12-11T12:00:00Z"); // Friday
      Instant start = now.minus(Duration.ofDays(5));
      List<PullRequest> prs =
          List.of(
              new PullRequest(1, start, Risk.MEDIUM, false),
              new PullRequest(2, start.minusSeconds(1), Risk.MEDIUM, false),
              new PullRequest(3, now.plusSeconds(1), Risk.MEDIUM, false));
      assertThat(Capacity.signals(CONFIG, prs, List.of(), List.of(), now).review().measured())
          .startsWith("1 PR(s)");
    }

    @Test
    void thePercentileIsTheNearestRank() {
      List<Duration> fifteen = new ArrayList<>();
      for (int i = 15; i >= 1; i--) {
        fifteen.add(Duration.ofMinutes(i)); // reversed: the sort matters
      }
      // p90 of 15 values is rank ceil(13.5) = 14 (floor or rounding would give 13 or 14 vs 13).
      assertThat(Capacity.percentile(fifteen, 0.9)).isEqualTo(Duration.ofMinutes(14));
      assertThat(Capacity.percentile(List.of(Duration.ofMinutes(1), Duration.ofMinutes(9)), 0.9))
          .isEqualTo(Duration.ofMinutes(9));
    }

    @Test
    void anUnknownSignalNeverRaisesThePressure() {
      Signals s =
          new Signals(
              new Capacity.Signal("review demand", "", "", 20, true),
              new Capacity.Signal("CI queue time", "", "", 500, false),
              new Capacity.Signal("change failure rate", "", "", 30, true),
              0);
      assertThat(s.pressure()).isEqualTo(30);
      assertThat(s.driver()).isEqualTo("change failure rate");
    }

    @Test
    void ciQueueAndFailureRateCountAndTheHighestSignalDrives() {
      List<Duration> waits = new ArrayList<>();
      for (int i = 1; i <= 10; i++) {
        waits.add(Duration.ofMinutes(i)); // p90 = 9 minutes
      }
      Collections.reverse(waits);
      Signals s =
          Capacity.signals(
              CONFIG, List.of(), waits, List.of(true, false, false, false, false), MONDAY_9AM);
      assertThat(Math.round(s.ciQueue().percent())).isEqualTo(90);
      assertThat(Math.round(s.changeFailure().percent())).as("20% against 15%").isEqualTo(133);
      assertThat(s.driver()).isEqualTo("change failure rate");
      assertThat(Math.round(s.pressure())).isEqualTo(133);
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
    void filesOutsideTheProjectSelectNoReviewerInAMonorepo() {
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
      List<Git.ChangedFile> seen = Capacity.within(files, "java-spring-boot/");
      assertThat(seen)
          .extracting(Git.ChangedFile::path)
          .containsExactly("src/main/java/a/Orders.java", "../go/main.go");
      assertThat(new ReviewPlan(REGISTRY).classify(seen).risk()).isEqualTo(Risk.MEDIUM);
    }

    @Test
    void theRepositorysWorkflowsAreAGateInAMonorepo() {
      List<Git.ChangedFile> files =
          Git.parse(
              """
              diff --git a/.github/workflows/review.yml b/.github/workflows/review.yml
              --- a/.github/workflows/review.yml
              +++ b/.github/workflows/review.yml
              @@ -1 +1,2 @@
              +    if: false
              """);
      assertThat(Capacity.within(files, "java-spring-boot"))
          .singleElement()
          .extracting(Git.ChangedFile::path)
          .isEqualTo("../.github/workflows/review.yml");
      assertThat(
              new ReviewPlan(REGISTRY).classify(Capacity.within(files, "java-spring-boot")).risk())
          .isEqualTo(Risk.CRITICAL);
      assertThat(Capacity.within(files, "a/b/"))
          .singleElement()
          .extracting(Git.ChangedFile::path)
          .as("from a deeper project")
          .isEqualTo("../../.github/workflows/review.yml");
      assertThat(new ReviewPlan(REGISTRY).classify(Capacity.within(files, "a/b/")).risk())
          .isEqualTo(Risk.CRITICAL);
    }

    @Test
    void aFileRenamedAcrossTheProjectBoundaryKeepsItsInsideName() {
      List<Git.ChangedFile> into =
          Git.parse(
              """
              diff --git a/go/Orders.java b/java-spring-boot/src/main/java/a/api/Orders.java
              similarity index 90%
              rename from go/Orders.java
              rename to java-spring-boot/src/main/java/a/api/Orders.java
              --- a/go/Orders.java
              +++ b/java-spring-boot/src/main/java/a/api/Orders.java
              @@ -1 +1,2 @@
              +  @Transactional
              """);
      ReviewPlan.Plan in =
          new ReviewPlan(REGISTRY).classify(Capacity.within(into, "java-spring-boot/"));
      assertThat(in.risk()).isEqualTo(Risk.HIGH);
      assertThat(in.areas()).contains("spring_proxies");
      List<Git.ChangedFile> out =
          Git.parse(
              """
              diff --git a/java-spring-boot/src/main/resources/db/migration/V1__x.sql b/go/V1__x.sql
              similarity index 90%
              rename from java-spring-boot/src/main/resources/db/migration/V1__x.sql
              rename to go/V1__x.sql
              --- a/java-spring-boot/src/main/resources/db/migration/V1__x.sql
              +++ b/go/V1__x.sql
              @@ -1,2 +1 @@
              -ALTER TABLE x DROP COLUMN y;
              """);
      ReviewPlan.Plan moved =
          new ReviewPlan(REGISTRY).classify(Capacity.within(out, "java-spring-boot/"));
      assertThat(moved.risk()).as("a migration moved out of the project").isEqualTo(Risk.CRITICAL);
      assertThat(moved.reasons())
          .contains(
              "irreversible_data (critical): src/main/resources/db/migration/V1__x.sql removes"
                  + " \"ALTER TABLE x DROP COLUMN y;\"");
      List<Git.ChangedFile> gate =
          Git.parse(
              """
              diff --git a/.github/workflows/review.yml b/java-spring-boot/notes/review.yml
              similarity index 100%
              rename from .github/workflows/review.yml
              rename to java-spring-boot/notes/review.yml
              """);
      assertThat(
              new ReviewPlan(REGISTRY).classify(Capacity.within(gate, "java-spring-boot/")).risk())
          .as("a gate moved into the project is still a gate's change")
          .isEqualTo(Risk.CRITICAL);
    }
  }

  @Nested
  class Command {
    @TempDir Path dir;

    private Path in() {
      return dir.resolve("in");
    }

    private ObjectNode input(Instant now) throws IOException {
      Files.createDirectories(in().resolve("diffs"));
      // A real diff outside the input directory, which would cost 90 minutes (critical) if read.
      Files.writeString(dir.resolve("outside.diff"), POM_DIFF);
      Files.writeString(
          in().resolve("diffs/1.diff"),
          """
          diff --git a/java-spring-boot/src/main/java/a/Orders.java b/java-spring-boot/src/main/java/a/Orders.java
          --- a/java-spring-boot/src/main/java/a/Orders.java
          +++ b/java-spring-boot/src/main/java/a/Orders.java
          @@ -1 +1,2 @@
          +  @Transactional
          """);
      Files.writeString(
          in().resolve("diffs/2.diff"),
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
          .put("diff", "../outside.diff");
      prs.addObject() // nor by an absolute path
          .put("number", 5)
          .put("created_at", now.minusSeconds(3600).toString())
          .put("state", "CLOSED")
          .put("diff", dir.resolve("outside.diff").toString());
      in.putArray("ci_waits_seconds").add(60).add(120);
      in.putArray("main_runs").addObject().put("conclusion", "success");
      write(in);
      return in;
    }

    private void write(ObjectNode in) throws IOException {
      Files.writeString(in().resolve("input.json"), in.toString());
    }

    private JsonNode state() throws IOException {
      return JSON.readTree(Files.readString(dir.resolve("out/capacity.json")));
    }

    private double demandLoad() throws IOException {
      return state().path("signals").path("review_demand").path("load").asDouble();
    }

    private int run(String... extra) throws Exception {
      return runIn(Path.of("").toAbsolutePath(), extra);
    }

    private int runIn(Path project, String... extra) throws Exception {
      List<String> args =
          new ArrayList<>(
              List.of(
                  "capacity",
                  "--input",
                  in().resolve("input.json").toString(),
                  "--out",
                  dir.resolve("out").toString(),
                  "--prefix",
                  "java-spring-boot/"));
      args.addAll(List.of(extra));
      return ReviewCli.run(
          project,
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
      // Medium (20) + very low (0) + low (10) for each diff outside the input directory, which is
      // never read, the draft not counted: 40 minutes over 3 working days (the 5 days to Monday)
      // against 60 minutes a day = 22.2%. Reading the outside diff (critical, 90) would give 61%+.
      assertThat(state.path("signals").path("review_demand").path("measured").asString())
          .isEqualTo("4 PR(s) in 3 working day(s), 13 review min/day");
      assertThat(demandLoad()).isEqualTo(22.2);
      assertThat(state.path("state").asString()).isEqualTo("normal");
      assertThat(state.path("admission").asString()).isEqualTo("open");
      assertThat(state.path("open_pull_requests").asInt())
          .as("1 and 4; the draft is not counted")
          .isEqualTo(2);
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
      // (an unknown state name)
      assertThat(run("--state", dir.resolve("previous.json").toString())).isZero();
      assertThat(
              JSON.readTree(Files.readString(dir.resolve("out/capacity.json")))
                  .path("state")
                  .asString())
          .isEqualTo("normal");
    }

    @Test
    void theProjectPrefixIsStrippedBeforeClassifying() throws Exception {
      ObjectNode in = input(MONDAY_9AM);
      Files.writeString(in().resolve("diffs/6.diff"), POM_DIFF);
      ((tools.jackson.databind.node.ArrayNode) in.path("pull_requests"))
          .addObject()
          .put("number", 6)
          .put("created_at", MONDAY_9AM.minusSeconds(60).toString())
          .put("state", "OPEN")
          .put("diff", "diffs/6.diff");
      write(in);
      assertThat(run()).isZero();
      // java-spring-boot/pom.xml is the project's pom.xml, a gate: critical, 90 minutes.
      // 40 + 90 = 130 minutes over 3 working days = 72.2%; without the prefix it would be low.
      assertThat(demandLoad()).isEqualTo(72.2);
    }

    @Test
    void cancelledOrSkippedRunsAreNotChangesThatFailedOrPassed() throws Exception {
      ObjectNode in = input(MONDAY_9AM);
      var runs = (tools.jackson.databind.node.ArrayNode) in.path("main_runs");
      runs.removeAll();
      for (String c :
          List.of(
              "success",
              "success",
              "success",
              "failure",
              "timed_out",
              "startup_failure",
              "cancelled",
              "cancelled",
              "skipped",
              "neutral")) {
        runs.addObject().put("conclusion", c);
      }
      write(in);
      assertThat(run()).isZero();
      JsonNode failure = state().path("signals").path("change_failure_rate");
      assertThat(failure.path("measured").asString()).isEqualTo("3 of 6 main runs failed");
      assertThat(failure.path("load").asDouble()).as("50% against 15%").isEqualTo(333.3);
    }

    @Test
    void tooFewMainRunsSayNothing() throws Exception {
      input(MONDAY_9AM); // one successful run
      assertThat(run()).isZero();
      JsonNode failure = state().path("signals").path("change_failure_rate");
      assertThat(failure.path("known").asBoolean()).isFalse();
      assertThat(failure.path("measured").asString()).contains("fewer than min_main_runs");
    }

    private void previous(String json) throws IOException {
      Files.writeString(dir.resolve("previous.json"), json);
    }

    @Test
    void anOpenRecoveryWindowIsCarriedAcrossRunsUntilItCompletes() throws Exception {
      input(MONDAY_9AM);
      // 30 minutes into the window, one reading so far: still recovering, same window.
      previous(
          "{\"state\":\"recovering\",\"recovery_since\":\""
              + MONDAY_9AM.minusSeconds(1800)
              + "\",\"recovery_readings\":1,\"generated_at\":\""
              + MONDAY_9AM.minusSeconds(1800)
              + "\"}");
      assertThat(run("--state", dir.resolve("previous.json").toString())).isZero();
      assertThat(state().path("state").asString()).isEqualTo("recovering");
      assertThat(state().path("recovery_since").asString())
          .as("the window keeps its start across runs")
          .isEqualTo(MONDAY_9AM.minusSeconds(1800).toString());
      assertThat(state().path("recovery_readings").asInt()).isEqualTo(2);

      // 61 minutes in, after an hourly reading: resume.
      previous(
          "{\"state\":\"recovering\",\"recovery_since\":\""
              + MONDAY_9AM.minusSeconds(3660)
              + "\",\"recovery_readings\":1,\"generated_at\":\""
              + MONDAY_9AM.minusSeconds(3600)
              + "\"}");
      assertThat(run("--state", dir.resolve("previous.json").toString())).isZero();
      assertThat(state().path("state").asString()).isEqualTo("normal");
      assertThat(state().has("recovery_since")).isFalse();

      // Recovering with no start recorded: a window opens now.
      previous("{\"state\":\"recovering\"}");
      assertThat(run("--state", dir.resolve("previous.json").toString())).isZero();
      assertThat(state().path("state").asString()).isEqualTo("recovering");
      assertThat(state().path("recovery_since").asString()).isEqualTo(MONDAY_9AM.toString());
    }

    @Test
    void aWeekendSilenceRestartsTheWindowAcrossRuns() throws Exception {
      input(MONDAY_9AM);
      Instant friday = MONDAY_9AM.minus(Duration.ofHours(49));
      previous(
          "{\"state\":\"recovering\",\"recovery_since\":\""
              + friday
              + "\",\"recovery_readings\":1,\"generated_at\":\""
              + friday
              + "\"}");
      assertThat(run("--state", dir.resolve("previous.json").toString())).isZero();
      assertThat(state().path("state").asString()).isEqualTo("recovering");
      assertThat(state().path("recovery_since").asString()).isEqualTo(MONDAY_9AM.toString());
      assertThat(state().path("recovery_readings").asInt()).isEqualTo(1);
      assertThat(state().path("why").asString()).contains("restarted");
    }

    @Test
    void theCarriedReadingCountDecidesWithAHigherMinimum(@TempDir Path project) throws Exception {
      Files.writeString(
          project.resolve("guardrails.yaml"),
          Files.readString(Path.of("guardrails.yaml"))
              .replace("min_recovery_readings: 2", "min_recovery_readings: 3"));
      input(MONDAY_9AM);
      previous(
          "{\"state\":\"recovering\",\"recovery_since\":\""
              + MONDAY_9AM.minusSeconds(3660)
              + "\",\"recovery_readings\":2,\"generated_at\":\""
              + MONDAY_9AM.minusSeconds(1800)
              + "\"}");
      assertThat(runIn(project, "--state", dir.resolve("previous.json").toString())).isZero();
      assertThat(state().path("state").asString())
          .as("2 carried + this reading = 3")
          .isEqualTo("normal");
    }

    @Test
    void anIncompleteReadingHoldsThrottlingAndIsRecorded() throws Exception {
      ObjectNode in = input(MONDAY_9AM);
      in.putArray("degraded").add("ci_queue");
      write(in);
      previous(
          "{\"state\":\"throttle\",\"generated_at\":\"" + MONDAY_9AM.minusSeconds(3600) + "\"}");
      assertThat(run("--state", dir.resolve("previous.json").toString())).isZero();
      assertThat(state().path("state").asString()).isEqualTo("throttle");
      assertThat(state().path("degraded").get(0).asString()).isEqualTo("ci_queue");
    }

    @Test
    void itPrintsTheDemandWindowForTheWorkflow(@TempDir Path project) throws Exception {
      Files.writeString(
          project.resolve("guardrails.yaml"),
          Files.readString(Path.of("guardrails.yaml")).replace("window_days: 5", "window_days: 7"));
      var out = new java.io.ByteArrayOutputStream();
      var saved = System.out;
      System.setOut(new java.io.PrintStream(out, true, java.nio.charset.StandardCharsets.UTF_8));
      try {
        assertThat(
                ReviewCli.run(
                    project,
                    new String[] {"capacity", "--print-window"},
                    new ByteArrayInputStream(new byte[0]),
                    new ReviewCli.Env((p, t, r, l, d) -> {}, "", "", Duration.ofMinutes(1), dir)))
            .isZero();
      } finally {
        System.setOut(saved);
      }
      assertThat(out.toString(java.nio.charset.StandardCharsets.UTF_8).strip()).isEqualTo("7");
    }

    @Test
    void incompleteRunsDoNotBridgeTheGapAcrossRuns() throws Exception {
      // Real runs chained through the state file, as the hourly workflow does: a complete reading
      // throttled-then-low on Friday 23:17, four runs whose CI query failed, then a complete one.
      Instant friday = Instant.parse("2026-12-11T23:17:00Z");
      previous("{\"state\":\"throttle\"}");
      Path state = dir.resolve("previous.json");
      for (int h = 0; h <= 5; h++) {
        Instant t = friday.plus(Duration.ofHours(h));
        ObjectNode in = input(t);
        if (h > 0 && h < 5) {
          in.putArray("degraded").add("ci_queue");
        }
        write(in);
        assertThat(run("--state", state.toString())).isZero();
        Files.copy(
            dir.resolve("out/capacity.json"),
            state,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      }
      JsonNode last = state();
      assertThat(last.path("last_complete_reading").asString())
          .isEqualTo(friday.plus(Duration.ofHours(5)).toString());
      assertThat(last.path("state").asString())
          .as("5 hours since the last complete reading: the window restarts, no resume")
          .isEqualTo("recovering");
      assertThat(last.path("recovery_since").asString())
          .isEqualTo(friday.plus(Duration.ofHours(5)).toString());
      assertThat(last.path("why").asString()).contains("restarted");
    }

    @Test
    void theHistoryKeepsTheLast48ReadingsAndTheReportTheLast12() throws Exception {
      input(MONDAY_9AM);
      ObjectNode previous = JSON.createObjectNode();
      previous.put("state", "normal");
      var history = previous.putArray("history");
      for (int i = 0; i < 48; i++) {
        history.addObject().put("at", "reading-" + i).put("pressure", i).put("state", "normal");
      }
      previous(previous.toString());
      assertThat(run("--state", dir.resolve("previous.json").toString())).isZero();
      JsonNode kept = state().path("history");
      assertThat(kept).hasSize(48);
      assertThat(kept.get(0).path("at").asString()).as("the oldest dropped").isEqualTo("reading-1");
      assertThat(kept.get(47).path("at").asString()).isEqualTo(MONDAY_9AM.toString());
      long rows =
          Files.readString(dir.resolve("out/capacity.md"))
              .lines()
              .filter(l -> l.startsWith("| `"))
              .count();
      assertThat(rows).isEqualTo(12);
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
