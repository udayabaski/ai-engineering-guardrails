# AI Engineering Guardrails

Guardrails for AI-assisted software engineering, **measured** rather than asserted. For each layer
(instructions, skills, AI reviewers, deterministic gates, CI) this repository shows which defects
it catches, which it misses, what it costs, and how often it blocks correct code.

```
ai-engineering-guardrails/
├── shared-engineering-policies/   stack-neutral layer model, defect taxonomy, measurement protocol
├── java-spring-boot/              implemented and measured (Java 25, Spring Boot 4.2, Maven)
├── python-fastapi/                planned
├── typescript-nodejs/             planned
└── go/                            planned
```

Java is the reference stack. A new stack is added only when it can produce the same seeded-defect
results, so the stacks can be compared defect class by defect class.

## What the measurements show (Java / Spring Boot)

22 seeded defects, each with a corrected variant. They run through the real gates by
[`scripts/detect_defects.py`](java-spring-boot/scripts/detect_defects.py). Full matrix:
[`java-spring-boot/examples/defects/RESULTS.md`](java-spring-boot/examples/defects/RESULTS.md).

| Outcome | Defects | Which |
|---|---|---|
| Caught by deterministic gates (no reviewer needed) | **11 / 22** | SQL injection, weak random, int overflow, `==` on strings, redundant boxing, empty catch, ConcurrentHashMap race, null dereference, field injection, layering, Actuator exposure |
| Caught **only** by a test a reviewer must require | **7 / 22** | IDOR, path traversal, card number in logs, money as `double`, N+1 lookups, swallowed exception (`return 0`), unbounded request list |
| Missed by every layer measured | **3 / 22** | boxed accumulator (needs JMH), ConcurrentMap race, singleton-field race (need stress tests) |
| Not measured locally | 1 / 22 | hardcoded secret: owned by Gitleaks, which runs in CI |

| Gate | Detected | Only gate that catches | False positives on the fix | Cost (s) |
|---|---|---|---|---|
| Error Prone + NullAway | 1 | 1 | 0 | +0.40 over plain `javac` |
| PMD (focused ruleset) | 2 | 1 | 0 | 0.45 |
| SpotBugs + FindSecBugs | 6 | 5 | **2** | 1.48 |
| ArchUnit | 2 | 2 | 0 | 0.38 |
| Existing guard tests | 1 | 1 | 0 | 2.33 (all tests) |

The whole local gate (`./mvnw -B clean verify`) takes 7.6 s on the sample app (median of 3 runs).

### Findings
1. **The deterministic gates are cheap and earn their place.** Each gate catches at least one defect no other gate catches, and the full gate adds seconds, not minutes. On this evidence, none of them should be removed.
2. **The largest layer is the test the reviewer demands.** Seven defects, including the two most serious security issues (IDOR and path traversal), pass every static tool and fail only a test someone asked for. An AI reviewer adds value when it requires that test, not when it leaves a comment. That is the next thing to measure (see [protocol §2](shared-engineering-policies/measurement-protocol.md#2-ai-reviewer-layer-protocol-defined-not-yet-measured)).
3. **Pattern-based tools are brittle to syntax.** The same defect is caught in one form and missed in another:
   - an empty `catch` is caught by PMD; `catch (…) { return 0; }` is not;
   - check-then-act on a field declared `ConcurrentHashMap` is caught by SpotBugs; declared `ConcurrentMap`, it is not;
   - path traversal through `Path.resolve(userInput)` is not modeled by FindSecBugs.

   A passing static scan is weak evidence for any defect class whose owner in the [taxonomy](shared-engineering-policies/defect-taxonomy.md) is "test" or "reviewer".
4. **Noise has a cost too.** At threshold Low, FindSecBugs reports `CRLF_INJECTION_LOGS` on the card-number case, which is a real report about a different problem. It reports it again on the corrected code. SpotBugs `EI_EXPOSE_REP2` fires on correct JDBC code. Each of these fixes would need a documented exclusion before it could merge.
5. **Some defects need a measurement, not a review comment.** The boxed accumulator and the two races fail no test and no gate. Only a JMH benchmark or a concurrency stress test turns them into evidence.

### Limits of these results
- The sample app is small, and the cases were written by the framework's author. Expect selection bias toward patterns the author knew about. A holdout set written by others is planned.
- Gitleaks, CodeQL and Trivy run only in CI ([workflows](.github/workflows/)). The AI reviewer layer and the A/B/C/D experiment are specified but **not yet measured**.
- Costs are wall-clock times on one developer machine (JDK 25.0.4, Apple Silicon). Absolute numbers will differ on your hardware; the ratios between gates are what to compare.

## Quick start (Java)
```sh
cd java-spring-boot
./mvnw -B clean verify                                      # the default gate
python3 -I scripts/detect_defects.py --jobs 4 --check       # reproduce the detection matrix
python3 -I scripts/detect_defects.py --jobs 4 --cost 3 --write   # regenerate RESULTS.md with costs
```
Open your coding agent inside `java-spring-boot/` so it loads that stack's `CLAUDE.md`/`AGENTS.md`,
hooks and reviewers.

## Roadmap
1. **Measure the AI reviewer layer** on the existing 22 cases: recall, test yield, false positives and token cost per reviewer.
2. Add a **holdout set** of cases written by contributors other than the author.
3. Run the **A/B/C/D experiment** (no guardrails, instructions only, gates only, full).
4. Port to **Python / FastAPI**: same taxonomy, same harness contract, its own measured tool choices.
5. Then TypeScript / Node.js and Go.

## Contributing a stack
A stack is accepted when it has a sample app that passes its own gate, a harness that implements
[the measurement protocol](shared-engineering-policies/measurement-protocol.md), and seeded cases
covering every taxonomy class. Defect classes the stack's tools cannot catch belong in the results as
misses; leaving them out would hide what the layers miss.
