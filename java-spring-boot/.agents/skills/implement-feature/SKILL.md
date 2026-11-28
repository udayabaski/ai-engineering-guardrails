---
name: implement-feature
description: Implement a Java/Spring Boot feature with engineering guardrails.
---
# Implement a Java/Spring Boot feature with engineering guardrails

Read AGENTS.md and docs/policy.md.

1. Read the engineering contract and identify acceptance criteria and affected call paths.
2. Identify risk areas: security, data, concurrency, public API, performance, deployment.
3. Implement the smallest behavior-preserving design with validation and relevant tests.
4. Invoke the appropriate read-only reviewers for high-risk changes.
5. Run `./mvnw spotless:apply` if needed; run `./mvnw -B clean verify`.
6. Report findings, actual check results and outstanding risks; request human approval where required.
