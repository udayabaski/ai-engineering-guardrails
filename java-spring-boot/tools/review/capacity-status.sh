#!/usr/bin/env bash
# Prints the latest agent capacity decision (docs/capacity-controller.md) for this repository, from
# the newest successful Agent capacity run on the default branch. Needs the GitHub CLI, signed in.
# Exit status by admission:
#   0 open or hold, 10 finish-first, 11 throttled, 12 paused,
#   3 no decision: none yet, gh failed (not signed in, network, no workflow), or a stale one (older
#     than CAPACITY_MAX_AGE_HOURS, default 3; the controller runs hourly). Ask a human.
set -uo pipefail
unknown() {
  echo "$1" >&2
  exit 3
}
repo=${1:-$(gh repo view --json nameWithOwner -q .nameWithOwner 2>/dev/null)} || unknown "Cannot tell the repository (is gh signed in?)."
[[ -n "$repo" ]] || unknown "Cannot tell the repository (is gh signed in?)."
max_age=${CAPACITY_MAX_AGE_HOURS:-3}
branch=$(gh repo view "$repo" --json defaultBranchRef -q .defaultBranchRef.name 2>/dev/null) \
  || unknown "Cannot read $repo (is gh signed in?)."
id=$(gh run list --repo "$repo" --workflow capacity.yml --branch "$branch" --status success --limit 1 \
  --json databaseId --jq '.[0].databaseId // empty' 2>/dev/null) \
  || unknown "No Agent capacity workflow in $repo yet."
[[ -n "$id" ]] || unknown "No Agent capacity decision yet in $repo (run the Agent capacity workflow)."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
gh run download "$id" --repo "$repo" -n agent-capacity -D "$tmp" >/dev/null 2>&1 \
  || unknown "The latest decision (run $id) could not be downloaded (expired?)."
file="$tmp/capacity.json"
jq -r '"\(.state | ascii_upcase) (admission: \(.admission)): \(.action).
Pressure \(.pressure)% driven by \(.driver); decided \(.generated_at). \(.why)."' "$file" \
  || unknown "The decision in run $id is unreadable."
generated=$(jq -r .generated_at "$file")
# GNU date (Linux) or BSD date (macOS); the timestamp is UTC (ISO-8601, Z).
then=$(date -u -d "$generated" +%s 2>/dev/null \
  || date -u -j -f '%Y-%m-%dT%H:%M:%S' "${generated%%.*}" +%s 2>/dev/null) \
  || unknown "Cannot read the decision time $generated."
age=$(( ($(date -u +%s) - then) / 3600 ))
(( age < max_age )) || unknown "The decision is ${age} hour(s) old: treat capacity as unknown and ask a human."
case $(jq -r .admission "$file") in
  open|hold) exit 0 ;;
  finish-first) exit 10 ;;
  throttled) exit 11 ;;
  paused) exit 12 ;;
  *) unknown "Unknown admission in run $id." ;;
esac
