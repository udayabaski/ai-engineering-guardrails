#!/usr/bin/env bash
# Prints the latest agent capacity decision (docs/capacity-controller.md) for this repository, from
# the newest successful Agent capacity run. Needs the GitHub CLI, signed in. Exit status by admission:
#   0 open or hold, 10 finish-first, 11 throttled, 12 paused, 3 no decision or a stale one (older
#   than CAPACITY_MAX_AGE_HOURS, default 3: the controller may not be running; ask a human).
set -euo pipefail
repo=${1:-$(gh repo view --json nameWithOwner -q .nameWithOwner)}
max_age=${CAPACITY_MAX_AGE_HOURS:-3}
id=$(gh run list --repo "$repo" --workflow capacity.yml --status success --limit 1 \
  --json databaseId --jq '.[0].databaseId // empty')
if [[ -z "$id" ]]; then
  echo "No Agent capacity decision yet in $repo (run the Agent capacity workflow)." >&2
  exit 3
fi
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
gh run download "$id" --repo "$repo" -n agent-capacity -D "$tmp" >/dev/null
file="$tmp/capacity.json"
jq -r '"\(.state | ascii_upcase) (admission: \(.admission)): \(.action).
Pressure \(.pressure)% driven by \(.driver); decided \(.generated_at). \(.why)."' "$file"
generated=$(jq -r .generated_at "$file")
age=$(( ( $(date -u +%s) - $(date -u -d "$generated" +%s 2>/dev/null || date -u -j -f '%Y-%m-%dT%H:%M:%S' "${generated%%.*}" +%s) ) / 3600 ))
if (( age >= max_age )); then
  echo "The decision is ${age} hour(s) old: treat capacity as unknown and ask a human." >&2
  exit 3
fi
case $(jq -r .admission "$file") in
  open|hold) exit 0 ;;
  finish-first) exit 10 ;;
  throttled) exit 11 ;;
  paused) exit 12 ;;
  *) exit 3 ;;
esac
