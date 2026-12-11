# Risk-based review orchestration

Instructions tell the coding agent to ask the right reviewers. This harness checks that it did: a
CI gate works out which reviewers a change needs and fails the pull request unless each of them
returned a valid review **of this exact change**.

```
git diff (merge base..HEAD)
  -> risk classifier        tools/review/review.sh plan     (guardrails.yaml: review.triggers)
  -> reviewer agents        security, performance, spring, reliability, architecture, test, operations, dependency, code (every src/main change)
  -> recorder               tools/review/review.sh record   (schema check, binding to the diff)
  -> aggregator and gate    tools/review/review.sh gate     (CI check "Review coverage")
  -> decision               accept | changes required | escalate to a human
  -> risk-based routing     tools/review/review.sh policy   (CI check "Risk policy": review.tiers)
  -> independent AI review  tools/review/review.sh ai-review (CI job "Independent AI review")
  -> consolidated report    tools/review/consolidated_report.py (CI job "Consolidated review report")
```

## Risk classifier

Deterministic, no model calls. Each trigger in `guardrails.yaml` names an area, a level, path globs
matched against the changed files (both names of a renamed file), and regular expressions matched
against the lines the change adds **or removes** in production code (`src/main/**`; documentation
and tests alone need no AI reviewer). Removing a line is a change too: deleting `@PreAuthorize` or an
ownership check selects authorization just as adding one does. For example, an added or removed
`@Transactional` selects persistence (spring-reviewer, reliability-reviewer), a change to
`SecurityConfig` selects authorization (security-reviewer), a `pom.xml` change selects dependencies.
How well these rules route real defects is measured, not assumed: [routing-evaluation.md](routing-evaluation.md).

### Risk tiers

Every change gets one of five tiers. Lines changed are a poor measure of risk: a one-line Kafka
offset setting outranks 3,000 lines of documentation.

| Tier | When | Route (`review.tiers`) |
|---|---|---|
| `very_low` | Every changed file is on `very_low_paths` (Markdown, images, `LICENSE`) and none is under `src/main/` (a Markdown template there is code). The large-change rule still applies | Checks only; eligible for auto-merge |
| `low` | Anything else no trigger matches, including test-only changes, an empty diff, and a file outside this project in a monorepo. **An unknown change gets a human** | 1 approval; `code-reviewer` when it touches `src/main/` |
| `medium` | A medium trigger: persistence, concurrency, public API, dependencies, operations, the delivery pipeline (`.github/workflows/` and `.github/actions/`: operations and security), untrusted input (deserialization, XML parsers, outbound HTTP, file paths, processes, SQL built from strings), resilience (retries, timeouts, exception handling, opened streams) or Spring proxies (`@Async`, caching, `@Transactional`, event listeners) | 1 approval (plus the area's AI reviewers) |
| `high` | A high trigger (authentication, authorization, messaging such as `enable-auto-commit`), more than `large_change_lines`, or a `high_risk_paths` entry | 1 approval by a maintainer; test-reviewer |
| `critical` | A critical trigger (irreversible data operations such as `DROP COLUMN`, financial calculations such as `RoundingMode`), or a change to a gate | 2 approvals, one by a maintainer; a design proposal; test-reviewer |

A **gate** is a protected path with `hook: true` (the build, the registry, CI, CODEOWNERS, the
reviewers, the skills, the instructions, `ArchitectureTest`): changing one changes the definition of
success. Paths that only need a code owner (all of `src/test/`, `.reviews/`) are reviewed but are not
critical on their own, and `critical_excludes` lists hooked paths that are ordinary work (the
reference service's tests). The registry's globs follow the edit hook's bash patterns, where `*`
crosses `/`: `src/test/java/*/ArchitectureTest.java` matches the real
`src/test/java/example/guardrails/ArchitectureTest.java`. `pom.xml` is a gate, so a dependency bump is critical too; splitting
plugin changes from version bumps by content is a planned refinement.

**In a monorepo** (this project in a subdirectory, as in the framework repository) the repository's
root plays the part a generated project's root does, so its gates are this project's gates too: a
change to the root `.github/workflows/` or `.github/actions/`, rulesets, `CODEOWNERS` or `dependabot.yml` (and, in the
framework, `scripts/`) is critical. Those files are added to the reviewed diff as paths relative to
the project (`../.github/workflows/review.yml`), so the reviewers see them and a review stops counting
when one changes. The root's CI is this project's CI too: a trigger's `repository_paths` match files outside
the project by their path from the repository root, so a change to the root `.github/workflows/` or
`.github/actions/` selects `delivery_pipeline` and needs the operations and security reviewers, as
the project's own do. Every other file outside the project is never very low (another project's Markdown
can be its agent instructions), but selects no area and no reviewer (this project's triggers describe
its own code) and does not count towards `large_change_lines`: another project's change is its own
guardrails' to review. The reviewed diff starts with a list of every file changed outside the
project, with its blob ids, so a review or a maintainer's approval stops counting when any of them
changes. A file renamed across the boundary is judged by each name on its side: the inside name
selects areas, and the outside name can be a gate. Git's warnings never enter the diff or a file
name (they go to standard error, which is kept apart).

Each matched trigger raises the tier to its level; the tier never goes down. A model may **suggest**
a tier (`--suggest TIER`): a suggestion can raise it but never lower it, and an ignored lower
suggestion is reported. `{,**/}` in a glob also matches nested projects such as
`reference/order-service`.

```sh
tools/review/review.sh plan            # against origin/main; --base REF for another branch
```

The plan prints the tier, every reason for it, the route and the reviewers:

```
Risk: HIGH (messaging)
  because messaging (high): .../application.yml adds "spring.kafka.consumer.enable-auto-commit: true"
Route: 1 human approval(s), one by a maintainer
- reliability-reviewer
- spring-reviewer
- test-reviewer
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
   unless a maintainer accepted that risk for this diff (see *Maintainer approval* below);
4. every `passed` verification names a test that **ran and passed on this commit**. Each cited test
   (`OrderApiTest#method`, `OrderApiTest.method`, a fully qualified name, or a class, which must pass
   all its tests, including `@Nested` ones; cite a nested test by its outer class) runs in its own
   Maven project, and its Surefire report is written to a fresh directory created for that run. A
   test that does not exist, does not compile, fails, errors or is skipped does not count, and
   neither does a report from an earlier run. Seeded-defect fixtures (`examples/`) are not evidence.
   In CI this takes two jobs, because the cited tests run the pull request's code: **Review
   evidence** runs them (`review.sh evidence`) and uploads only their reports and Maven logs (the
   `review-evidence` artifact); **Review coverage**, on a fresh runner, builds the gate from source
   (never from committed build output) and decides from those reports (`review.sh gate
   --evidence-dir`) without running any pull request code. All runs share a 20-minute budget
   (`REVIEW_EVIDENCE_MINUTES`), below the evidence job's 30 minutes, so a hung run is reported as
   evidence that did not hold. Run locally without `--evidence-dir`, the gate runs the tests itself;
5. every `policy_id` exists in `guardrails.yaml` (or is `OTHER`);
6. no reviewer decided `ESCALATE`, unless a maintainer approved that escalation for this diff.
7. no quality floor in `guardrails.yaml` (`quality.coverage.line`, `quality.coverage.branch`,
   `quality.mutation`, `quality.spotbugs.threshold`, `quality.spotbugs.effort`) is lower than at the
   merge base, unless a maintainer approved lowering that floor for this diff
   (`/approve-review sha256:<diff fingerprint> floor quality.coverage.branch`). `GuardrailsRegistryTest`
   keeps `pom.xml` equal to the registry, so a change that lowers a floor in both files passes every
   test; this rule holds whatever the reviews decide. A floor removed from the registry counts as
   lowered, and a floor the base did not have is new, while a base value the check cannot read
   fails closed. The rule holds only where the gate's own code comes from outside the pull request:
   in a platform-mode project, which runs the framework's harness at the pinned commit. In this
   repository and in a project that keeps its own copy of the harness, a pull request could also
   edit the check under `src/test/`; there, code-owner review of those files is the barrier.

### Maintainer approval

Resolving an escalation, or accepting the risk of a HIGH or CRITICAL finding set aside as
`not-applicable`, is a human decision about one diff. The failed Review job prints the exact line to
post as a pull request comment, for example:

```
/approve-review sha256:<diff fingerprint> escalation security-reviewer
/approve-review sha256:<diff fingerprint> finding src/main/java/a/api/OrderController.java:42 OBJECT_AUTHORIZATION
```

Add the reason below the line, then re-run the failed Review job: it reads the comments when it
runs. A comment counts only if its author has **admin or maintain** permission on the repository
(checked through the API; being an organization member or a collaborator is not enough), is not the
pull request author, is not a bot, and the comment was never edited (post a new one instead). The
approval names the diff fingerprint, so any later push makes it stale: approving one escalation never
approves the next. The summary names who approved what. The label `review-escalation-approved` is no
longer used; a pull request that relied on it fails until a maintainer posts the comment.

A sole maintainer cannot approve their own pull request this way. That is deliberate: fix the
finding, or use the repository's admin merge bypass, which GitHub records.

Re-run the failed jobs. If the evidence job succeeded, only Review coverage runs again and reads
the reports it already uploaded, so an approval takes a few minutes; if it failed, it runs again too.

Findings from different reviewers on the same file, line and category are merged. Unverified areas
are reported as warnings. The summary appears in the job's step summary.

## Risk-based routing

The `Risk policy` job (in `review.yml`, so inside the single required check) checks the tier's route
against the pull request, reading its reviews and description **when the job runs**:

1. **Approvals**: distinct approvals of the **head commit** by people with write, maintain or admin
   permission (checked through the API) who are not the pull request author or a bot. An approval of
   an earlier commit is stale. Each reviewer's latest decision counts (a comment does not revoke an
   approval); a request for changes from such a person blocks.
2. **Maintainer** (high, critical): one approver has maintain or admin permission. This stands in for
   domain and architecture review until approvers can be teams, which needs an organization.
3. **Design proposal** (critical): the description links `docs/proposals/<name>.md` (a relative or
   repository-root path, a Markdown link or a GitHub URL; the first link that holds counts), the
   file exists in the pull request's tree (a proposal merged earlier counts; a symbolic link out of
   the directory does not), and it has a heading, outside code blocks, for every section in `review.design_proposal.sections`
   (objective, scope, architecture, data, failure handling, compatibility, testing, rollback,
   rollout). The check proves a proposal exists at merge time; reviewing it before implementation
   starts is a process the check cannot see.
4. **Auto-merge** (very low): the policy asks for no approval. The author turns on GitHub's
   auto-merge when opening the pull request (`gh pr merge --auto --squash`), and GitHub merges it
   once the required check passes and the ruleset's one approval is in (the count stays at 1; see
   [Enforcing the route](#enforcing-the-route)). The tier decides whether it may merge; nothing
   here holds a write token. Turned on for a higher tier, auto-merge simply waits for the approvals
   that tier needs.

`review.policy_mode` is `advisory` or `enforce`. In advisory mode the job reports what is missing and
passes: that is how a team starts (measure, then enforce), and how this repository runs, since a sole
maintainer cannot approve their own pull requests. In enforce mode it fails until the route is
satisfied; a submitted or dismissed review runs the checks again (`pull_request_review` in
`ci.yml`), so an approval turns it green and a later request for changes turns it red. In either mode, a failed API read (the reviews, the description, or a
reviewer's permission, other than "not a collaborator") fails the job rather than guessing; re-run
it.

```sh
RISK_REVIEWS=reviews.jsonl RISK_PR_BODY=body.md REVIEW_PR_AUTHOR=someone tools/review/review.sh policy
```

### Enforcing the route

Advisory mode is safe as it stands. Enforce mode is meant for a project that calls the platform
workflows (`--platform`, documented in the framework repository), where both earlier gaps are
closed:

- **The pull request does not grade itself.** The job checks out the base commit and the pull
  request side by side. The harness is the framework's at the pinned commit, the tiers and
  `policy_mode` are the base commit's `guardrails.yaml`, and the pull request's project is only data
  (its diff, and the design proposal it links). A pull request that edits `guardrails.yaml` is judged
  by the old rules. In this repository the harness is the base commit's too; a base commit from
  before this check judged the pull request's own tree once, while the change was merged.
- **A green result does not go stale.** `ci.yml` runs on `pull_request_review` (submitted,
  dismissed), and the gate refuses a skipped review on that event as on a pull request.
  `PlatformCallerTest` requires these triggers. The cost: every submitted review re-runs the whole
  CI, including the independent AI review when it has a key, and that includes a comment-only
  review, a bot's review, and a review by anyone who may comment on the repository. An approval's
  or a comment's run does not cancel the run in progress: it waits, and a newer review replaces it
  while it waits, so a burst of reviews costs at most one more run per pull request at a time. A
  push, a dismissed approval and a request for changes from an owner, member or collaborator cancel
  it, so a run that read the earlier reviews cannot turn the gate green (and auto-merge cannot merge
  on it); anyone else's request for changes does not count toward the route, so it waits.
  If a push and a review arrive together, the gate can show cancelled for the newest commit; it
  fails closed, and re-running the checks clears it.

With enforce on, the tier decides what a pull request needs on top of the ruleset; it does not
replace the ruleset's approval count. Keep the code-owner ruleset at
`required_approving_review_count: 1` with `require_code_owner_review: true`. GitHub enforces
code-owner review only while the count is at least 1: in a test on a platform-mode project (December 2026), a
pull request that changed a code-owned path showed review required at count 1, no review required at
count 0, and review required again at count 1. At count 0, a change to the gates, CI or the policy
would merge without an owner. The cost: every pull request, very low included, needs one approval
before auto-merge or the merge queue can take it, so a very-low pull request merges on green checks
only once someone other than its author has approved it. A project without platform mode keeps the
earlier gap (its harness and registry come from the pull request), so keep advisory mode there.

**Merge queue.** `ci.yml` also runs on `merge_group`, so the gate reports on the queue's commit:
each pull request is tested on top of `main` and the pull requests ahead of it before it lands. The
review jobs do not run there (no review event to judge); the route was enforced on the pull request
itself, at its head commit. A request for changes after a pull request joined the queue fails its
own check, but whether that removes it from the queue is GitHub's behaviour and is not verified: the
test needs a reviewer other than the author. Until it is, treat the window between queueing and
merging as open. Put the `merge_queue` rule in a ruleset of its own, not in the one that requires
the gate: with the queue in a ruleset nobody may bypass, a sole maintainer cannot merge a code-owned
change at all (the queue waits for the code-owner approval they cannot give themselves, and an admin
merge is refused with "Changes must be made through the merge queue"). Give the queue ruleset an
admin bypass for pull requests if the team has a single maintainer, and leave the gate's ruleset with
no bypass: a bypass lifts only the ruleset that lists it, so an admin merge still needs a green gate
on an up-to-date branch and skips only the queue's second run. Keep "Engineering Guardrails Gate" as
the required check, and set `check_response_timeout_minutes` above
the longest `timeout-minutes` of a job the gate waits for (the framework's jobs allow from 30 to 60
minutes, so a value above 60 covers them all). A slower run drops the pull request from the queue. Each queue entry runs the whole CI again.

## Independent AI review

The reviews in `.reviews/` are relayed by the coding agent. The `Independent AI review` job runs
the same reviewers in CI, where the coding agent cannot reach them:

1. The job checks out the **base commit** and the pull request side by side. It builds the harness
   from the base and reads the reviewers (`.claude/agents/`), the registry, `AGENTS.md`,
   `docs/policy.md` and the result schema from it. A pull request cannot change what reviews it,
   and no pull request code runs in the job that holds the key.
2. The risk plan picks the reviewers. Each one gets a single request: its instructions, the policy,
   the schema, the tier and why it was selected, the diff, and the changed files' content (within
   `max_input_chars`; anything left out is named, and the reviewer must list it as unverified).
3. The model gets **no tools**. The pull request appears inside tags with a random token, as data:
   text in it that reads like an instruction is reported as a `PROMPT_INJECTION` finding.
4. The answer must be a review valid against `review-result.schema.json`, written by that reviewer.
   An invalid answer is sent back once with the errors; a second invalid answer, a refusal, a
   truncated answer or an API error is reported as a failed reviewer, never as an approval. The
   pipeline adds the binding (commit, base, diff fingerprint); a binding in the answer is discarded.
5. Each review and `ai-review.json` (tier, route, outcome per reviewer, what would block) go to the
   `review-report-ai` artifact. In every report, text from the change or the model (plan reasons,
   findings, error details) renders as inline code, so it cannot pose as a link, an image or a
   verdict. A failure message never contains the key: it is removed, and a key the HTTP client
   rejects is reported without its value.

In enforce mode the job fails when a reviewer did not run, a review is incomplete, a reviewer did
not approve, or a HIGH or CRITICAL finding is not verified. In advisory mode it never fails: a
broken setting, an API outage or a build failure (a Maven Central outage) is reported as "did not
run" and the job passes. The harness exits 3 when the review blocks, so the workflow never mistakes a
block for a crash; for a crash (build, git, runner), the workflow passes only when the base registry
says `advisory` or `off` in the form it reads, and otherwise blocks. The harness is built in a step
of its own (8 minutes), so a slow build cannot use up the review's time. The job holds the key, so the
repository validator pins its exact text by digest (`AI_REVIEW_JOB_SHA256` in
`scripts/validate-configurations.py`): any edit fails until a maintainer reviews it and records the
new digest. All reviewers share one deadline (`AI_REVIEW_MINUTES`, 20 at most), below the
Review step's own 22-minute limit so the report is written before the runner stops the step; a reviewer still waiting when it passes is reported as not run, and the report is always
written. An independent reviewer can block a
change, **never approve one**: its approval waives no other check, and humans still approve per the
tier's route.

### Any model

`review.independent` in `guardrails.yaml`, per project:

```yaml
independent:
  mode: advisory            # off | advisory | enforce
  provider: anthropic       # anthropic | openai | gemini | command
  model: claude-opus-5-5
  api_key_env: AI_REVIEW_API_KEY
  base_url: ""              # e.g. an OpenAI-compatible server: Azure OpenAI, Mistral, Ollama, vLLM
  reviewers:                # optional, per reviewer
    security-reviewer: {provider: openai, model: gpt-5, api_key_env: OPENAI_API_KEY}
```

- `openai` speaks Chat Completions, so `base_url` reaches any compatible server. `base_url` must be
  https (or localhost).
- `command` runs a program you name (`command: [my-llm, --json]`). It reads
  `{model, system, messages}` as JSON on stdin and prints the answer, for any vendor or gateway the
  built-in providers do not cover.
- Repository variables `AI_REVIEW_PROVIDER`, `AI_REVIEW_MODEL` and `AI_REVIEW_BASE_URL` override
  the project's settings without a code change. Change the model along with the provider.
- `api_key_env` must name a variable ending in `_KEY` (never `GITHUB_TOKEN`). A reviewer that switches
  provider inherits no `base_url`, key or command from the default and must name its own
  `api_key_env`, so one vendor's key never goes to another vendor.
- In CI, only `AI_REVIEW_API_KEY` reaches the job. A reviewer with its own `api_key_env` needs that
  secret added to `review.yml` (`workflow_call.secrets` and the Review step's `env`) and to the
  `secrets:` block in `ci.yml`; validator rule 11 allows it nowhere else.

Set it up: add the `AI_REVIEW_API_KEY` repository secret (Settings, Secrets and variables, Actions);
for another provider, set the variables or edit `guardrails.yaml`. Without a key, the reviewers are
reported as not run, which blocks only in enforce mode. The key is only as safe as write access to the repository: for a pull request from a branch in
this repository, GitHub runs the workflow files from that branch, so someone who can push could edit
`review.yml` in a pull request and read the key in its run (the validator and code owners catch the
edit before merge, not before the run). Give write access accordingly, or keep the secret in a GitHub
environment that requires a reviewer's approval. Pull requests from forks get no secrets, and
Dependabot pull requests get only Dependabot secrets (add `AI_REVIEW_API_KEY` there too). Before
switching to enforce, decide how those pull requests merge: a maintainer pushes the branch, or the
repository stays advisory for them.

```sh
AI_REVIEW_API_KEY=... tools/review/review.sh ai-review --out target/ai-review   # locally
```

Each review is one request per reviewer per push, with the diff and changed files as input. Large
pull requests cost more; `max_input_chars` (default 300,000 characters) refuses a diff above it
rather than truncating it.

## The tier on the pull request

The `Risk tier` job (in `review.yml`) puts the tier where reviewers look: a `risk:<tier>` label
(`risk:very-low` to `risk:critical`, one at a time) and one comment with the route, the AI reviewers,
the reasons and the commit it describes, updated on every push. Filter the pull request list by label
to see what needs a maintainer.

It is the only job that can write to the pull request (`pull-requests: write`), so it runs no pull
request code: it checks out the base commit and the pull request side by side, the base commit's
harness and `guardrails.yaml` classify the pull request's project as data (`review.sh pr-status
--project`), as the independent AI review does, and the base commit's `tools/review/risk-label.sh`
applies the result. A pull request therefore cannot choose its own label by editing the registry,
the classifier or the script. The reasons quote the pull request's paths and lines, so each is one
inline code span with control, format and private-use characters removed, cut at 200 characters:
nothing in it renders (no mention, link, image or HTML).

Only the five `risk:` tier labels are touched; a team's own `risk:...` labels are left alone. The
script labels only the pull request's current head (a re-run of an older run changes nothing),
adds the new label before removing the old one, keeps a single comment, and when classifying fails
removes the stale label and says the tier is unavailable, so an old, lower tier never stays on the
pull request. If adding the new label fails, the old one stays. Its summary says what it did, or why it did not (a fork's read-only token, an API
error, an older base commit). If the job fails before labelling (the pull request cannot be read),
the previous label stays; the comment names the commit it describes.

The validator (rule 13) keeps it this way: only a job running `review.sh pr-status` from the base
commit may hold the permission, with no cache, no token left in a checkout, no other write
permission and no model key; every `permissions:` block must be plain `scope: read|write|none`
lines, and every workflow line a plain `key: value` or `- item` (no tag, anchor, alias, flow
mapping or one-line job that could hide a grant from the line checks), and `WorkflowPermissionsTest`
reads every workflow with a real YAML parser and fails the build if its jobs or permissions differ
from what the line checks see; and the job is pinned by digest (`RISK_TIER_JOB_SHA256`), so any edit to it needs a reviewed
update, as for the independent AI review.

It explains and never decides, so it never fails the required check. Measured on GitHub (December
2026): inside a reusable workflow, a failing job with `continue-on-error: true` leaves the caller's
result at success, and so does a step that hits its own `timeout-minutes` under `continue-on-error`;
but a job that hits the job's limit is cancelled, and the caller sees `cancelled`. So every step has
its own limit and continues on error, the limits add up to less than the job's, and the validator
checks all three. The Risk policy and Review coverage jobs still judge the change. It costs one more build
of the harness per push (no Maven cache, as in every job that judges a pull request). The label is
advisory metadata: anyone with triage access can change it, and no check reads it.

## Consolidated review report

The `Consolidated review report` job (in `ci.yml`) writes one page per pull request:

- the checks and their results;
- the tier, its reasons and its route;
- each independent reviewer's decision;
- the Independent AI review, Risk policy and Review coverage reports.

It ends with the next step, as in the architecture: fix failing checks first, then, by tier:
- policy-based auto-merge (very low);
- code owner review (low, medium);
- domain and architecture review (high, critical: a maintainer, and a design proposal when critical).

It explains and never decides: the Engineering Guardrails Gate decides. Its script comes from the
base commit, it downloads each review job's report by its exact name (never a pattern another
upload could match), and an error in it is shown on the page rather than failing the build.

## From another repository

Another repository can run these jobs without a copy of the harness: it calls `review.yml` from this
repository at a pinned commit, and the harness comes from that commit, not from the caller
([platform-workflows.md](platform-workflows.md)). Its project supplies the policy, the reviews and the
tests; `review.sh` runs against it with `GUARDRAILS_PROJECT`.

## Limits (version 1)

- **The coding agent relays the reviews the gate counts.** It could fabricate or edit a review before
  recording it, for example citing a passing test that does not prove the fix. The gate narrows
  this: cited tests must run and pass on the commit, the binding is computed by the tool, the summary
  lists each cited test, and `.reviews/` is code-owned, so a changed review needs a code owner. The
  independent AI review runs the same reviewers where the agent cannot reach them; while it is
  advisory, it is a cross-check rather than the gate's input.
- **An independent reviewer sees the diff and the changed files only.** It has no tools, so it cannot
  follow call paths into unchanged files or run tests. It must list what it could not check, and
  the cited-test evidence above still applies to the relayed reviews.
- **Triggers are patterns.** A risky change that matches no trigger needs no review. Tune triggers
  from missed findings, and keep `implement-feature` step 2 (the agent adds reviewers the plan
  missed).
- **An approval comment comes from the maintainer's account.** An agent that can post comments with
  another maintainer's credentials could post one too; posting approvals is a human action, and
  agents must not do it (AGENTS.md: never bypass a gate).
- **A test result is only as honest as the code under test.** A cited test executes the change's
  production code, which could forge any report in the evidence job's artifact, so a passing cited
  test does not replace a code owner's review of the fix for a HIGH or CRITICAL finding. The code
  under test does not reach the gate itself: the gate runs in another job on a fresh runner, builds
  from code-owned sources with no cache (jobs that run pull request code can write the Maven
  cache), reads only the report files the cited tests name (regular files up to 10 MB, one plain
  line of any failure text), and runs no pull request code. The validator keeps it that way.
- **Evidence is a test.** A static-analysis rule is evidence when a test enforces it (ArchUnit rules
  are tests: `ArchitectureTest#RULE_NAME`); PMD and SpotBugs rules are not run by the gate.
- **A reviewer finding is not proof.** The gate makes sure reviews happened and were closed with
  evidence; the evidence itself is the test that must fail on the defect.
