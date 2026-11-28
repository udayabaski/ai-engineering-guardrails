# Shared engineering policies

Stack-neutral rules that every stack in this repository implements:

- [layer-model.md](layer-model.md): the five layers, their authority, the rules that hold in every stack, and the tool mapping per stack.
- [defect-taxonomy.md](defect-taxonomy.md): defect classes with stable ids. Every seeded case references one, so results compare across stacks.
- [measurement-protocol.md](measurement-protocol.md): the seeded-defect harness contract, the per-layer metrics, and the protocols for the AI-reviewer and end-to-end experiments.

Stack-specific policy (tool ownership, protected paths, adoption tiers) lives in each stack, for example
[`java-spring-boot/docs/policy.md`](../java-spring-boot/docs/policy.md). If a stack's policy conflicts
with this directory, this directory wins. Changes here need code-owner review because they change
the definition of success for every stack.
