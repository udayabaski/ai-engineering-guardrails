# Performance validation

Performance review is only useful when it ends in a measurement. A performance finding is a
hypothesis until one of four levels confirms or refutes it, and the reviewer names the level that
can.

| Level | Tools | What it validates | Status in this repository |
|---|---|---|---|
| 1. Source and bytecode | PMD, SpotBugs, Error Prone (the quality gate) | Known inefficient patterns | Operational: part of `./mvnw verify` |
| 2. JVM microbenchmark | JMH with `-prof gc` | Time and bytes allocated per operation, GC activity, throughput under contention | Operational: [`benchmarks/`](../benchmarks/), 7 scenarios, [results](../benchmarks/results/RESULTS.md) |
| 3. Application profiling | JFR (built into the JDK), async-profiler | Where CPU time and allocation go, GC pauses, lock contention, in a real run | Operational for JFR (verified, below); async-profiler documented, not verified here |
| 4. System level | Gatling or k6 against a running service | Latency percentiles, throughput, saturation, pool behavior | Planned: scenarios below, against the [order service](../reference/order-service/) |

Level 1 is cheap and runs on every change, but it is incomplete. Two of the seeded defects, a boxed
accumulator and a regular expression compiled on every call, pass every static tool
([RESULTS.md](../examples/defects/RESULTS.md)). Levels 2 to 4 cost more and run when a change touches
a hot path, not on every build.

## Level 2: JMH

```sh
cd java-spring-boot/benchmarks
../mvnw -B package
java -jar target/benchmarks.jar -prof gc -rf json -rff results/jmh-results.json   # ~10 minutes
python3 -I report.py results/jmh-results.json > results/RESULTS.md
java -jar target/benchmarks.jar BoxingBenchmark -p size=1000                       # one benchmark
```

Rules for a result to count:
- Same machine, JVM and flags for the baseline and the candidate. The report records them.
- Read the score with its error. Two results whose error intervals overlap are not different.
- Read bytes per operation (`gc.alloc.rate.norm`) next to time; allocation shows up as GC work and tail latency under load even when a microbenchmark's time looks fine.
- Do not predict the result. The JIT can remove allocations (escape analysis), fold constants and eliminate dead code; let the measurement show what happens.
- Microbenchmark speedups do not translate one to one into application latency. They tell you what a construct costs; level 3 tells you whether that cost matters in the application.

### What the measurements show

From [results/RESULTS.md](../benchmarks/results/RESULTS.md): Apple M5 Max, HotSpot 25.0.4.1, default
flags, 2 forks x 5 iterations. Ratios are rounded and hold for this setup only.

| Scenario | Result |
|---|---|
| Boxing: `Long` vs `long` accumulator | Escape analysis did **not** remove the boxes: the boxed loop allocated 24 B per addition (24,000 B/op for 1,000 values; 2.4 MB/op for 100,000) and caused GC activity. It was about 9–10x slower (1,931 vs 202 ns for 1,000 values). The primitive loop allocated nothing. |
| Streams: `Stream<Integer>` vs `IntStream` | `reduce(0, Integer::sum)` on boxed values was about 20x slower than `IntStream.sum()` for 1,000 values and allocated 16 B per element. Most of that is re-boxing each partial sum: `mapToInt(Integer::intValue).sum()` on the same boxed list was only 1.4x slower than `IntStream` and allocated a constant 232 B. |
| Lookup: `List.contains` vs `HashSet.contains` | `HashSet` stayed at 2–3 ns from 16 to 65,536 elements. `List` grew linearly: 11 ns at 16 elements, 583 ns at 1,024, 35.8 µs at 65,536. Even at 16 elements the set was 5x faster. |
| Strings: `+=` vs `StringBuilder` vs `String.join` | With 10 parts, `+=` was only 1.3x slower than `StringBuilder` (modern javac compiles concatenation efficiently). With 1,000 parts it was 23x slower and allocated 4.9 MB per line against 47 KB: the cost is quadratic, so it appears only at scale. `String.join` was fastest in both. |
| Regex: compiled per call vs reused `Pattern` | `String.matches` took 82 ns and allocated 1,080 B per call; a reused `Pattern` took 25 ns and 136 B (the `Matcher`). About 3.3x. |
| Contention: 8 threads on one counter | `synchronized`: 5.7 ops/µs. `AtomicLong`: 152 ops/µs (27x). `LongAdder`: 1,784 ops/µs (12x `AtomicLong`). `LongAdder` gets there by not producing a current value on each increment, so it only fits counters that are read rarely. |
| Virtual threads: 1,000 tasks blocking 10 ms each | Fixed pool of 32: 378 ms. Fixed pool of 256: 51 ms. A virtual thread per task: 12.6 ms, close to the 10 ms floor. Virtual threads allocated about 10x more per operation (857 KB vs 86 KB: thread objects and stacks live on the heap). This is blocking work; CPU-bound work does not benefit. |

## Level 3: profiling

**JFR**, inside a benchmark. This was verified on the boxed accumulator: the recording's allocation
samples are `java.lang.Long`, attributed to `BoxingBenchmark.boxedAccumulator()` line 42, the
`total += value` line that no static tool reports.

```sh
java -jar target/benchmarks.jar BoxingBenchmark.boxedAccumulator -p size=1000 -f 1 -prof "jfr:dir=/tmp/jfr"
jfr print --events jdk.ObjectAllocationSample /tmp/jfr/*/profile.jfr | grep objectClass
jfr summary /tmp/jfr/*/profile.jfr     # also jdk.ExecutionSample (CPU), jdk.GarbageCollection, jdk.JavaMonitorEnter (locks)
```

**JFR**, on a running application (for example the order service under a load test):

```sh
java -XX:StartFlightRecording=duration=120s,filename=orders.jfr,settings=profile -jar app.jar
jfr print --events jdk.ExecutionSample orders.jfr      # or open orders.jfr in JDK Mission Control
```

**async-profiler** gives lower-overhead CPU, allocation and lock flame graphs. Install it
separately, then use it from JMH with `-prof async:libPath=/path/to/libasyncProfiler.so;output=flamegraph`
or attach it to a running JVM with `asprof`. Not installed or verified in this repository.

## Level 4: system level (planned)

Microbenchmarks cannot show these. They need the order service under controlled load with a
latency SLO, run against PostgreSQL, Kafka and Redis:

| Scenario | Compare | Measure |
|---|---|---|
| Database access | The `n-plus-one-order-list` defect against the batch fetch | p50/p95/p99 latency and statements per request as the page size grows |
| Serialization | Full entity-shaped responses against projected response records | Response size, latency, allocation |
| Connection pools | Hikari pool sizes 5, 10, 20, 50 at fixed request rates | Latency percentiles, pool wait time, database CPU |
| Virtual threads in the service | `spring.threads.virtual.enabled` on and off with a slow downstream | Throughput and latency at saturation |

Each needs a fixed load profile (rate, duration, warmup), a baseline run and a candidate run on the
same environment, and the raw reports kept with the results.

## For reviewers

The `performance-reviewer` agent and the `performance-audit` skill assign each finding a level and
name the benchmark, profile or load test that closes it. A claimed speedup without that measurement
stays a hypothesis.

The benchmark sources deliberately contain the patterns they measure, so the `benchmarks/` module is
not under PMD or SpotBugs; it is held to Spotless only. Projects created with
`scripts/new-java-project.sh` do not include `benchmarks/`. To benchmark your own hot path, copy the
module, replace the benchmarks with your code, and keep the run rules above.
