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
  all 8 reviewers reviewed every one (the specialists; the general reviewer came later).

So the routing worked for what it was written for (security configuration, migrations, messaging,
money, public API), and missed defects that are a matter of behaviour, not location.

## After: rules designed on the tune half

New rules, each a general category rather than a case, designed by reading the tune half only:

| Change | Reviewer |
|---|---|
| `untrusted_input` (medium): deserialization, XML parsers, outbound HTTP clients being built, file paths, process execution, SQL concatenated into a string (not a log message, an exception type or a bound query) | security |
| `resilience` (medium): retries, timeouts, `catch (`, opened streams and readers, connections | reliability |
| `spring_proxies` (medium): `@Async`, cache annotations, `@Transactional`, event listeners | spring |
| Public API also requires the security reviewer: controllers are the trust boundary | security |
| Concurrency adds executor queues, pool sizes and `BlockingQueue`; operations adds metric builders and database migrations (a deployment risk); performance adds page requests and page size | reliability, operations, performance |

| Owning reviewer required | Before | After |
|---|---:|---:|
| Tune half | 7 of 33 (21%) | 22 of 33 (67%) |
| **Held-out half** | 8 of 33 (24%) | **12 of 33 (36%)** |
| No gate catches it, held out | 2 of 14 | 5 of 14 |
| Reviews requested by the 66 defect pull requests (528 if every reviewer saw every one) | 51 | 76 |
| Clean controls sent to a reviewer | 2 of 6 | 4 of 6 |

The tune half improves far more than the held-out half: rules written from known defects carry over
only partly to new ones. The held-out defects no gate catches that are still missed are behaviour,
not API use: mass assignment, card numbers in logs, an unchecked race, an N+1 query, money as a
`double`, a cyclic package dependency. Path and pattern rules cannot see them; a reviewer that reads
the change can. That is the trade-off to measure, not hide: tighter rules raise recall and cost, and
some defects will only be caught by reviewing every change, or by a model suggesting the tier
(`review.sh plan --suggest`), which can raise it but never lower it.

`catch (` is the broadest rule: it adds 4 reviews over the 66 pull requests and routes a held-out
swallowed exception that no gate catches. A medium tier needs the same single human approval as low,
so its cost is AI review calls, not people. Two broader patterns (`Duration.of`, a metric
`.tag(`) changed no result here and were dropped: a rule earns its cost on the cases or goes.
`ReviewHarnessTest` pins every new pattern with an example line only that pattern matches, and
lines that must not match.

## A general reviewer for every production change

The rules above still left 27 of 66 defect pull requests, 19 of the 33 held out, with no AI reviewer
at all: a single human approval was all that stood in their way. The missed defects are behaviour,
so no further path or pattern rule finds them reliably. Instead, every change under `src/main/`
now requires `code-reviewer`, a general correctness reviewer (`production_code` in `guardrails.yaml`,
level low: it adds a reviewer, never a tier).

| Measure | Specialist rules | Plus general reviewer |
| --- | ---: | ---: |
| Any AI reviewer, all 66 | 39 (59%) | 66 (100%) |
| Any AI reviewer, held out | 14 of 33 (42%) | 33 of 33 (100%) |
| Any AI reviewer, held-out defects no gate catches | 7 of 14 | 14 of 14 |
| Owning specialist, held out | 12 of 33 (36%) | 12 of 33 (36%) |
| Reviews requested by the 66 pull requests | 76 | 142 (594 if all 9 reviewed every one) |
| Clean controls sent to a reviewer | 4 of 6 | 6 of 6 |

It does not change who owns a defect: routing to the right specialist stays at 36% of the held-out
cases. What it changes is that no production change reaches a human with no AI review. The cost is
one more AI review per production change, about 1.9 times the review calls on these cases, and
every clean control reviewed too. Whether the general reviewer finds these defects is a recall
question ([reviewer-recall.md](reviewer-recall.md)), not a routing one.

## Limits

- **The author has seen every case.** The baseline was read for all 66 cases before the split was
  fixed, and some rule terms (`retry` beside `timeout`) are general enough to match held-out cases
  the author knew of; the split is by hash, not chosen, but held-out results are less independent than results on
  cases written after the rules are frozen. The strongest test of a rule change is a new set of
  cases written afterwards.
- **The split is uneven where it matters:** of the 19 defects no gate catches, 5 are in the tune
  half and 14 held out.
- **Owner is one reviewer.** A defect another reviewer might also catch (an IDOR seen by the
  architecture reviewer) counts as missed; whether a reviewer actually finds the defect is the AI
  reviewer recall measurement, which needs model calls.
- **Seeded defects are small, single-purpose changes.** Real pull requests mix changes, which tends
  to raise their tier. The cost measured here does not carry over: `catch (`, `timeout` and `retry`
  match a lot of ordinary code, so on real pull requests expect more medium tiers and more AI
  reviews than 76 in 66. Measure it on a sample of merged pull requests before switching
  `review.independent.mode` to enforce.
