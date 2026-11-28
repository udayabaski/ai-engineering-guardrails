---
name: database-change
description: Implement and verify a persistence or schema change.
---
# Implement and verify a persistence or schema change

Read AGENTS.md and docs/policy.md.

1. Identify transaction, consistency, index and migration requirements.
2. Use spring-reviewer and reliability-reviewer for persistence semantics.
3. Design backward-compatible migration and rollback/forward-fix strategy.
4. Use real database integration tests, concurrency tests and query-count checks as appropriate.
5. Report migration risk and evidence.
