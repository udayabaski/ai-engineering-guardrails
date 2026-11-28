#!/usr/bin/env bash
# PostToolUse hook: format an edited Java file with the project's Spotless configuration.
#
# Gives the agent the formatter's answer immediately instead of at `./mvnw verify`. The verify-phase
# `spotless:check` remains the gate; this hook only shortens the loop.
#
# Contract: reads the tool call as JSON on stdin. Silent on success or for non-Java files. If
# Spotless cannot format the file (usually a syntax error), exits 2 so the message on stderr is fed
# back to the agent.
set -uo pipefail

input=$(cat)
file=$(jq -r '.tool_response.filePath // .tool_input.file_path // empty' <<<"$input")
[[ "$file" == *.java && -f "$file" ]] || exit 0

root="${CLAUDE_PROJECT_DIR:-$(pwd)}"
cd "$root" || exit 0

# spotlessFiles takes a regex matched against the absolute path; escape regex metacharacters.
pattern=$(printf '%s' "$file" | sed -e 's/[][\.*^$+?(){}|]/\\&/g')

if ! output=$(./mvnw -q -B spotless:apply -DspotlessFiles="$pattern" 2>&1); then
  echo "Spotless could not format ${file#"$root"/} (often a syntax error). Fix it before continuing:" >&2
  grep -E '\.java:L[0-9]+' <<<"$output" | sed -e 's/^\[ERROR\][[:space:]]*//' | head -10 >&2
  exit 2
fi
exit 0
