#!/usr/bin/env bash
# Risk-based review harness (docs/review-orchestration.md).
#   tools/review/review.sh plan   [--base REF] [--suggest TIER]   risk tier, route and reviewers
#   tools/review/review.sh record --reviewer NAME [--base REF] < result.json
#   tools/review/review.sh evidence --out DIR [--base REF]       run the cited tests (CI: a job of its own)
#   tools/review/review.sh gate   [--evidence-dir DIR] [--base REF]  the CI check
#   tools/review/review.sh policy [--base REF] [--suggest TIER] [--project DIR]
#                                     the tier's route vs the PR's approvals; with --project, the
#                                     route of this (the base's) registry for that pull request
#   tools/review/review.sh build                                  build the harness only (CI: own step)
#   tools/review/review.sh route-eval [--write | --check]          seeded defects through the classifier
#                                     (docs/routing-evaluation.md; framework repository only)
#   tools/review/review.sh recall [--run] [--case NAME]... [--no-gate-only] [--jobs N] [--out DIR]
#                                     the owning AI reviewer on each seeded defect and its fix; without
#                                     --run only an estimate, nothing sent. --run spends money and needs a
#                                     person's approval; refused in CI (docs/reviewer-recall.md)
#   tools/review/review.sh pr-status --out DIR [--project DIR] [--base REF]
#                                     the tier as a label (risk:high) and a comment for the pull
#                                     request; with --project, classified by this (the base's) harness
#   tools/review/review.sh ai-review --out DIR [--project DIR] [--base REF]
#                                     independent AI review (review.independent); with --project, the
#                                     pull request's project, reviewed by this (the base's) harness
# Run from the project directory. REF defaults to origin/main.
#
# GUARDRAILS_PROJECT=DIR runs the harness against the project in DIR instead of its own: the platform
# workflows check out the harness from the framework at the commit the caller pins, and the project
# from the caller's repository. The harness is built here; every file it reads (guardrails.yaml, the
# reviewer agents, .reviews/, the tests it runs as evidence) and git then come from DIR.
set -euo pipefail
if [[ -n "${GUARDRAILS_PROJECT:-}" ]]; then
  project=$(cd "$GUARDRAILS_PROJECT" && pwd -P) || { echo "review: GUARDRAILS_PROJECT=$GUARDRAILS_PROJECT is not a directory" >&2; exit 2; }
fi
cd "$(dirname "$0")/../.."
harness=$(pwd -P)
cp_file=target/review-classpath.txt
# Build output is never trusted: a pull request could commit a ReviewCli.class or a classpath file
# under target/ (it is only gitignored). Refuse tracked build output, and build the gate from source.
if [[ -n "$(git ls-files -- target)" ]]; then
  echo "review: files under target/ are committed; remove them (git rm -r --cached target)" >&2
  exit 2
fi
if [[ "${1:-plan}" == gate || "${1:-plan}" == policy || "${1:-plan}" == build || "${1:-plan}" == route-eval || "${1:-plan}" == recall ]]; then
  rm -rf target/test-classes "$cp_file"
fi
# A fresh checkout has no target/ yet: find fails, which must not end the script (set -e, pipefail).
cli=$(find target/test-classes -name ReviewCli.class 2>/dev/null | head -1 || true)
if [[ -z "$cli" || ! -f $cp_file ]]; then
  # CI runs this without a Maven cache; a failed download of Maven itself is retried.
  tools/fetch-maven.sh
  ./mvnw -B -q test-compile dependency:build-classpath -Dmdep.outputFile="$cp_file" -Dmdep.includeScope=test >&2
  cli=$(find target/test-classes -name ReviewCli.class | head -1)
fi
if [[ "${1:-}" == build ]]; then
  exit 0
fi
main=${cli#target/test-classes/}
main=${main%.class}
# Never target/classes: it is built from the pull request's src/main, which no code owner covers, and
# code on this classpath (a META-INF/services provider, a shadowed class) would run inside the gate.
# The harness lives in src/test and needs only code-owned test classes and the declared dependencies.
classpath="$(cat "$cp_file"):$harness/target/test-classes"
if [[ -n "${project:-}" ]]; then
  cd "$project"
fi
exec java -cp "$classpath" "${main//\//.}" "$@"
