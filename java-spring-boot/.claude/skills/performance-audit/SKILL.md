---
name: performance-audit
description: Review Java and Spring performance risks and design measurements.
---
# Review Java and Spring performance risks and design measurements

Read AGENTS.md and docs/policy.md.

1. Identify latency-sensitive and high-volume paths; estimate workload assumptions.
2. Use performance-reviewer; inspect allocation, query count and bounded resources.
3. Choose JMH for isolated JVM questions, real DB tests for query behavior, load tests for end-to-end impact.
4. Compare baseline and candidate with same environment, warmup, data and load. Report distribution, allocations and uncertainty. Do not fabricate speedups.
