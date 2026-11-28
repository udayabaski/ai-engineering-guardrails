---
name: security-audit
description: Review security-sensitive Spring Boot changes and plan negative tests.
---
# Review security-sensitive Spring Boot changes and plan negative tests

Read AGENTS.md and docs/policy.md.

1. Map entry points, identities, trust boundaries and sinks.
2. Use security-reviewer for object-level access, input validation, sensitive data and configuration.
3. Add negative tests, including cross-tenant and unauthenticated access where applicable.
4. Run Maven checks and required external scanners; report actual results and limitations.
