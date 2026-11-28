package example.benchmarks;

import java.util.Arrays;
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

/** Building a delimited line: repeated += against StringBuilder and String.join. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class StringBuildingBenchmark {
  @Param({"10", "1000"})
  int parts;

  String[] fields;

  @Setup
  public void setUp() {
    fields = new String[parts];
    Arrays.setAll(fields, i -> "field-" + i);
  }

  @Benchmark
  public String repeatedConcatenation() {
    String line = "";
    for (String field : fields) {
      line += field + ",";
    }
    return line;
  }

  @Benchmark
  public String stringBuilder() {
    StringBuilder line = new StringBuilder();
    for (String field : fields) {
      line.append(field).append(',');
    }
    return line.toString();
  }

  @Benchmark
  public String stringJoin() {
    return String.join(",", fields) + ",";
  }
}
