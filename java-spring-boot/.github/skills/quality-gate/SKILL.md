---
name: quality-gate
description: Execute and interpret Maven quality checks.
---
# Execute and interpret Maven quality checks

Read AGENTS.md and docs/policy.md.

1. Inspect the diff for unauthorized policy changes.
2. Run `./mvnw -B clean verify` from the project root.
3. Inspect reports in target; fix root causes, not scanners.
4. Re-run after edits. Report exact status and missing checks. Never skip checks or invent output.
