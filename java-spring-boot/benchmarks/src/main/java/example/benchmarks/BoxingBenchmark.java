package example.benchmarks;

import java.util.SplittableRandom;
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
 * The boxed-accumulator seeded defect (examples/defects/boxed-accumulator), which no static tool
 * catches. Whether {@code Long total += value} allocates depends on the JIT: escape analysis may
 * remove the boxes. The gc.alloc.rate.norm column (bytes per operation) shows what actually happens
 * on this JVM.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class BoxingBenchmark {
  @Param({"1000", "100000"})
  int size;

  long[] values;

  @Setup
  public void setUp() {
    values = new SplittableRandom(42).longs(size, 0, 1_000_000).toArray();
  }

  @Benchmark
  public long boxedAccumulator() {
    Long total = 0L;
    for (long value : values) {
      total += value;
    }
    return total;
  }

  @Benchmark
  public long primitiveAccumulator() {
    long total = 0L;
    for (long value : values) {
      total += value;
    }
    return total;
  }
}
