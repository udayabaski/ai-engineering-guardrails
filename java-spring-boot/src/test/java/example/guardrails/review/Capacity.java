package example.guardrails.review;

import example.guardrails.review.Git.ChangedFile;
import example.guardrails.review.ReviewPlan.Risk;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Capacity controller for AI coding agents (docs/capacity-controller.md). Agents are producers;
 * reviewers, CI and deployment are consumers. The controller measures how loaded the consumers are
 * and says how much new agent work may start:
 *
 * <ul>
 *   <li><b>Review demand</b>, ρ = λ / (c × μ), weighted by risk tier: each pull request opened in
 *       the window costs its tier's human review minutes (a very low change costs none), against
 *       the reviewers' daily review minutes.
 *   <li><b>CI queue time</b>: the 90th percentile wait for a runner, against its target.
 *   <li><b>Change failure rate</b>: failed CI runs on the main branch, against its target.
 * </ul>
 *
 * <p>The highest of the three is the pressure. Bands (guardrails.yaml {@code capacity.bands}):
 * below 60% normal, 60-75% hold, 75-85% finish existing work first, 85-100% throttle new
 * noncritical tasks, above 100% pause them and drain the backlog. Hysteresis: once throttling
 * starts, normal concurrency resumes only after the pressure has stayed below the recovery
 * threshold (70%) for the observation window.
 */
final class Capacity {

  /** Admission states, from least to most restrictive. */
  enum State {
    NORMAL("normal agent concurrency", "open"),
    HOLD("hold current concurrency: start no additional parallel agent work", "hold"),
    FINISH("prioritize finishing existing work before starting new agent tasks", "finish-first"),
    THROTTLE("throttle new noncritical agent tasks", "throttled"),
    PAUSE("pause new noncritical agent tasks and drain the backlog", "paused"),
    RECOVERING("keep throttling: the recovery observation window is running", "throttled");

    final String action;
    final String admission;

    State(String action, String admission) {
      this.action = action;
      this.admission = admission;
    }

    String key() {
      return name().toLowerCase(Locale.ROOT);
    }

    boolean throttling() {
      return this == THROTTLE || this == PAUSE || this == RECOVERING;
    }

    /** How restrictive: recovering restricts like throttle. */
    int rank() {
      return switch (this) {
        case NORMAL -> 0;
        case HOLD -> 1;
        case FINISH -> 2;
        case THROTTLE, RECOVERING -> 3;
        case PAUSE -> 4;
      };
    }
  }

  /** guardrails.yaml {@code capacity}. */
  record Config(
      int reviewers,
      double reviewMinutesPerDay,
      Map<Risk, Double> reviewMinutes,
      int windowDays,
      double ciQueueTargetMinutes,
      double changeFailureTarget,
      double hold,
      double finish,
      double throttle,
      double pause,
      double recoveryBelow,
      Duration recoveryWindow,
      int minRecoveryReadings,
      Duration maxReadingGap,
      int minMainRuns) {

    static Config from(JsonNode registry) {
      JsonNode c = registry.path("capacity");
      Map<Risk, Double> minutes = new EnumMap<>(Risk.class);
      Map<Risk, Double> defaults =
          Map.of(
              Risk.VERY_LOW, 0.0,
              Risk.LOW, 10.0,
              Risk.MEDIUM, 20.0,
              Risk.HIGH, 45.0,
              Risk.CRITICAL, 90.0);
      for (Risk risk : Risk.values()) {
        minutes.put(risk, c.at("/review_minutes/" + risk.key()).asDouble(defaults.get(risk)));
      }
      JsonNode bands = c.path("bands");
      Config config =
          new Config(
              c.path("reviewers").asInt(1),
              c.path("review_minutes_per_day").asDouble(60),
              minutes,
              c.path("window_days").asInt(5),
              c.path("ci_queue_target_minutes").asDouble(10),
              c.path("change_failure_target").asDouble(0.15),
              bands.path("hold").asDouble(60),
              bands.path("finish").asDouble(75),
              bands.path("throttle").asDouble(85),
              bands.path("pause").asDouble(100),
              c.path("recovery_below").asDouble(70),
              Duration.ofMinutes(c.path("recovery_window_minutes").asLong(60)),
              c.path("min_recovery_readings").asInt(2),
              Duration.ofMinutes(c.path("max_reading_gap_minutes").asLong(180)),
              c.path("min_main_runs").asInt(5));
      config.check();
      return config;
    }

    private void check() {
      if (reviewers < 1
          || reviewMinutesPerDay <= 0
          || windowDays < 1
          || minRecoveryReadings < 1
          || maxReadingGap.isNegative()
          || maxReadingGap.isZero()) {
        throw new IllegalArgumentException(
            "capacity: reviewers, review_minutes_per_day, window_days, min_recovery_readings and"
                + " max_reading_gap_minutes must be positive");
      }
      if (!(hold < finish && finish < throttle && throttle <= pause)) {
        throw new IllegalArgumentException(
            "capacity.bands must rise: hold < finish < throttle <= pause");
      }
      if (!(recoveryBelow < throttle)) {
        // Recovering at or above the throttle band would let the controller flip-flop.
        throw new IllegalArgumentException("capacity.recovery_below must be below bands.throttle");
      }
    }

    /** Review minutes the team has per day: c × μ, in minutes. */
    double capacityMinutes() {
      return reviewers * reviewMinutesPerDay;
    }
  }

  /** A pull request as the controller sees it: when it was opened and how risky it is. */
  record PullRequest(int number, Instant opened, Risk tier, boolean open) {}

  /** One signal: its measured value, its target, and the load it implies (percent). */
  record Signal(String name, String measured, String target, double percent, boolean known) {}

  /** The three signals and the pressure (the highest known one). */
  record Signals(Signal review, Signal ciQueue, Signal changeFailure, int backlog) {
    double pressure() {
      return List.of(review, ciQueue, changeFailure).stream()
          .filter(Signal::known)
          .mapToDouble(Signal::percent)
          .max()
          .orElse(0);
    }

    String driver() {
      return List.of(review, ciQueue, changeFailure).stream()
          .filter(Signal::known)
          .max((a, b) -> Double.compare(a.percent(), b.percent()))
          .map(Signal::name)
          .orElse("none");
    }
  }

  /** The controller's memory between readings. */
  record Memory(
      State state,
      @Nullable Instant recoverySince,
      int readingsBelow,
      @Nullable Instant lastReading) {
    static final Memory START = new Memory(State.NORMAL, null, 0, null);

    Memory(State state, @Nullable Instant recoverySince) {
      this(state, recoverySince, recoverySince == null ? 0 : 1, null);
    }
  }

  /** One reading's outcome. */
  record Decision(
      State state,
      double pressure,
      @Nullable Instant recoverySince,
      int readingsBelow,
      Instant at,
      String why) {
    Memory memory() {
      return new Memory(state, recoverySince, readingsBelow, at);
    }
  }

  private Capacity() {}

  /** The band a pressure falls in, ignoring history. */
  static State band(Config c, double pressure) {
    if (pressure > c.pause()) {
      return State.PAUSE;
    }
    if (pressure >= c.throttle()) {
      return State.THROTTLE;
    }
    if (pressure >= c.finish()) {
      return State.FINISH;
    }
    if (pressure >= c.hold()) {
      return State.HOLD;
    }
    return State.NORMAL;
  }

  /**
   * The next state. Going up is immediate. Once throttling (throttle, pause or recovering), the
   * controller keeps throttling while the pressure is at or above the recovery threshold, opens the
   * observation window when it falls below, and restarts the window if the pressure rises again or
   * if readings stop for longer than {@code max_reading_gap_minutes} (pressure was not observed in
   * between). It resumes normal concurrency only when the window has passed and at least {@code
   * min_recovery_readings} readings, all below the threshold, fell inside it.
   */
  static Decision decide(Config c, Memory before, double pressure, Instant now) {
    State band = band(c, pressure);
    String at = percent(pressure);
    if (!before.state().throttling()) {
      return new Decision(band, pressure, null, 0, now, at + " is in the " + band.key() + " band");
    }
    if (band == State.PAUSE) {
      return new Decision(State.PAUSE, pressure, null, 0, now, at + " is above the pause band");
    }
    if (pressure >= c.recoveryBelow()) {
      return new Decision(
          State.THROTTLE,
          pressure,
          null,
          0,
          now,
          at
              + " is not below "
              + percent(c.recoveryBelow())
              + ": keep throttling until it stays below that for "
              + minutes(c.recoveryWindow()));
    }
    boolean gap =
        before.lastReading() != null
            && Duration.between(before.lastReading(), now).compareTo(c.maxReadingGap()) > 0;
    boolean continuing = before.recoverySince() != null && !gap;
    Instant since = continuing ? before.recoverySince() : now;
    int readings = continuing ? before.readingsBelow() + 1 : 1;
    Duration below = Duration.between(since, now);
    if (below.compareTo(c.recoveryWindow()) >= 0 && readings >= c.minRecoveryReadings()) {
      return new Decision(
          State.NORMAL,
          pressure,
          null,
          0,
          now,
          at
              + " has stayed below "
              + percent(c.recoveryBelow())
              + " for "
              + minutes(below)
              + " ("
              + readings
              + " readings): resume normal concurrency");
    }
    return new Decision(
        State.RECOVERING,
        pressure,
        since,
        readings,
        now,
        at
            + " is below "
            + percent(c.recoveryBelow())
            + ": recovery window "
            + minutes(below)
            + " of "
            + minutes(c.recoveryWindow())
            + ", "
            + readings
            + " of "
            + c.minRecoveryReadings()
            + " reading(s)"
            + (gap ? " (restarted: no reading for over " + minutes(c.maxReadingGap()) + ")" : ""));
  }

  /**
   * A reading on incomplete data (a signal query failed) may tighten the admission but never relax
   * it, and does not count toward recovery: the missing signal might be the one that is high.
   * Restarting the recovery window is tightening too. Otherwise the previous decision holds, and
   * the reading is not an observation: the gap rule still measures from the last complete one.
   */
  static Decision onIncompleteData(Decision d, Memory before, Instant now, List<String> degraded) {
    boolean restartsRecovery = before.state() == State.RECOVERING && d.state() == State.THROTTLE;
    if (degraded.isEmpty() || d.state().rank() > before.state().rank() || restartsRecovery) {
      return d;
    }
    return new Decision(
        before.state(),
        d.pressure(),
        before.recoverySince(),
        before.readingsBelow(),
        before.lastReading() == null ? now : before.lastReading(),
        "incomplete data ("
            + String.join(", ", degraded)
            + "): holding the previous decision, "
            + before.state().key());
  }

  /**
   * The signals. Review demand counts pull requests opened in the window (λ per working day), each
   * weighted by its tier's review minutes; CI queue time is the 90th percentile of the runner waits
   * given; the change failure rate is the failed share of main-branch runs given.
   */
  static Signals signals(
      Config c,
      List<PullRequest> pullRequests,
      List<Duration> ciWaits,
      List<Boolean> mainRunFailed,
      Instant now) {
    Instant from = now.minus(c.windowDays(), ChronoUnit.DAYS);
    double minutes = 0;
    int arrivals = 0;
    for (PullRequest pr : pullRequests) {
      if (!pr.opened().isBefore(from) && !pr.opened().isAfter(now)) {
        minutes += c.reviewMinutes().get(pr.tier());
        arrivals++;
      }
    }
    int workingDays = workingDays(now, c.windowDays());
    double demandPerDay = minutes / workingDays;
    double rho = 100 * demandPerDay / c.capacityMinutes();
    Signal review =
        new Signal(
            "review demand",
            String.format(
                Locale.ROOT,
                "%d PR(s) in %d working day(s), %.0f review min/day",
                arrivals,
                workingDays,
                demandPerDay),
            String.format(
                Locale.ROOT,
                "%d reviewer(s) x %.0f min/day",
                c.reviewers(),
                c.reviewMinutesPerDay()),
            rho,
            true);
    Signal ci;
    if (ciWaits.isEmpty()) {
      ci = new Signal("CI queue time", "no CI jobs in the window", "", 0, false);
    } else {
      double p90 = percentile(ciWaits, 0.9).toSeconds() / 60.0;
      ci =
          new Signal(
              "CI queue time",
              String.format(Locale.ROOT, "p90 %.1f min (%d jobs)", p90, ciWaits.size()),
              String.format(Locale.ROOT, "%.0f min", c.ciQueueTargetMinutes()),
              100 * p90 / c.ciQueueTargetMinutes(),
              true);
    }
    Signal failure;
    if (mainRunFailed.size() < c.minMainRuns()) {
      // One failure in three runs is not a rate: too few runs say nothing either way.
      failure =
          new Signal(
              "change failure rate",
              mainRunFailed.size()
                  + " main run(s), fewer than min_main_runs ("
                  + c.minMainRuns()
                  + ")",
              "",
              0,
              false);
    } else {
      long failed = mainRunFailed.stream().filter(f -> f).count();
      double rate = (double) failed / mainRunFailed.size();
      failure =
          new Signal(
              "change failure rate",
              String.format(Locale.ROOT, "%d of %d main runs failed", failed, mainRunFailed.size()),
              String.format(Locale.ROOT, "%.0f%%", 100 * c.changeFailureTarget()),
              100 * rate / c.changeFailureTarget(),
              true);
    }
    int backlog = (int) pullRequests.stream().filter(PullRequest::open).count();
    return new Signals(review, ci, failure, backlog);
  }

  /**
   * Working days (Monday to Friday, UTC) among the {@code days} calendar days ending at {@code
   * now}; at least one, so a weekend-only window does not divide by zero.
   */
  static int workingDays(Instant now, int days) {
    int count = 0;
    var day = now.atZone(ZoneOffset.UTC).toLocalDate();
    for (int i = 0; i < days; i++, day = day.minusDays(1)) {
      if (day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY) {
        count++;
      }
    }
    return Math.max(1, count);
  }

  /** The nearest-rank percentile. */
  static Duration percentile(List<Duration> values, double p) {
    List<Duration> sorted = new ArrayList<>(values);
    sorted.sort(null);
    int rank = (int) Math.ceil(p * sorted.size());
    return sorted.get(Math.clamp(rank - 1, 0, sorted.size() - 1));
  }

  /** Markdown for the job summary; every value comes from the controller, not from a PR. */
  static String report(Config c, Signals s, Decision d, List<String> history) {
    StringBuilder r = new StringBuilder("## Agent capacity\n\n");
    r.append("State: **")
        .append(d.state().key().toUpperCase(Locale.ROOT))
        .append("** (admission: `")
        .append(d.state().admission)
        .append("`): ")
        .append(d.state().action)
        .append(".\n\n");
    r.append("Pressure: **")
        .append(percent(d.pressure()))
        .append("**, driven by ")
        .append(s.driver())
        .append(". ")
        .append(d.why())
        .append(".\n\n");
    r.append("| Signal | Measured | Target or capacity | Load |\n|---|---|---|---|\n");
    for (Signal signal : List.of(s.review(), s.ciQueue(), s.changeFailure())) {
      r.append("| ")
          .append(signal.name())
          .append(" | ")
          .append(signal.measured())
          .append(" | ")
          .append(signal.target())
          .append(" | ")
          .append(signal.known() ? percent(signal.percent()) : "n/a")
          .append(" |\n");
    }
    r.append("\nOpen pull requests: ").append(s.backlog()).append('\n');
    r.append(
        String.format(
            Locale.ROOT,
            "\nBands: below %s normal, %s-%s hold, %s-%s finish first, %s-%s throttle, above %s"
                + " pause; recovery below %s for %s.\n",
            percent(c.hold()),
            percent(c.hold()),
            percent(c.finish()),
            percent(c.finish()),
            percent(c.throttle()),
            percent(c.throttle()),
            percent(c.pause()),
            percent(c.pause()),
            percent(c.recoveryBelow()),
            minutes(c.recoveryWindow())));
    if (!history.isEmpty()) {
      r.append("\n| Reading | Pressure | State |\n|---|---|---|\n");
      history.forEach(h -> r.append(h).append('\n'));
    }
    return r.toString();
  }

  static String percent(double value) {
    return String.format(Locale.ROOT, "%.0f%%", value);
  }

  private static String minutes(Duration d) {
    return d.toMinutes() + " min";
  }

  /**
   * The changed files as the project at {@code prefix} (in a monorepo) sees them: its own with the
   * prefix removed, every other one climbing out of it ({@code ../go/main.go}), as the review
   * command names them, so a gate outside the project is still critical.
   */
  static List<ChangedFile> within(List<ChangedFile> files, String prefix) {
    if (prefix.isEmpty()) {
      return files;
    }
    String p = prefix.endsWith("/") ? prefix : prefix + "/";
    String up = "../".repeat((int) p.chars().filter(c -> c == '/').count());
    List<ChangedFile> seen = new ArrayList<>();
    for (ChangedFile f : files) {
      seen.add(
          new ChangedFile(
              relative(f.path(), p, up),
              relative(f.previousPath(), p, up),
              f.addedLines(),
              f.removedLines(),
              f.changedLines()));
    }
    return seen;
  }

  private static String relative(String path, String prefix, String up) {
    return path.startsWith(prefix) ? path.substring(prefix.length()) : up + path;
  }
}
