package example.benchmarks;

import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The regex-compiled-per-call seeded defect, which no static tool catches: String.matches compiles
 * the pattern on every call; a static Pattern compiles it once.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class RegexBenchmark {
  private static final String SKU_REGEX = "[A-Z]{3}-\\d{4}";
  private static final Pattern SKU = Pattern.compile(SKU_REGEX);
  private static final String[] INPUTS = {"ABC-1234", "abc-1234", "XYZ-0001", "XYZ-12345"};

  int next;

  @Benchmark
  public boolean compiledPerCall() {
    return INPUTS[next++ & 3].matches(SKU_REGEX);
  }

  @Benchmark
  public boolean precompiledPattern() {
    return SKU.matcher(INPUTS[next++ & 3]).matches();
  }
}
