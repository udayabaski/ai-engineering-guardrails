package example.guardrails.service;

import java.text.SimpleDateFormat;
import java.util.Date;

/** Formats order dates for reports. */
public final class OrderDates {
  private static final SimpleDateFormat DAY = new SimpleDateFormat("yyyy-MM-dd");

  private OrderDates() {}

  public static String day(Date when) {
    return DAY.format(when);
  }
}
