package example.benchmarks;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/**
 * A shared counter incremented by 8 threads at once: a synchronized method, AtomicLong
 * (compare-and-swap on one cell) and LongAdder (striped cells). Throughput is summed over threads.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@Threads(8)
@State(Scope.Benchmark)
public class ContentionBenchmark {
  private final Object lock = new Object();
  private long synchronizedCount;
  private final AtomicLong atomic = new AtomicLong();
  private final LongAdder adder = new LongAdder();

  @Benchmark
  public long synchronizedCounter() {
    synchronized (lock) {
      return ++synchronizedCount;
    }
  }

  @Benchmark
  public long atomicLong() {
    return atomic.incrementAndGet();
  }

  @Benchmark
  public void longAdder() {
    adder.increment();
  }
}
