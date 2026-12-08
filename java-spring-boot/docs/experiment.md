# Evaluate the guardrails before publishing claims
The protocol is shared by all stacks: [measurement-protocol.md](../../shared-engineering-policies/measurement-protocol.md).

- **Seeded-defect detection (§1):** implemented. `scripts/detect_defects.py`, results in [`examples/defects/RESULTS.md`](../examples/defects/RESULTS.md).
- **Routing (§2a):** measured. Which reviewer each seeded defect reaches: [`routing-evaluation.md`](routing-evaluation.md).
- **AI reviewer layer (§2):** harness built, not yet run (it needs a key): [`reviewer-recall.md`](reviewer-recall.md). `case.json` already names the reviewer and the required evidence for each case.
- **A/B/C/D experiment (§3):** a pilot ran (A, C and D, 3 runs each, one task, Claude Code with
  Opus 5.5): every run passed all hidden checks, so it shows no measurable difference on that task,
  and the full framework cost about 7× as much. A tightened hidden suite (18 checks) gave the same
  result. Design and results:
  [`examples/experiment-b/`](../examples/experiment-b/RESULTS.md).
