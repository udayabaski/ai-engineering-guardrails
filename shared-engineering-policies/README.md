# Shared engineering policies

Stack-neutral rules that every stack in this repository implements:

- [layer-model.md](layer-model.md): the five layers, their authority, the rules that hold in every stack, and the tool mapping per stack.
- [defect-taxonomy.md](defect-taxonomy.md): defect classes with stable ids. Every seeded case references one, so results compare across stacks.
- [schemas/](schemas/): `guardrails.schema.json` (each stack's registry) and `review-result.schema.json` (reviewer output). Canonical here; each stack keeps an identical copy, checked by `scripts/validate-configurations.py` and the stack's drift test.
- [measurement-protocol.md](measurement-protocol.md): the seeded-defect harness contract, the per-layer metrics, and the protocols for the AI-reviewer and end-to-end experiments.

Each stack states its standard in a machine-readable registry, `guardrails.yaml` (for Java: [`java-spring-boot/guardrails.yaml`](../java-spring-boot/guardrails.yaml)), whose policies reference the taxonomy ids defined here. A test in each stack fails when that stack's configuration drifts from its registry; generating configuration from the registry is the next step.

Stack-specific policy (tool ownership, protected paths, adoption tiers) lives in each stack, for example
[`java-spring-boot/docs/policy.md`](../java-spring-boot/docs/policy.md). If a stack's policy conflicts
with this directory, this directory wins. Changes here need code-owner review because they change
the definition of success for every stack.
