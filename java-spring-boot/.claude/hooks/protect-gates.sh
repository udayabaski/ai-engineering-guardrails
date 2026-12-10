#!/usr/bin/env bash
# PreToolUse hook: require explicit human approval before an agent edits a guardrail definition.
#
# Agents must not change the definition of success to achieve success. This hook turns edits to
# gate configuration, reviewer agents, skills and assistant instructions into a permission prompt
# with a reason. Ordinary test edits are not prompted; CODEOWNERS review covers src/test/. It is a guardrail, not a security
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
  pom.xml | .mvn/* | mvnw | mvnw.cmd | config/* | guardrails.yaml | tools/* | docs/review-result.schema.json | docs/guardrails.schema.json | \
    .github/workflows/* | .github/actions/* | .github/rulesets/* | .github/CODEOWNERS | .github/dependabot.yml | \
    AGENTS.md | CLAUDE.md | docs/policy.md | docs/static-analysis-exclusions.md | docs/reviewers/* | \
    reference/*/pom.xml | reference/*/config/* | reference/*/src/test/* | \
    .claude/settings.json | .claude/hooks/* | .claude/agents/* | .claude/skills/* | \
    .codex/* | .agents/* | \
    .github/copilot-instructions.md | .github/agents/* | .github/skills/* | \
    .gitleaksignore | .trivyignore | .trivyignore.yaml | .mcp.json | docs/agent-security.md | \
    src/test/java/*/ArchitectureTest.java | \
    scripts/* | examples/*)
    jq -n --arg path "$rel" '{
      hookSpecificOutput: {
        hookEventName: "PreToolUse",
        permissionDecision: "ask",
        permissionDecisionReason: ("\($path) is a guardrail definition: a quality gate, reviewer, skill, instruction or experiment file (docs/policy.md). Changing it needs human approval; never edit it to make a failing check pass.")
      }
    }'
    ;;
esac
exit 0
