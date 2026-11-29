#!/usr/bin/env bash
# PreToolUse hook for Bash: catches what prefix-based permission rules miss.
#
#   deny  reading credential files, piping downloads into a shell
#   ask   changing quality-gate files through the shell (protect-gates.sh only sees Edit/Write),
#         skipping gates, tampering with git hooks, dumping the environment, encoding output
#
# A guardrail, not a security boundary: a determined command can be written to evade any pattern.
# The boundaries are the sandbox (settings.json), absent credentials, CODEOWNERS and branch
# protection (docs/agent-security.md). Always exits 0 so a hook fault never blocks work.
set -euo pipefail

input=$(cat)
cmd=$(jq -r '.tool_input.command // empty' <<<"$input")
[[ -z "$cmd" ]] && exit 0

decide() {
  jq -n --arg decision "$1" --arg reason "$2" '{
    hookSpecificOutput: {hookEventName: "PreToolUse", permissionDecision: $decision, permissionDecisionReason: $reason}
  }'
  exit 0
}

# Credentials: never read them, whatever the command.
secrets='(\.env(\.[A-Za-z0-9_-]+)?([[:space:]]|$|["'"'"'])|\.ssh/|\.aws/|\.azure/|\.config/gcloud|\.kube/|\.gnupg/|\.netrc|\.npmrc|\.docker/config\.json|\.m2/settings(-security)?\.xml|\.config/gh/)'
if grep -Eq "$secrets" <<<"$cmd"; then
  decide deny "The command touches a credential location (docs/agent-security.md). Agents never read credentials; ask a human to provide what is needed."
fi
if grep -Eq '(curl|wget)[^|]*\|[[:space:]]*(sudo[[:space:]]+)?(ba|z|da)?sh\b' <<<"$cmd"; then
  decide deny "Piping a download into a shell runs unreviewed code."
fi

# Quality-gate files changed through the shell. GuardrailsRegistryTest fails if a path protected in
# guardrails.yaml is missing here.
protected='(pom\.xml|tools/|docs/review-result\.schema\.json|docs/guardrails\.schema\.json|reference/[^/ ]+/src/test/|\.mvn/|mvnw|config/|guardrails\.yaml|docs/agent-security\.md|\.mcp\.json|\.github/|\.claude/|\.codex/|\.agents/|AGENTS\.md|CLAUDE\.md|docs/policy\.md|docs/static-analysis-exclusions\.md|docs/reviewers/|ArchitectureTest|\.gitleaksignore|\.trivyignore|examples/|scripts/)'
writes='(>|>>|\btee\b|\bsed\b[^|]*-i|\bperl\b[^|]*-[a-z]*i|\brm\b|\bmv\b|\bcp\b|\btruncate\b|\bchmod\b|git[[:space:]]+(checkout|restore)[[:space:]])'
if grep -Eq "$writes" <<<"$cmd" && grep -Eq "$protected" <<<"$cmd"; then
  decide ask "This command may change a quality-gate file through the shell (docs/policy.md). Changing it needs human approval; never edit it to make a failing check pass."
fi

# Skipping gates or hooks.
if grep -Eq -- '-D(skipTests|maven\.test\.skip|spotbugs\.skip|pmd\.skip|jacoco\.skip|spotless\.check\.skip|enforcer\.skip|checkstyle\.skip)\b|--no-verify|git[[:space:]]+commit[^|]*[[:space:]]-n\b' <<<"$cmd"; then
  decide ask "The command skips a quality gate or a git hook. Report the check as not run instead of skipping it to make work pass."
fi
if grep -Eq 'core\.hooksPath|\.git/hooks' <<<"$cmd"; then
  decide ask "The command changes git hooks, which run on every commit."
fi

# Environment dumps and encoding: common steps in credential exfiltration.
if grep -Eq '(^|[;&|][[:space:]]*)(printenv|env|set|export[[:space:]]+-p)([[:space:]]*$|[[:space:]]*[|>;&])|\bbase64\b|\bxxd\b' <<<"$cmd"; then
  decide ask "The command prints the environment or encodes data, which can expose credentials."
fi
exit 0
