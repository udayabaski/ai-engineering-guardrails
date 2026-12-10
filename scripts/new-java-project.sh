#!/usr/bin/env bash
# Create a new Java / Spring Boot project from the java-spring-boot blueprint.
#
# Copies the blueprint, renames the Maven coordinates and Java package, sets the code owners,
# removes what only this framework repository needs (examples/, scripts/, reference/, benchmarks/), writes a
# project README and initializes git. The project builds with all guardrails in place; replace the
# sample price endpoint with your own code.
#
# Usage:
#   scripts/new-java-project.sh --group com.acme --artifact order-service [options]
#
# Options:
#   --group ID        Maven groupId, e.g. com.acme                                  (required)
#   --artifact ID     Maven artifactId and project name, e.g. order-service          (required)
#   --package NAME    Java base package (default: <group>.<artifact without dashes>)
#   --owner HANDLE    CODEOWNERS owner, e.g. @acme/platform-leads (default: placeholder)
#   --dir PATH        Where to create the project (default: ../<artifact> next to this repository)
#   --profile NAME    essential, standard or enterprise (default: standard); see docs/adoption.md
#                       essential   Spotless, SpotBugs, PMD, JUnit + JaCoCo, Gitleaks, hooks, instructions
#                       standard    + Error Prone, NullAway, ArchUnit, reviewer agents, Trivy, CodeQL
#                       enterprise  + mutation testing, review orchestration (required reviews bound to the diff)
#   --java VERSION    21 or 25 (default: 25); both are tested in CI with Spring Boot 4.2
#   --platform SHA    Thin CI: call this repository's workflows at commit SHA (a full commit SHA,
#                       ideally a tagged release on main) instead of copying them, and copy the
#                       project from that same commit (java-spring-boot/docs/platform-workflows.md).
#                       Standard and enterprise profiles only.
#   --verify          Run ./mvnw -B clean verify in the new project when done
#   --no-git          Do not run git init
#   -h, --help        Show this help
set -euo pipefail

die() { echo "error: $*" >&2; exit 1; }
usage() { sed -n '2,/^set -euo/p' "$0" | sed -e '$d' -e 's/^# \{0,1\}//'; exit "${1:-0}"; }

repo_root=$(cd "$(dirname "$0")/.." && pwd)
blueprint="$repo_root/java-spring-boot"
old_group="example.guardrails"
old_package="example.guardrails"
old_artifact="spring-boot-ai-guardrails"
old_owner="@udayabaski"
# The repository that serves the platform workflows (FRAMEWORK_REPOSITORY in
# scripts/validate-configurations.py); a fork that serves its own callers changes both.
framework="udayabaski/ai-engineering-guardrails"

group="" artifact="" package="" owner="" dir="" verify=false init_git=true profile=standard java=25 platform=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --group) group="${2:-}"; shift 2 ;;
    --artifact) artifact="${2:-}"; shift 2 ;;
    --package) package="${2:-}"; shift 2 ;;
    --owner) owner="${2:-}"; shift 2 ;;
    --dir) dir="${2:-}"; shift 2 ;;
    --profile) profile="${2:-}"; shift 2 ;;
    --java) java="${2:-}"; shift 2 ;;
    --platform) platform="${2:-}"; shift 2 ;;
    --verify) verify=true; shift ;;
    --no-git) init_git=false; shift ;;
    -h | --help) usage 0 ;;
    *) echo "error: unknown option $1" >&2; usage 2 ;;
  esac
done

[[ -n "$group" && -n "$artifact" ]] || { echo "error: --group and --artifact are required" >&2; usage 2; }
[[ -d "$blueprint" ]] || die "blueprint not found at $blueprint"
command -v perl >/dev/null || die "perl is required"

java_id='[a-z_][a-z0-9_]*'
[[ "$group" =~ ^$java_id(\.$java_id)*$ ]] || die "--group must be lowercase dotted identifiers, e.g. com.acme"
[[ "$artifact" =~ ^[a-z][a-z0-9]*(-[a-z0-9]+)*$ ]] || die "--artifact must be lowercase words joined by dashes, e.g. order-service"
[[ -n "$package" ]] || package="$group.$(printf '%s' "$artifact" | tr -d '-')"
[[ "$package" =~ ^$java_id(\.$java_id)*$ ]] || die "--package must be lowercase dotted identifiers, e.g. com.acme.orders"
[[ -z "$owner" || "$owner" =~ ^@[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)?$ ]] || die "--owner must be a GitHub @user or @org/team"
[[ "$profile" =~ ^(essential|standard|enterprise)$ ]] || die "--profile must be essential, standard or enterprise"
[[ "$java" =~ ^(21|25)$ ]] || die "--java must be 21 or 25 (the tested versions)"
if [[ -n "$platform" ]]; then
  [[ "$platform" =~ ^[0-9a-f]{40}$ ]] || die "--platform must be a full 40-character commit SHA, never a branch or tag"
  [[ $profile != essential ]] ||
    die "--platform needs --profile standard or enterprise: the platform's security scan includes Trivy, which essential leaves out"
  git -C "$repo_root" rev-parse --is-inside-work-tree >/dev/null 2>&1 || die "--platform needs this repository as a git checkout"
  git -C "$repo_root" cat-file -e "$platform^{commit}" 2>/dev/null ||
    die "--platform $platform is not a commit in this repository (git fetch first)"
  for wf in quality security codeql review report; do
    git -C "$repo_root" cat-file -e "$platform:.github/workflows/$wf.yml" 2>/dev/null ||
      die "--platform $platform has no .github/workflows/$wf.yml: it predates the platform workflows"
  done
  if ! git -C "$repo_root" merge-base --is-ancestor "$platform" origin/main 2>/dev/null; then
    echo "warning: $platform is not on origin/main; pin a tagged release on main, which stays reachable" >&2
  fi
fi
[[ -n "$dir" ]] || dir="$(dirname "$repo_root")/$artifact"
[[ ! -e "$dir" ]] || die "$dir already exists"

echo "Creating $artifact ($group:$artifact, package $package, profile $profile, Java $java${platform:+, platform $platform}) in $dir"

# 1. Copy the blueprint from the last commit (git archive), so every project starts from a reviewed
#    revision: no uncommitted edits, untracked files, target/ or IDE files. Falls back to a plain
#    copy when this repository is not a git checkout, e.g. a downloaded archive. With --platform, the
#    project comes from the pinned commit, so its policy matches the workflows that read it.
if git -C "$repo_root" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  source_rev="${platform:-HEAD}"
  revision=$(git -C "$repo_root" rev-parse --short "$source_rev")
  [[ -n "$platform" || -z "$(git -C "$repo_root" status --porcelain -- java-spring-boot)" ]] ||
    echo "warning: java-spring-boot/ has uncommitted changes; they are NOT copied (using commit $revision)" >&2
  mkdir -p "$dir"
  dir=$(cd "$dir" && pwd)
  git -C "$repo_root" archive --format=tar "$source_rev:java-spring-boot" | tar -xf - -C "$dir"
  echo "Blueprint: commit $revision"
else
  mkdir -p "$dir"
  dir=$(cd "$dir" && pwd)
  cp -R "$blueprint/." "$dir/"
  rm -rf "$dir/target"
fi
cd "$dir"

# 2. Remove what only the framework repository needs. None of it is needed to build or run a project:
#      examples/   seeded-defect cases and candidate-rule evaluation (evidence for the framework)
#      scripts/    the seeded-defect harness that produces that evidence
#      reference/  the reference order service (a pattern library to copy from, not a dependency)
#      benchmarks/ the JMH benchmarks behind docs/performance.md (copy the module to add your own)
#      .reviews/   this repository's recorded reviews, bound to its own diffs
#    The project keeps every gate, test, agent, skill, hook and CI workflow.
rm -rf examples scripts reference benchmarks docs/experiment.md docs/routing-evaluation.md docs/reviewer-recall.md .reviews
perl -0pi -e 's/\n\s*reference\/\*\/pom\.xml \| reference\/\*\/config\/\* \| reference\/\*\/src\/test\/\* \| \\//' .claude/hooks/protect-gates.sh
perl -0pi -e 's/ \| \\\n\s*scripts\/\* \| examples\/\*\)/)/' .claude/hooks/protect-gates.sh
perl -0pi -e 's/# What "caught" means:[^\n]*\n[^\n]*\n[^\n]*\n\n//' .github/CODEOWNERS
perl -pi -e 's/, plus `scripts\/` and `examples\/` \(seeded defects and candidate rules\)\././' docs/policy.md
perl -0pi -e 's/## Adding a static-analysis rule\n.*?(?=## Merge policy)//s' docs/policy.md
# The platform workflows are this repository's root workflows, called from other repositories; a
# generated project has its own copies. A renamed heading must not leave a link to the removed doc.
rm -f docs/platform-workflows.md
perl -0pi -e 's/## From another repository\n.*?(?=## Limits)//s' docs/review-orchestration.md
links=$(grep -rIl --exclude-dir=.git --exclude-dir=target 'platform-workflows\.md' .) && rc=0 || rc=$?
case $rc in
  0) die "these files still link to docs/platform-workflows.md, which generated projects do not have: $links" ;;
  1) ;;
  *) die "could not search the project for links to docs/platform-workflows.md (grep exit $rc)" ;;
esac
perl -0pi -e 's/\n# Present only in the framework repository.*?\n(?=\n# Policies\.)//s' guardrails.yaml

# 2b. Adoption profile (docs/adoption.md). Lower profiles drop the blocks marked for higher ones
#     (guardrails:standard / guardrails:enterprise in pom.xml and workflows), the files that belong
#     to higher profiles, and their required checks.
strip_level() {
  { grep -rlI --exclude-dir=.git "guardrails:$1:begin" . || true; } | while read -r file; do
    LEVEL="$1" perl -0pi -e 's/[ \t]*(?:<!--|#) guardrails:\Q$ENV{LEVEL}\E:begin.*?guardrails:\Q$ENV{LEVEL}\E:end(?: -->)?[ \t]*\n//gs' "$file"
  done
}
drop_check() {
  CHECK="$1" perl -0pi -e 's/,\s*\{\s*"context":\s*"\Q$ENV{CHECK}\E",\s*"integration_id":\s*\d+\s*\}//' .github/rulesets/main-required-checks.json
}
if [[ $profile != enterprise ]]; then
  strip_level enterprise
  rm -rf tools/review .github/workflows/review.yml .github/workflows/capacity.yml docs/review-orchestration.md \
    docs/review-result.schema.json docs/capacity-controller.md
  find src/test -type d -name review -prune -exec rm -rf {} +
  drop_check "Review coverage"
fi
if [[ $profile == essential ]]; then
  strip_level standard
  rm -rf .claude/agents .codex/agents .github/agents docs/reviewers .github/workflows/codeql.yml guardrails.yaml
  find src/test -name ArchitectureTest.java -delete
  find src/test -name GuardrailsRegistryTest.java -delete
  drop_check "analyze"
  drop_check "Vulnerable dependencies (Trivy on SBOM)"
fi
# Remaining markers are comments; remove them so the project reads cleanly.
{ grep -rlI --exclude-dir=.git "guardrails:\(standard\|enterprise\):\(begin\|end\)" . || true; } | while read -r file; do
  perl -ni -e 'print unless /^\s*(?:<!--|#) guardrails:(?:standard|enterprise):(?:begin|end)(?: -->)?\s*$/' "$file"
done

# 2c. Java version: the pom and every workflow use the chosen release.
JAVA="$java" perl -pi -e 's|<java.version>\d+</java.version>|<java.version>$ENV{JAVA}</java.version>|' pom.xml
{ grep -rlI "java-version: '" .github/workflows || true; } | while read -r wf; do
  JAVA="$java" perl -pi -e "s/java-version: '\d+'/java-version: '\$ENV{JAVA}'/" "$wf"
done

# 2d. Platform mode: the project keeps its policy (guardrails.yaml, the agents, CODEOWNERS) and its
#     own scheduled capacity workflow; CI calls the framework's workflows at the pinned commit, so a
#     pull request here cannot change the gates that judge it (docs/platform-workflows.md in the
#     framework repository). Only the gate job runs here.
if [[ -n "$platform" ]]; then
  rm -f .github/workflows/quality.yml .github/workflows/security.yml .github/workflows/codeql.yml \
    .github/workflows/review.yml
  enterprise=false
  [[ $profile == enterprise ]] && enterprise=true
  {
    cat <<WORKFLOW
name: CI
# Platform mode: every guardrail is a workflow of $framework, called at one
# pinned commit. A pull request here cannot change the gates that judge it; upgrading them is a
# reviewed change of that commit in every uses: line at once. The gate job is the only required
# status check.
on:
  push:
    branches: [main]
  pull_request:
permissions:
  contents: read
concurrency:
  # A pull request's superseded runs are cancelled. Each push to main has its own group, so no
  # commit on main loses its run or its scans (a shared group would replace a pending run).
  group: \${{ github.workflow }}-\${{ github.event_name == 'pull_request' && github.ref || github.sha }}
  cancel-in-progress: \${{ github.event_name == 'pull_request' }}
jobs:
  quality:
    name: Quality
    uses: $framework/.github/workflows/quality.yml@$platform
    with:
      project-path: .
      java-version: '$java'
  security:
    name: Security
    uses: $framework/.github/workflows/security.yml@$platform
    permissions:
      contents: read
      security-events: write
      actions: read
    with:
      project-path: .
      java-version: '$java'
  codeql:
    name: CodeQL
    uses: $framework/.github/workflows/codeql.yml@$platform
    permissions:
      contents: read
      security-events: write
      actions: read
    with:
      project-path: .
      java-version: '$java'
WORKFLOW
    if $enterprise; then
      cat <<WORKFLOW
  review:
    name: Review
    uses: $framework/.github/workflows/review.yml@$platform
    permissions:
      contents: read
      # read: approval comments; write: only the Risk tier job, which labels and comments.
      pull-requests: write
    with:
      project-path: .
    secrets:
      AI_REVIEW_API_KEY: \${{ secrets.AI_REVIEW_API_KEY }}  # used only by the independent AI review job
  report:
    name: Consolidated review report
    # Explains; the gate decides. The script comes from the pinned commit.
    if: always()
    needs: [quality, security, codeql, review]
    uses: $framework/.github/workflows/report.yml@$platform
    with:
      results: \${{ toJSON(needs) }}
WORKFLOW
    fi
    needs="quality, security, codeql"
    $enterprise && needs="$needs, review, report"
    cat <<WORKFLOW
  gate:
    name: Engineering Guardrails Gate
    # The single required check. always() so it also reports when a dependency failed, was cancelled
    # or was skipped; every result is checked explicitly, so none of those can count as a pass.
    if: always()
    needs: [$needs]
    runs-on: ubuntu-latest
    timeout-minutes: 5
    steps:
      - name: Require every guardrail
        env:
          RESULTS: \${{ toJSON(needs) }}
          EVENT: \${{ github.event_name }}
        run: |
          { echo '## Engineering Guardrails Gate'; echo '| Workflow | Result |'; echo '|---|---|'
            echo "\$RESULTS" | jq -r 'to_entries[] | "| \\(.key) | \\(.value.result) |"'; } >> "\$GITHUB_STEP_SUMMARY"
          # Only the review may be skipped, and only outside pull requests (no diff to review).
          echo "\$RESULTS" | jq -e --arg event "\$EVENT" '
            to_entries | length > 0 and all(.[]; .value.result == "success"
              or (.key == "review" and \$event != "pull_request" and .value.result == "skipped"))'
WORKFLOW
  } > .github/workflows/ci.yml
  cat > .github/workflows/scheduled-scans.yml <<WORKFLOW
name: Scheduled scans
# The platform's scans on a schedule as well as on every change: Trivy daily, for newly published
# CVEs; CodeQL weekly. Pinned to the same commit as ci.yml.
on:
  schedule:
    - cron: '17 4 * * *'
    - cron: '23 5 * * 1'
permissions:
  contents: read
jobs:
  security:
    name: Security
    if: github.event.schedule == '17 4 * * *'
    uses: $framework/.github/workflows/security.yml@$platform
    permissions:
      contents: read
      security-events: write
      actions: read
    with:
      project-path: .
      java-version: '$java'
  codeql:
    name: CodeQL
    if: github.event.schedule == '23 5 * * 1'
    uses: $framework/.github/workflows/codeql.yml@$platform
    permissions:
      contents: read
      security-events: write
      actions: read
    with:
      project-path: .
      java-version: '$java'
WORKFLOW
fi

# 3. Rename the Java package: move each old package directory aside, remove only the parents it
#    leaves empty, then move it to the new path. Safe when the packages share a prefix
#    (example.guardrails -> example.orders) or nest (example.guardrails -> example.guardrails.core).
old_path=${old_package//.//}
new_path=${package//.//}
if [[ "$package" != "$old_package" ]]; then
  staging=$(mktemp -d)
  for root in src/main/java src/test/java; do
    [[ -d "$root/$old_path" ]] || die "$root/$old_path not found in the blueprint"
    mv "$root/$old_path" "$staging/package"
    parent=$(dirname "$root/$old_path")
    while [[ "$parent" != "$root" ]] && rmdir "$parent" 2>/dev/null; do parent=$(dirname "$parent"); done
    [[ ! -e "$root/$new_path" ]] || die "$root/$new_path already exists in the blueprint"
    mkdir -p "$(dirname "$root/$new_path")"
    mv "$staging/package" "$root/$new_path"
  done
  rmdir "$staging"
fi
# Values reach perl through the environment, so characters such as @ and $ are never interpolated.
find src -name '*.java' -print0 | OLD="$old_package" NEW="$package" xargs -0 perl -pi -e 's/\b\Q$ENV{OLD}\E\b/$ENV{NEW}/g'
OLD="$old_package" NEW="$package" perl -pi -e 's/<param>\Q$ENV{OLD}\E\.\*<\/param>/<param>$ENV{NEW}.*<\/param>/g' pom.xml

# 4. Maven coordinates, application name and code owners.
OLD="$old_group" NEW="$group" perl -pi -e 's|<groupId>\Q$ENV{OLD}\E</groupId>|<groupId>$ENV{NEW}</groupId>|' pom.xml
OLD="$old_artifact" NEW="$artifact" perl -pi -e 's|<artifactId>\Q$ENV{OLD}\E</artifactId>|<artifactId>$ENV{NEW}</artifactId>|' pom.xml
NEW="$artifact" perl -pi -e 's/^spring\.application\.name=.*/spring.application.name=$ENV{NEW}/' src/main/resources/application.properties
OLD="$old_path" NEW="$new_path" perl -pi -e 's|src/test/java/\Q$ENV{OLD}\E/|src/test/java/$ENV{NEW}/|' .github/CODEOWNERS
OLD="$old_owner" perl -ni -e 'print unless /^# Replace \Q$ENV{OLD}\E with your team/' .github/CODEOWNERS
OLD="$old_owner" NEW="${owner:-@your-org/your-team}" perl -pi -e 's|\Q$ENV{OLD}\E|$ENV{NEW}|g' .github/CODEOWNERS

# 5. Project README. The blueprint's README moves to docs/guardrails.md, minus the parts that only
#    make sense inside the framework repository.
perl -0p -e 's/\APart of \[ai-engineering-guardrails\][^\n]*\n\n//m; s/^Part of \[ai-engineering-guardrails\][^\n]*\n\n//m; s/### What each layer catches, misses and costs\n.*?(?=### Not yet in the repository)//s; s/### Reference service\n.*?(?=### )//s; s/ In this monorepo, CI runs from the root[^\n]*?standalone repository\.//' README.md > docs/guardrails.md
rm README.md
case $profile in
  essential)
    gate_desc="compile, tests, PMD, SpotBugs, coverage, SBOM"
    reviewers="- Reviewers: none in the essential profile (regenerate with --profile standard to add them)" ;;
  *)
    gate_desc="compile checks (Error Prone, NullAway), tests, ArchUnit, PMD, SpotBugs, coverage, SBOM"
    reviewers="- Reviewers (read-only): security, performance, reliability, spring, architecture, test, operations, dependency" ;;
esac
platform_note=""
if [[ -n "$platform" ]]; then
  platform_note=" CI calls the guardrails' workflows from [$framework](https://github.com/$framework/tree/$platform) at commit \`$platform\` (platform mode)."
fi
cat > README.md <<EOF
# $artifact

Java 25 / Spring Boot service built on the
[AI Engineering Guardrails](https://github.com/udayabaski/ai-engineering-guardrails) blueprint.
Every change, whether from a person or an AI assistant, goes through the same instructions,
specialist reviews, quality gates and CI checks.

## Build
Guardrail profile: **$profile** ([docs/adoption.md](docs/adoption.md)).$platform_note Requires JDK $java. \`./mvnw\` downloads a pinned, checksum-verified Maven.
\`\`\`sh
./mvnw spotless:apply      # format
./mvnw -B clean verify     # the quality gate: $gate_desc
\`\`\`

## Working with AI assistants
Start Claude Code, Codex or Copilot in this folder. They load \`CLAUDE.md\` / \`AGENTS.md\`, the
reviewer agents and the skills. For example: *"use implement-feature to add an endpoint that ..."*.

- Skills: implement-feature, quality-gate, security-audit, performance-audit, database-change, production-readiness
$reviewers
- Hooks: edits to quality-gate files ask for approval; edited Java files are formatted automatically

## Guardrails
- [docs/guardrails.md](docs/guardrails.md): full toolset and architecture
- [docs/policy.md](docs/policy.md): tool ownership, protected paths, merge policy, finding exceptions

The sample price endpoint (\`api/PriceController\`, \`service/PriceService\`) shows the expected
patterns. Replace it with your own code; keep at least one controller and service so the
architecture rules and the coverage gate have code to check.
EOF

# Renamed packages change line lengths, so reformat: Spotless is part of the gate.
if command -v java >/dev/null; then
  echo "Formatting renamed sources (./mvnw spotless:apply) ..."
  ./mvnw -B -q spotless:apply || die "spotless:apply failed; run it in $dir and check the output"
else
  echo "warning: java not found; run ./mvnw spotless:apply in $dir before the first build" >&2
fi

# 6. Git.
if $init_git; then
  git init -q
  git checkout -q -b main 2>/dev/null || true
fi

# 7. Report anything that still mentions the blueprint, then optionally build.
leftovers=$(grep -rIl --exclude-dir=.git --exclude-dir=target -e "$old_artifact" -e "$old_owner" -e "$old_path" . || true)
[[ -z "$leftovers" ]] || { echo "warning: blueprint names remain in:" >&2; echo "$leftovers" >&2; }

if $verify; then
  echo "Running ./mvnw -B clean verify ..."
  ./mvnw -B -q clean verify
  echo "Quality gate passed."
fi

cat <<EOF

Created $dir

Next steps:
  cd "$dir"
  ./mvnw -B clean verify
EOF
[[ -n "$owner" ]] || echo "  Set your team in .github/CODEOWNERS (currently @your-org/your-team)."
cat <<EOF
  Replace the sample PriceController/PriceService with your own code.
  Push to a new GitHub repository, then in its settings:
    - protect main with the rulesets in .github/rulesets/:
      for f in .github/rulesets/*.json; do gh api -X POST repos/OWNER/REPO/rulesets --input "\$f"; done
    - enable secret scanning with push protection, and code scanning
  Start your AI assistant inside the project folder.
EOF
