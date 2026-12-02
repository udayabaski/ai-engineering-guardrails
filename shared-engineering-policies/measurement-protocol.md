# Measurement protocol

A claim that a layer "improves quality" is only accepted if it rests on these measurements. A
claim about cost needs them as well. Every stack implements the same harness contract, so results are
comparable across stacks.

## 1. Seeded-defect cases (implemented for Java)

Each case is a directory `examples/defects/<case>/` in the stack:

```
case.json                 metadata and recorded expectations (schema below)
src/main/...              the defective code, overlaid on a clean copy of the stack's sample app
src/test/...              optional: the test a specialist reviewer should require
fix/src/main/...          the corrected code; the same test runs against it
```

The harness copies the repository to a throwaway directory, overlays the case, runs **the real
gates** and attributes each finding to the injected files. It runs every case twice:

- **defect**: what each layer reports. That gives detection and misses.
- **fix**: anything reported here is a **false positive**, and a failing case test means the test is wrong. Without the fix run you cannot tell whether a test catches the defect or simply always fails.

The repository is never modified and no gate is relaxed. Report-only goals and "continue on test
failure" are used inside the throwaway copy only, so each layer reports independently even when an
earlier one would have stopped the build.

### `case.json`

| Field | Meaning |
|---|---|
| `title`, `category`, `description` | Human-readable; `category` is security, performance, correctness, reliability, architecture, maintainability or operations |
| `taxonomy` | Id from [defect-taxonomy.md](defect-taxonomy.md); validated by the harness |
| `intended_owner` | `static`, `test` or `reviewer`: the hypothesis before measuring |
| `reviewer`, `evidence` | Which specialist should catch it, and the test/measurement that closes it |
| `on_target` | `layer:rule` ids that identify *this* defect. Other static findings are reported as off-target noise and do not count as detection |
| `expect`, `fix_expect` | Recorded `layer:rule` findings for each variant; `--check` fails when the measured findings differ |
| `labels` | Optional. A human verdict for a finding that is not the seeded defect: `{"layer:rule": {"verdict": "valid-unrelated" or "false-positive", "reason": "..."}}`. Without a label the finding is *unverified* |
| `fix_is_source` | Optional. The fix variant is the production code; the harness refuses to run if a fix file differs from the source it replaces |

`expect` is recorded **from a measured run**, never written by hand to match a hope. Changing it is
a gate change and needs human approval.

### Clean controls
Each stack also keeps `examples/controls/<name>/`: correct, idiomatic code that uses the same risky
APIs as the defects (a parameterized query, `SecureRandom`, a hardened XML parser, try-with-resources).
A control has no seeded defect and no fix variant, so every finding on it is noise by construction:
it either gets a label (`valid-unrelated` if the "correct" sample really has an issue, which then
needs fixing, or `false-positive`) or stays unverified. Its findings are recorded in `expect`, so
`--check` catches changes.

### Outcome classes
Correcting the seeded defect does not make every other warning wrong. Every finding falls in exactly
one class:

| Class | Meaning |
|---|---|
| True positive | An on-target finding on a defect variant: the layer identified the seeded defect |
| Valid, unrelated | A real issue that is not the seeded defect, on any variant (for example a corrected SQL-injection sample that still stores a caller-owned connection) |
| Confirmed false positive | Judged wrong by a human, with the reason recorded in `labels` |
| Unverified | Not yet judged. The default: a finding is never assumed valid or false |
| False negative | A defect variant that no layer caught |

Labels are part of the recorded results: changing one is a change to the definition of success and
needs code-owner review.

### Metrics per layer

| Metric | Definition | Why it matters |
|---|---|---|
| Detected | Defect variants with an on-target finding | Recall |
| Only this layer | Defects no other layer caught | What you lose by removing the layer |
| Only gate | Defects no other *deterministic* gate caught | Without it, the defect depends on a reviewer asking for a test |
| Valid, unrelated | Findings judged real but not the seeded defect (defect, fix and control variants) | Value beyond the seeded defects |
| False positives | Findings judged wrong (defect, fix and control variants) | Each blocks a correct change or needs a documented exclusion |
| Unverified | Findings not yet judged | Judgment debt; keep it at zero before publishing |
| Cost | Median wall-clock seconds on the clean repository, measured sequentially | Developer-loop and CI cost |

### Candidate rules
A stack may evaluate rules that are not in its gate. The harness enables them only inside its
throwaway copies, reports them separately from the gate layers, and measures each one three ways:
on-target hits on defect variants, hits on fix variants (false positives), and hits on the clean
sample application (noise). A rule is promoted only if it catches a defect that no current gate
catches and has neither false positives nor noise. A clean rule that only duplicates an existing
gate stays out, so each concern keeps exactly one gating owner. Promoting a rule is a gate change.

### Writing good cases
- Write the defect the way an assistant plausibly writes it, not the way a tool's documentation shows it.
- When a tool catches a case, add a **syntactic variant** of the same defect, for example an empty catch next to `return 0` in the catch. Pattern-based tools are often brittle, and only paired cases show it.
- Keep secrets out of git: use a placeholder that the harness replaces with a random value at run time.
- Cases written by the framework's author are biased toward what the author knows the tools catch. Keep a **holdout set** written by someone else and report it separately.

## 2. AI reviewer layer (protocol defined, not yet measured)

For each case, give the reviewer named in `case.json` only the diff (defect variant, then fix
variant) and the repository. Repeat at least 5 times per variant with a fixed model, version and prompt.

**Blind the reviewer.** Run it in a copy of the repository that contains the case's code only, with no
`examples/defects/`, `case.json`, `fix/` variant, case test, `RESULTS.md` or `results.json`. Otherwise
the reviewer can read the answer instead of finding the defect. What is being measured is the whole
chain: an unknown defect, a reviewer that finds it, a test it asks for, and that test failing on the
defect and passing on the fix. The seeded-defect harness above only shows the last step, with a
prewritten test.

| Metric | Definition |
|---|---|
| Recall | Fraction of runs in which the reviewer identifies the seeded defect *and* names evidence equivalent to `evidence` |
| Test yield | Fraction of runs in which the requested test, once written, fails on the defect and passes on the fix |
| False positives | Findings of medium severity or higher on the fix variant |
| Cost | Input/output tokens, price and latency per review |

Do not count duplicate findings twice. A reviewer finding without a credible failure scenario counts
as a false positive.

## 3. End-to-end experiment (pilot run)

A pilot ran conditions A, C and D on one Java task: [Experiment B results](../java-spring-boot/examples/experiment-b/RESULTS.md).

Run identical feature prompts against the same starting commit with:

- **A** no custom guardrails
- **B** instruction files only
- **C** deterministic gates only
- **D** full guardrails

Fix the model, version, budget, starting commit and acceptance tests. Repeat the trials and keep the
diffs and raw reports. Score defect recall on hidden seeded bugs and on human-labeled findings, as
well as false positives, missed severe findings, first-pass CI rate, review time, tool/model cost and
latency. For performance claims, use a real benchmark. Publish failures and limitations alongside
successes.
