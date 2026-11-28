package example.benchmarks;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Membership tests: List.contains is a linear scan, HashSet.contains a hash lookup. Probes cycle
 * through 1024 keys, half present and half absent, so the JIT cannot fold the result.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class LookupBenchmark {
  private static final int PROBES = 1024;

  @Param({"16", "1024", "65536"})
  int size;

  List<String> list;
  Set<String> set;
  String[] probes;
  int next;

  @Setup
  public void setUp() {
    list = new ArrayList<>(size);
    for (int i = 0; i < size; i++) {
      list.add("sku-" + i);
    }
    set = new HashSet<>(list);
    probes = new String[PROBES];
    for (int i = 0; i < PROBES; i++) {
      // Even probes exist (spread over the list), odd probes do not.
      probes[i] = i % 2 == 0 ? "sku-" + (i * 7919L % size) : "missing-" + i;
    }
  }

  @Benchmark
  public boolean listContains() {
    return list.contains(probes[next++ & (PROBES - 1)]);
  }

  @Benchmark
  public boolean hashSetContains() {
    return set.contains(probes[next++ & (PROBES - 1)]);
  }
}
