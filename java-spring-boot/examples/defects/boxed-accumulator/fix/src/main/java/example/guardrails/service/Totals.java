package example.guardrails.service;

/** Sums order values. */
public final class Totals {
  private Totals() {}

  public static long sum(long[] values) {
    long total = 0L;
    for (long value : values) {
      total += value;
    }
    return total;
  }
}
