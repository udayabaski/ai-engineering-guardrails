---
name: performance-audit
description: Review Java and Spring performance risks and design measurements.
---
# Review Java and Spring performance risks and design measurements

Read AGENTS.md and docs/policy.md.

1. Identify latency-sensitive and high-volume paths; estimate workload assumptions.
2. Use performance-reviewer; inspect allocation, query count and bounded resources.
3. Pick the validation level for each risk (docs/performance.md): static rule, JMH microbenchmark for isolated JVM questions (time and bytes allocated per operation), JFR or async-profiler for where time and allocation go in the running application, real-database query-count tests for data access, and a load test for latency, throughput and saturation.
4. Compare baseline and candidate on the same machine, JVM, flags, warmup, data and load. Report score with its error, allocation per operation, GC activity and the environment. Run JMH with `-prof gc`. Do not assume a result, do not fabricate speedups, and report a measurement that shows no difference as such.
5. A claimed improvement without a measurement stays a hypothesis; record it as a follow-up, not a fix.
