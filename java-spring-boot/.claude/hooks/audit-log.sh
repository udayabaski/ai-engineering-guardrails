#!/usr/bin/env bash
# PostToolUse hook: append one JSON line per tool call to .claude/audit/actions.jsonl (git-ignored).
# Records time, session, tool and target (file path, or the command's first 300 characters with
# token-like values redacted). Session transcripts, commits and pull requests complete the trail
# (docs/agent-security.md). Never blocks: always exits 0, prints nothing.
set -uo pipefail

input=$(cat)
dir="${CLAUDE_PROJECT_DIR:-$(pwd)}/.claude/audit"
mkdir -p "$dir" 2>/dev/null || exit 0
jq -c '{
    ts: (now | todate),
    session: (.session_id // ""),
    tool: (.tool_name // ""),
    target: ((.tool_input.file_path // .tool_input.notebook_path // .tool_input.url // .tool_input.command // "") | tostring | .[0:300]
             | gsub("(?<k>(?i)(password|passwd|secret|token|api[_-]?key)[=: ]+)[^ \"]+"; "\(.k)[REDACTED]")
             | gsub("(ghp|gho|ghs|github_pat)_[A-Za-z0-9_]+"; "[REDACTED]")
             | gsub("sk-[A-Za-z0-9_-]{16,}"; "[REDACTED]")
             | gsub("AKIA[0-9A-Z]{16}"; "[REDACTED]"))
  }' <<<"$input" >>"$dir/actions.jsonl" 2>/dev/null || true
exit 0
