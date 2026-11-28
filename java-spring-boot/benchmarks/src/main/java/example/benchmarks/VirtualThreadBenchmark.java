package example.benchmarks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * One operation = 1000 tasks that each block for 10 ms (as a remote call would), run on a fixed
 * platform-thread pool or on one virtual thread per task. Blocking work only: for CPU-bound work
 * virtual threads add nothing.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 2, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(2)
@State(Scope.Benchmark)
public class VirtualThreadBenchmark {
  private static final int TASKS = 1000;
  private static final Duration BLOCK = Duration.ofMillis(10);

  @Param({"fixed-32", "fixed-256", "virtual"})
  String executor;

  ExecutorService pool;
  List<Callable<Integer>> tasks;

  @Setup(Level.Trial)
  public void setUp() {
    pool =
        switch (executor) {
          case "fixed-32" -> Executors.newFixedThreadPool(32);
          case "fixed-256" -> Executors.newFixedThreadPool(256);
          case "virtual" -> Executors.newVirtualThreadPerTaskExecutor();
          default -> throw new IllegalArgumentException(executor);
        };
    tasks = new ArrayList<>(TASKS);
    for (int i = 0; i < TASKS; i++) {
      int id = i;
      tasks.add(() -> {
        Thread.sleep(BLOCK);
        return id;
      });
    }
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    pool.close();
  }

  @Benchmark
  public int blockingTasks() throws InterruptedException, ExecutionException {
    int sum = 0;
    for (Future<Integer> result : pool.invokeAll(tasks)) {
      sum += result.get();
    }
    return sum;
  }
}
