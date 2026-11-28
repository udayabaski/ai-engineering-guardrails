package example.benchmarks;

import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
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

/** Summing boxed values with Stream&lt;Integer&gt; against a primitive IntStream. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class StreamBenchmark {
  @Param({"1000", "100000"})
  int size;

  int[] primitives;
  List<Integer> boxed;

  @Setup
  public void setUp() {
    primitives = new SplittableRandom(42).ints(size, 0, 1_000).toArray();
    boxed = IntStream.of(primitives).boxed().toList();
  }

  /** Boxed all the way: reduce with Integer::sum re-boxes each partial sum. */
  @Benchmark
  public int boxedStreamReduce() {
    return boxed.stream().reduce(0, Integer::sum);
  }

  /** Boxed source, primitive pipeline: unboxes each element once. */
  @Benchmark
  public int boxedListMapToInt() {
    return boxed.stream().mapToInt(Integer::intValue).sum();
  }

  @Benchmark
  public int intStreamSum() {
    return IntStream.of(primitives).sum();
  }
}
