# Contributing

Thanks for helping. This repository makes claims backed by measurements, so contributions follow
the same rule: a change to what the guardrails catch comes with the evidence.

## Before you open a pull request

```sh
cd java-spring-boot
./mvnw spotless:apply
./mvnw -B clean verify                                   # the gate; must pass
python3 -I ../scripts/validate-configurations.py         # repository-wide consistency
```

If you changed a gate, a rule, a seeded case or the harness, also run the seeded-defect check:

```sh
python3 -I scripts/detect_defects.py --jobs 4 --check                               # starter
python3 -I scripts/detect_defects.py --project reference/order-service --jobs 1 --check   # needs Docker
```

## Rules that keep the results honest

- **Measure, don't assert.** A new rule enters the gate only with a seeded case it catches and no
  false positive on corrected code or clean controls (`java-spring-boot/docs/policy.md`, "Adding a
  static-analysis rule").
- **Record expectations from a measured run**, never by hand to match a hope. Changing `expect`,
  `fix_expect` or a finding's `labels` verdict changes the definition of success.
- **Label findings, don't dismiss them.** A finding that is not the seeded defect is `valid-unrelated`
  or `false-positive` with a written reason, or it stays `unverified`
  (`shared-engineering-policies/measurement-protocol.md`).
- **Never weaken a gate to pass.** No lowered thresholds, no new exclusions or suppressions without
  an entry in `java-spring-boot/docs/static-analysis-exclusions.md` and code-owner approval.
- **Keep the copies identical.** Agents and skills exist once per assistant; `guardrails.yaml` and
  `GuardrailsRegistryTest` fail the build when they differ, or when protected paths, the quality
  floor or a policy drift from the configuration.

## What needs code-owner review

Gate configuration, the harness, seeded cases and their expectations, reviewer agents, skills,
assistant instructions, the registry, the schemas, workflows and rulesets. The edit hook asks before
an AI assistant changes them; CODEOWNERS requires a maintainer's approval.

## Adding a stack

Implement the five layers (`shared-engineering-policies/layer-model.md`), a seeded-defect harness
with paired cases and clean controls that reference the shared taxonomy, and a `guardrails.yaml`
that validates against `shared-engineering-policies/schemas/guardrails.schema.json`. Publish the
stack's measured results before claiming what it catches.

## Commits and pull requests

Small, focused pull requests with a description of what changed, why, and how it was verified
(commands and results, including anything not run). By contributing you agree that your
contribution is licensed under the MIT License.
