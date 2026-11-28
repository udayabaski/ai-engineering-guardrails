#!/usr/bin/env bash
# PreToolUse hook: require explicit human approval before an agent edits a quality-gate file.
#
# Agents must not change the definition of success to achieve success. This hook turns edits to
# gate configuration into a permission prompt with a reason. It is a guardrail, not a security
# boundary: shell commands can still write files. The enforced boundary is CODEOWNERS review plus
# branch protection (see docs/policy.md).
#
# Contract: reads the tool call as JSON on stdin; prints a PreToolUse permission decision on stdout
# for protected paths and nothing otherwise. Always exits 0 so a hook fault never blocks work.
set -euo pipefail

input=$(cat)
file=$(jq -r '.tool_input.file_path // .tool_input.notebook_path // empty' <<<"$input")
[[ -z "$file" ]] && exit 0

root="${CLAUDE_PROJECT_DIR:-$(pwd)}"
rel="${file#"$root"/}"
rel="${rel#./}"

case "$rel" in
  pom.xml | .mvn/* | mvnw | mvnw.cmd | config/* | \
    .github/workflows/* | .github/CODEOWNERS | .github/dependabot.yml | \
    AGENTS.md | CLAUDE.md | docs/policy.md | \
    .claude/settings.json | .claude/hooks/* | \
    .gitleaksignore | .trivyignore | \
    src/test/java/*/ArchitectureTest.java | \
    scripts/detect_defects.py | examples/defects/*/case.json)
    jq -n --arg path "$rel" '{
      hookSpecificOutput: {
        hookEventName: "PreToolUse",
        permissionDecision: "ask",
        permissionDecisionReason: ("\($path) is quality-gate configuration (docs/policy.md). Changing it needs human approval; never edit it to make a failing check pass.")
      }
    }'
    ;;
esac
exit 0
