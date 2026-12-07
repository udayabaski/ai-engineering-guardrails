# Routing evaluation

Risk-based review only saves reviewer time if risky changes actually reach a reviewer. This
evaluation opens every seeded defect ([examples/defects](../examples/defects/README.md), 46 starter
and 20 order-service cases) as a pull request and asks the risk classifier
([review-orchestration.md](review-orchestration.md#risk-classifier)) how it would route it.
Results: [examples/defects/ROUTING.md](../examples/defects/ROUTING.md).

```sh
tools/review/review.sh route-eval            # print the results
tools/review/review.sh route-eval --write    # record them (routing.json, ROUTING.md)
tools/review/review.sh route-eval --check    # exit 1 if the recorded results are stale
```

`RoutingEvaluationTest` runs the check in `./mvnw verify`, so changing a classifier rule in
`guardrails.yaml`, or a case, without recording the new results fails the build, the same way
`detect_defects.py --check` keeps the detection results honest.

## Method

- **The pull request** for a case is the project's source plus the case's files: the defect variant
  is the case's `src/`, the fix variant its `fix/src/` plus the same test, a clean control its
  `src/`. The diff comes from `git diff --no-index`, so removed lines (a deleted check) are seen as
  removed. Order-service cases are classified as a project generated from this template would
  classify them: with this project's `guardrails.yaml`, paths relative to the service.
- **Routed to owner:** the reviewer `case.json` names as the owner of the defect is among the
  reviewers the classifier requires. **Any AI reviewer:** at least one is required.
- **No gate catches it:** no deterministic layer (compile, PMD, SpotBugs, ArchUnit, repository
  tests, Gitleaks) identified the defect in the recorded detection results, using the same on-target
  rule as `detect_defects.py`. For these cases routing is the remaining defence before a human.
- **Split:** each case is in the `tune` or `holdout` half by a hash of its suite and name. Rule
  changes may be designed from tune cases only; the held-out half measures whether they generalize.
- **Defect or fix:** if the fixed version of a change gets the same tier as the defective one, the
  route is following the file, not the defect.

## Baseline (before any rule change)

With the classifier as it shipped in step 1 (risk tiers):

- The owning reviewer is required for **15 of 66** defects (23%); **40 of 66** are classified low
  with no AI reviewer at all.
- Of the **19 defects no gate catches**, only **3** reach their owner, and **11** are low with no
  reviewer: SSRF, mass assignment of an admin flag, card numbers in logs, a retry storm, an
  unchecked race, a swallowed exception, an N+1 query among them. The tier's single human approval
  is all that stands in their way.
- The fixed version gets the same tier as the defect in **48 of 66** cases. The classifier routes by
  path and by a few line patterns (annotations, API names); most of these defects are ordinary code
  in ordinary service files, which it cannot tell apart from their fixes.
- Where it does route, it is cheap: the 66 defect pull requests ask for 51 reviews, against 528 if
  all 8 reviewers reviewed every one.

So the routing works for what it was written for (security configuration, migrations, messaging,
money, public API), and misses defects that are a matter of behaviour, not location. That is the
trade-off to measure, not hide: tightening the rules raises recall and cost, and some defects may
only ever be caught by a reviewer that reads every change.

## Limits

- **The author has seen every case.** The baseline was read for all 66 cases before the split was
  fixed; the split is by hash, not chosen, but held-out results are less independent than results on
  cases written after the rules are frozen. The strongest test of a rule change is a new set of
  cases written afterwards.
- **The split is uneven where it matters:** of the 19 defects no gate catches, 5 are in the tune
  half and 14 held out.
- **Owner is one reviewer.** A defect another reviewer might also catch (an IDOR seen by the
  architecture reviewer) counts as missed; whether a reviewer actually finds the defect is the AI
  reviewer recall measurement, which needs model calls.
- **Seeded defects are small, single-purpose changes.** Real pull requests mix changes, which tends
  to raise their tier.
