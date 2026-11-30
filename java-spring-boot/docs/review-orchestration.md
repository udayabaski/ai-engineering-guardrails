# Risk-based review orchestration

Instructions tell the coding agent to ask the right reviewers. This harness checks that it did: a
CI gate works out which reviewers a change needs and fails the pull request unless each of them
returned a valid review **of this exact change**.

```
git diff (merge base..HEAD)
  -> risk classifier        tools/review/review.sh plan     (guardrails.yaml: review.triggers)
  -> reviewer agents        security, performance, spring, reliability, architecture, test, operations, dependency
  -> recorder               tools/review/review.sh record   (schema check, binding to the diff)
  -> aggregator and gate    tools/review/review.sh gate     (CI check "Review coverage")
  -> decision               accept | changes required | escalate to a human
```

## Risk classifier

Deterministic, no model calls. Each trigger in `guardrails.yaml` names an area, a level, path globs
matched against the changed files, and regular expressions matched against the lines the change
adds to production code (`src/main/**`; documentation and tests alone need no review). For example,
an added `@Transactional` selects persistence (spring-reviewer, reliability-reviewer), a change to
`SecurityConfig` selects authorization (security-reviewer), a `pom.xml` change selects dependencies.

The risk level is the highest matched area's level. A change over `large_change_lines`, or one that
touches a `critical_paths` entry, is high risk, and high risk also requires test-reviewer.

```sh
tools/review/review.sh plan            # against origin/main; --base REF for another branch
```

## Reviewer output

Every reviewer, in every assistant, returns one JSON object matching
[`review-result.schema.json`](review-result.schema.json): reviewer, status, findings (policy id from
`guardrails.yaml`, severity, confidence, file, line, category, failure scenario, recommendation,
verification type and status), the areas it could not verify, and a decision (`APPROVED`,
`CHANGES_REQUIRED`, `ESCALATE`).

## Binding a review to the change

`tools/review/review.sh record --reviewer NAME < result.json` refuses to record with uncommitted
changes, validates the result against the schema, discards any binding the reviewer supplied, and
adds its own: the commit, the merge base and a SHA-256 fingerprint of the diff. It writes
`.reviews/NAME.json`, which is excluded from the diff it describes.

The gate recomputes the fingerprint. A review counts only if the fingerprints match, so:

- any change to the pull request's code makes every earlier review stale;
- a change to the base version of a file the pull request touches also makes it stale;
- rebasing onto an unrelated `main` keeps reviews valid (the diff is unchanged).

## Gate decision

The pull request fails unless:

1. every required reviewer has a review that is schema-valid, bound to the current diff, `completed`,
   and written by that reviewer (its `reviewer` field matches the reviewer it is filed under);
2. no reviewer decided `CHANGES_REQUIRED`;
3. no HIGH or CRITICAL finding has verification status `required`, and none is `not-applicable`
   unless a maintainer accepted the risk (label `review-escalation-approved`, as in 6: like an
   approved escalation, the label keeps accepting such findings on later pushes until it is removed);
4. every `passed` verification names a test or rule that exists in the repository;
5. every `policy_id` exists in `guardrails.yaml` (or is `OTHER`);
6. no reviewer decided `ESCALATE`, unless a maintainer added the label `review-escalation-approved` (then re-run the failed Review job in the Actions tab; the job reads the pull request's labels when it runs. The label is not bound to a diff: while it stays on the pull request it approves every later escalation too, so remove it once the escalation it was added for is resolved. Removing it does not re-run anything; the next push re-evaluates the review).

Findings from different reviewers on the same file, line and category are merged. Unverified areas
are reported as warnings. The summary appears in the job's step summary.

## Limits (version 1)

- **The coding agent relays the reviewer's output.** It could fabricate or edit a review before
  recording it. The gate narrows this: verification evidence must exist in the repository, the
  binding is computed by the tool, and the review files are part of the pull request a human reviews.
  The next step is to run the required reviewers in CI (headless, read-only tools) so the gate
  consumes reviews the coding agent never touched.
- **Triggers are patterns.** A risky change that matches no trigger needs no review. Tune triggers
  from missed findings, and keep `implement-feature` step 2 (the agent adds reviewers the plan
  missed).
- **A reviewer finding is not proof.** The gate makes sure reviews happened and were closed with
  evidence; the evidence itself is the test that must fail on the defect.
