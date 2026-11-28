#!/usr/bin/env bash
# Create a new Java / Spring Boot project from the java-spring-boot blueprint.
#
# Copies the blueprint, renames the Maven coordinates and Java package, sets the code owners,
# removes what only this framework repository needs (the seeded-defect experiment), writes a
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

group="" artifact="" package="" owner="" dir="" verify=false init_git=true
while [[ $# -gt 0 ]]; do
  case "$1" in
    --group) group="${2:-}"; shift 2 ;;
    --artifact) artifact="${2:-}"; shift 2 ;;
    --package) package="${2:-}"; shift 2 ;;
    --owner) owner="${2:-}"; shift 2 ;;
    --dir) dir="${2:-}"; shift 2 ;;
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
[[ -n "$dir" ]] || dir="$(dirname "$repo_root")/$artifact"
[[ ! -e "$dir" ]] || die "$dir already exists"

echo "Creating $artifact ($group:$artifact, package $package) in $dir"

# 1. Copy the blueprint: tracked files only (no target/, no IDE files). Falls back to a plain copy
#    when this repository is not a git checkout, e.g. a downloaded archive.
mkdir -p "$dir"
dir=$(cd "$dir" && pwd)
if git -C "$blueprint" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  (cd "$blueprint" && git ls-files -z --cached --others --exclude-standard | xargs -0 tar -cf - --) | tar -xf - -C "$dir"
else
  cp -R "$blueprint/." "$dir/"
  rm -rf "$dir/target"
fi
cd "$dir"

# 2. Remove what only the framework repository needs: the seeded-defect experiment.
rm -rf examples scripts docs/experiment.md
perl -0pi -e 's/ \| \\\n\s*scripts\/detect_defects\.py \| examples\/defects\/\*\/case\.json\)/)/' .claude/hooks/protect-gates.sh
perl -0pi -e 's/# What "caught" means:[^\n]*\n[^\n]*\n[^\n]*\n\n//' .github/CODEOWNERS
perl -pi -e 's/, `ArchitectureTest`, `scripts\/detect_defects\.py` and `examples\/defects\/\*\/case\.json`\./ and `ArchitectureTest`./' docs/policy.md

# 3. Rename the Java package: move the sources, then rewrite package names in Java files.
old_path=${old_package//.//}
new_path=${package//.//}
for root in src/main/java src/test/java; do
  mkdir -p "$root/$new_path"
  (cd "$root/$old_path" && tar -cf - .) | (cd "$root/$new_path" && tar -xf -)
  rm -rf "${root:?}/${old_path%%/*}"
done
# Values reach perl through the environment, so characters such as @ and $ are never interpolated.
find src -name '*.java' -print0 | OLD="$old_package" NEW="$package" xargs -0 perl -pi -e 's/\b\Q$ENV{OLD}\E\b/$ENV{NEW}/g'

# 4. Maven coordinates, application name and code owners.
OLD="$old_group" NEW="$group" perl -pi -e 's|<groupId>\Q$ENV{OLD}\E</groupId>|<groupId>$ENV{NEW}</groupId>|' pom.xml
OLD="$old_artifact" NEW="$artifact" perl -pi -e 's|<artifactId>\Q$ENV{OLD}\E</artifactId>|<artifactId>$ENV{NEW}</artifactId>|' pom.xml
NEW="$artifact" perl -pi -e 's/^spring\.application\.name=.*/spring.application.name=$ENV{NEW}/' src/main/resources/application.properties
OLD="$old_path" NEW="$new_path" perl -pi -e 's|src/test/java/\Q$ENV{OLD}\E/|src/test/java/$ENV{NEW}/|' .github/CODEOWNERS
OLD="$old_owner" perl -ni -e 'print unless /^# Replace \Q$ENV{OLD}\E with your team/' .github/CODEOWNERS
OLD="$old_owner" NEW="${owner:-@your-org/your-team}" perl -pi -e 's|\Q$ENV{OLD}\E|$ENV{NEW}|g' .github/CODEOWNERS

# 5. Project README. The blueprint's README moves to docs/guardrails.md, minus the parts that only
#    make sense inside the framework repository.
perl -0p -e 's/\APart of \[ai-engineering-guardrails\][^\n]*\n\n//m; s/^Part of \[ai-engineering-guardrails\][^\n]*\n\n//m; s/### What each layer catches, misses and costs\n.*?(?=### Not yet in the repository)//s; s/ In this monorepo, CI runs from the root[^\n]*?standalone repository\.//' README.md > docs/guardrails.md
rm README.md
cat > README.md <<EOF
# $artifact

Java 25 / Spring Boot service built on the
[AI Engineering Guardrails](https://github.com/udayabaski/ai-engineering-guardrails) blueprint.
Every change, whether from a person or an AI assistant, goes through the same instructions,
specialist reviews, quality gates and CI checks.

## Build
Requires JDK 25. \`./mvnw\` downloads a pinned, checksum-verified Maven.
\`\`\`sh
./mvnw spotless:apply      # format
./mvnw -B clean verify     # the quality gate: compile checks, tests, ArchUnit, PMD, SpotBugs, coverage, SBOM
\`\`\`

## Working with AI assistants
Start Claude Code, Codex or Copilot in this folder. They load \`CLAUDE.md\` / \`AGENTS.md\`, the
reviewer agents and the skills. For example: *"use implement-feature to add an endpoint that ..."*.

- Skills: implement-feature, quality-gate, security-audit, performance-audit, database-change, production-readiness
- Reviewers (read-only): security, performance, reliability, spring, architecture, test, operations, dependency
- Hooks: edits to quality-gate files ask for approval; edited Java files are formatted automatically

## Guardrails
- [docs/guardrails.md](docs/guardrails.md): full toolset and architecture
- [docs/policy.md](docs/policy.md): tool ownership, protected paths, merge policy, finding exceptions

The sample price endpoint (\`api/PriceController\`, \`service/PriceService\`) shows the expected
patterns. Replace it with your own code; keep at least one controller and service so the
architecture rules and the coverage gate have code to check.
EOF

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
    - protect main: require the Quality gates, Security scans and CodeQL checks
      and "Require review from Code Owners"
    - enable secret scanning with push protection, and code scanning
  Start your AI assistant inside the project folder.
EOF
