package example.guardrails.service;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Date;

/** Formats order dates for reports, in UTC, with an immutable formatter. */
public final class OrderDates {
  private static final DateTimeFormatter DAY = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC);

  private OrderDates() {}

  public static String day(Date when) {
    return DAY.format(when.toInstant());
  }
}
