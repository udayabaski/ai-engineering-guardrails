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
5. Commit, then run `tools/review/review.sh plan`. It lists the reviewers this change requires and
   why (risk classifier, guardrails.yaml). Invoke each of them; add any others step 2 suggests.
6. Record each reviewer's JSON result: `tools/review/review.sh record --reviewer NAME < result.json`.
   The recorder validates it against docs/review-result.schema.json and binds it to the exact diff.
7. Close each finding with the test or measurement it names (it must fail on the defect and pass on
   the fix), rerun `./mvnw -B clean verify`, commit, and run the reviewer again: any code change
   makes earlier reviews stale. Record the new result with verification `passed` and the test as
   evidence.
8. Run `tools/review/review.sh gate`; commit `.reviews/`. The same gate runs in CI. Report findings,
   check results (including any not run) and outstanding risks; ESCALATE decisions and gate-file
   changes need a human. The merge goes through protected CI and code-owner review.
