# Platform workflows

A project can take its guardrails from this repository instead of copying them. Its `ci.yml` calls
the workflows below at one pinned commit, and keeps only what belongs to the project: its code, its
policy (`guardrails.yaml`, the reviewer agents) and its reviews. A pull request in that project cannot
change the gates that judge it, and upgrading the guardrails is a reviewed change of one commit SHA.

The same files run this repository's own CI (`.github/workflows/ci.yml`), on `java-spring-boot/`. Every
pull request here therefore exercises exactly what callers use.

## The workflows

| Workflow | What it runs | Inputs |
|---|---|---|
| `quality.yml` | `./mvnw verify`: Enforcer, Error Prone and NullAway, tests, ArchUnit, Spotless, PMD, SpotBugs, the JaCoCo floor, the SBOM | `project-path`, `java-version` |
| `security.yml` | Gitleaks on the whole history; Trivy on the SBOM | `project-path`, `java-version` |
| `codeql.yml` | CodeQL (`security-extended`) | `project-path`, `java-version` |
| `review.yml` | Review evidence, Review coverage, Risk policy, Risk tier, Independent AI review ([review-orchestration.md](review-orchestration.md)) | `project-path`; secret `AI_REVIEW_API_KEY` (optional) |
| `report.yml` | The consolidated review report | `results` (the caller's `toJSON(needs)`) |

`project-path` is the project's directory in the calling repository: `.` for a repository that is one
project. It defaults to `java-spring-boot` (this repository's layout). `java-version` defaults to 25.
The review jobs always run on Java 25, the harness's own version; a project on Java 21 builds with it
at release 21 (its Enforcer rule accepts any JDK from its own version up). So the tests cited as
review evidence run on JDK 25 even when Quality runs them on the project's JDK: both must pass, but
a test that depends on the runtime version can pass in one and fail in the other.

Call each workflow once per run: artifact names (`quality-reports`, `review-evidence`,
`review-report-*`) are fixed, so two projects in one run would overwrite each other's.

## Generating a project that calls them

```sh
git fetch origin main
scripts/new-java-project.sh --group com.acme --artifact order-service --profile enterprise \
  --platform "$(git rev-parse origin/main)" --owner @acme/platform
```

`--platform SHA` writes `ci.yml` and `scheduled-scans.yml` from the templates in
`scripts/platform/` at that commit, filled by that commit's `scripts/platform/fill.sh` (the
script `PlatformCallerTest` uses too), every call pinned to it (with the commit's tag as a comment when
it has one), and copies the project itself from the same commit, so its policy (`guardrails.yaml`,
the reviewer agents, the review schema) matches the harness that reads it. The project keeps no copy
of `quality.yml`, `security.yml`, `codeql.yml` or `review.yml`.

The generator refuses a SHA that is not a full commit SHA, that predates platform mode, or that is
not on `origin/main` (and `origin` must be this repository on GitHub): GitHub resolves a SHA anywhere in this repository's fork network, so an
unmerged commit may be code nobody here reviewed. (`--allow-unreleased-platform` lifts that last
check for this repository's own CI, which tests a pull request's commit.) No release has been
tagged since platform mode landed, so pin a commit on `main` for now; once one is, pin the tag's
commit. Standard and enterprise profiles only: the platform's security scan includes Trivy, which
the essential profile leaves out. CI generates and verifies a platform-mode project on every pull
request (standard on Java 25, enterprise on Java 21).

In the project, `PlatformCallerTest` reads its workflows as GitHub does (parsed YAML) and fails the
build when the gate does not need every job or does not run the one gate script, when a call is
missing, disabled, at a branch, tag or short SHA, or at a second commit, when a call is granted
more or other permissions than below, or gets secrets other than the AI review key, and when a
scheduled scan has no cron of its own. In the framework, the same test runs on the templates. These
checks catch mistakes; they cannot stop a pull request that edits `ci.yml` on purpose, because GitHub
runs the pull request's own copy. Code-owner review of `.github/` and the ruleset do that (see
Limits).

### Upgrading the pin

Move every `uses:` line in `ci.yml` and `scheduled-scans.yml` to the new commit in one pull request,
together with the rest of `ci.yml` as the new commit's template has it (`scripts/platform/ci.yml`:
its triggers, concurrency and gate; `PlatformCallerTest` checks them). The pin and `ci.yml` move,
and roll back, together, and bring along what the new commit expects from the project, since the workflows and harness read
it from the project: diff `java-spring-boot/` between the old and the new commit and apply the
changes to `guardrails.yaml`, `docs/*.schema.json`, `.claude/agents/`, `tools/` (`fetch-maven.sh`,
`review/`), `.mvn/`, `mvnw`, `.trivyignore.yaml`, `pom.xml` and the tests under `src/test/` that
the diff touches. Then record the new commit in `.github/workflows/platform-commit` (the generator
writes it: the commit the project files came from), run `./mvnw verify` and let the project's own
gates judge the pull request.
Before merging, check that the new commit is on `main`
(`gh api repos/udayabaski/ai-engineering-guardrails/compare/main...SHA` reports `behind` or
`identical`). A Dependabot pull request that moves only the pins is the start of such an upgrade,
not the whole of it: `PlatformCallerTest` fails it, because the pin no longer equals the recorded
source commit, until the project files and `platform-commit` follow. The check catches an upgrade
left half done; it cannot tell whether the files were really brought along, which is the reviewers'
part.

## Calling them

Pin every call to the same full commit SHA of this repository, never a branch or tag: a branch moves
under you, and a tag can be moved. Pin a commit on `main` (a tagged release, once there is one, with the tag
as a comment: `@SHA # v1.2.0`). Such commits stay reachable, and Dependabot (`package-ecosystem: github-actions`)
can propose the next release as a pull request, which the project's own gates then judge. A commit
that is later force-pushed away and garbage-collected blocks every pull request until the pin moves.

```yaml
name: CI
on:
  push:
    branches: [main]
  pull_request:
permissions:
  contents: read
jobs:
  quality:
    name: Quality
    uses: OWNER/ai-engineering-guardrails/.github/workflows/quality.yml@SHA
    with:
      project-path: .
  security:
    name: Security
    uses: OWNER/ai-engineering-guardrails/.github/workflows/security.yml@SHA
    permissions:
      contents: read
      security-events: write
      actions: read
    with:
      project-path: .
  codeql:
    name: CodeQL
    uses: OWNER/ai-engineering-guardrails/.github/workflows/codeql.yml@SHA
    permissions:
      contents: read
      security-events: write
      actions: read
    with:
      project-path: .
  review:
    name: Review
    uses: OWNER/ai-engineering-guardrails/.github/workflows/review.yml@SHA
    permissions:
      contents: read
      pull-requests: write  # only the Risk tier job takes it, to label and comment
    with:
      project-path: .
    secrets:
      AI_REVIEW_API_KEY: ${{ secrets.AI_REVIEW_API_KEY }}
  report:
    name: Consolidated review report
    if: always()
    needs: [quality, security, codeql, review]
    uses: OWNER/ai-engineering-guardrails/.github/workflows/report.yml@SHA
    with:
      results: ${{ toJSON(needs) }}
  gate:
    name: Engineering Guardrails Gate  # the one required status check
    if: always()
    needs: [quality, security, codeql, review, report]
    runs-on: ubuntu-latest
    timeout-minutes: 5
    steps:
      - name: Require every guardrail
        env:
          RESULTS: ${{ toJSON(needs) }}
          EVENT: ${{ github.event_name }}
        run: |
          echo "$RESULTS" | jq -e --arg event "$EVENT" '
            to_entries | length > 0 and all(.[]; .value.result == "success"
              or (.key == "review" and $event != "pull_request" and .value.result == "skipped"))'
```

The scans' own schedules (Trivy daily, for newly published CVEs; CodeQL weekly) run only in this
repository. A caller that wants them adds its own scheduled workflow:

```yaml
name: Scheduled scans
on:
  schedule:
    - cron: '17 4 * * *'
permissions:
  contents: read
jobs:
  security:
    uses: OWNER/ai-engineering-guardrails/.github/workflows/security.yml@SHA
    permissions:
      contents: read
      security-events: write
      actions: read
    with:
      project-path: .
```

## What comes from where

| | Called from this repository | Called from another repository |
|---|---|---|
| Review harness (Review coverage, Risk policy, evidence) | the pull request's `java-spring-boot/`, which is code-owned and critical | this repository at the pinned SHA |
| Review harness and `risk-label.sh` (Risk tier, AI review) | the base commit's `java-spring-boot/` | this repository at the pinned SHA |
| Consolidated report script | the base commit | this repository at the pinned SHA |
| Policy: `guardrails.yaml`, `docs/review-result.schema.json`, `.claude/agents/` | the project (pull request or base commit, as today) | the project, the same way |
| Reviews (`.reviews/`), the tests run as evidence | the pull request | the pull request |
| `mvnw`, `tools/fetch-maven.sh`, `.trivyignore.yaml` | the project | the project |

Whether the caller is this repository is decided by its literal name
(`github.repository == 'udayabaski/ai-engineering-guardrails'`), which no other repository can match.
Called from anywhere else, a job checks out that repository at `job.workflow_sha`, the commit of the
workflow file being run, and only if `job.workflow_repository` names it too; otherwise it checks out a
ref that does not exist and fails. So if GitHub ever reported these contexts differently, the check
would fail rather than run the caller's own copy of the harness. The configuration check
(`scripts/validate-configurations.py`) accepts that checkout in this one form only, and pins the jobs
that run the harness by content. A fork of this repository that wants to serve its own callers changes
the name in the workflows, in `FRAMEWORK_REPOSITORY`, in the generator and in `PlatformCaller`.
Until it does, the fork's own CI fails closed (the review jobs ask for the ref
`unexpected-job-workflow`), and so would this repository's after a rename or transfer. The harness is built in its own checkout and runs against the project with
`GUARDRAILS_PROJECT` (`tools/review/review.sh`).

## What the calling project needs

- A Maven project with `mvnw` and `.mvn/wrapper/`, `tools/fetch-maven.sh` and `.trivyignore.yaml`,
  whose `./mvnw generate-resources` writes a CycloneDX SBOM to
  `target/classes/META-INF/sbom/application.cdx.json` (the Trivy scan reads it).
- `guardrails.yaml`, `docs/review-result.schema.json` and the reviewer agents in `.claude/agents/`.
- Code owners for everything the gates read from the project, since a pull request could otherwise
  loosen the gate that judges it: `.github/`, `guardrails.yaml`, `docs/*.schema.json`, `.claude/`
  (and any other agent directories), `.trivyignore*`, `.gitleaksignore`, `mvnw*`, `.mvn/` and
  `tools/`. A generated project's `.github/CODEOWNERS` covers these and is the template.
- A ruleset requiring the `Engineering Guardrails Gate` check and code-owner review.
- A private calling repository grants `actions: read` to the CodeQL and security calls (as above);
  the framework repository must be public, or the harness checkout fails.

## Limits

- **The caller's `ci.yml` is still the project's.** A pull request could edit it to stop calling the
  workflows, so it is protected the way this repository protects its own: code owners on `.github/`
  and the one required check. Enforcing a workflow that pull requests cannot edit at all needs
  rulesets' "Require workflows to pass before merging", which GitHub documents for organization
  rulesets on GitHub Enterprise.
- **The pinned SHA is trusted as a whole.** Review the diff between the old and the new SHA before
  merging the update, and check that the new SHA is on `main`: GitHub resolves a SHA anywhere in the
  fork network, so a pin to an unmerged fork commit would run code nobody here reviewed.
- **A newer policy needs a harness that knows it.** The harness reads the project's
  `guardrails.yaml` from the project and checks it against its own copy of the registry schema, so
  a key it does not know (for example a trigger's `repository_paths`, at a pin from before it)
  stops the review instead of being ignored: move the pin to a commit that has it.
- **`job.workflow_repository` and `job.workflow_sha` are relied on as documented.** If GitHub leaves
  either empty or reports another repository, the harness checkout fails and the check with it; it
  never runs an unpinned harness or the caller's own.
- **Cost.** Called from another repository, each review job builds the harness (this repository's
  `java-spring-boot` test sources) as well, four of them without a Maven cache.
