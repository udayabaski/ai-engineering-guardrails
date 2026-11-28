package example.orders.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** Timestamps never carry more precision than the database stores, on any operating system. */
class ClockConfigTest {
  @Test
  void truncatesNanosecondsToMicroseconds() {
    Clock nanosecondSource =
        Clock.fixed(Instant.parse("2026-11-28T18:25:48.875684299Z"), ZoneOffset.UTC);

    assertThat(ClockConfig.databasePrecision(nanosecondSource).instant())
        .isEqualTo(Instant.parse("2026-11-28T18:25:48.875684Z"));
  }
}
