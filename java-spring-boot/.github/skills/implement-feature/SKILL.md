---
name: implement-feature
description: Implement a Java/Spring Boot feature with engineering guardrails.
---
# Implement a Java/Spring Boot feature with engineering guardrails

Read AGENTS.md and docs/policy.md. Cheap deterministic checks run before any reviewer, so reviewer
tokens are spent only on code that already passes the gate.

1. Read the engineering contract; identify acceptance criteria and affected call paths.
2. Classify risk: security, data, concurrency, public API, performance, deployment. The risk areas
   decide which reviewers step 5 needs.
3. Implement the smallest behavior-preserving design with validation and relevant tests.
4. Run `./mvnw spotless:apply` if needed, then `./mvnw -B clean verify`. Fix every finding at its
   root cause; never edit gate configuration or suppress a finding to pass.
5. Invoke the read-only reviewers matching the risk areas from step 2 (for example security-reviewer
   for authorization or input handling, reliability-reviewer for concurrency or retries).
6. Close each reviewer finding with the test or measurement it names: the test must fail on the
   defect and pass on the fix.
7. Rerun `./mvnw -B clean verify`.
8. Report findings, actual check results (including any check not run) and outstanding risks;
   request human approval where required. The merge goes through protected CI and code-owner review.
