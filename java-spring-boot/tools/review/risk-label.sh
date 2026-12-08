#!/usr/bin/env bash
# Applies the risk tier to a pull request (docs/review-orchestration.md, "The tier on the pull
# request"): a risk:<tier> label and one comment. Run by the Risk tier job from the BASE commit, after
# review.sh pr-status wrote OUT_DIR/label and OUT_DIR/comment.md; it reads them as data and never
# runs anything from the pull request.
#   tools/review/risk-label.sh OUT_DIR
# Environment: REPO (owner/name), PR (number), HEAD_SHA (the head the tier was computed for),
# GH_TOKEN for gh, and optionally FORK ("true" for a fork's pull request) and GITHUB_STEP_SUMMARY.
# Needs gh and jq. It labels and comments as far as the token allows, says in the summary what it could
# not do and why, and exits 0 unless its own input is wrong.
# Without OUT_DIR/label the classification failed: the stale label is removed and the comment says
# the tier is unavailable, so an old, lower tier never stays on the pull request.
set -euo pipefail
out=${1:?usage: risk-label.sh OUT_DIR}
summary=${GITHUB_STEP_SUMMARY:-/dev/null}
note() { echo "$1" | tee -a "$summary"; }
[[ "${REPO:-}" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]] || { echo "REPO must be owner/name" >&2; exit 2; }
[[ "${PR:-}" =~ ^[0-9]+$ ]] || { echo "PR must be a number" >&2; exit 2; }
[[ "${HEAD_SHA:-}" =~ ^[0-9a-f]{40}([0-9a-f]{24})?$ ]] || { echo "HEAD_SHA must be a commit id" >&2; exit 2; }
marker='<!-- guardrails:risk-tier -->'
if [[ -f "$out/predates" ]]; then
  exit 0 # the base commit has no pr-status: nothing was classified, nothing to show
fi

# Only for the pull request's current head: a re-run of an older run must not overwrite the tier of
# a newer commit.
if ! current=$(gh api "repos/$REPO/pulls/$PR" | jq -r '.head.sha'); then
  note "Not labelled: the pull request could not be read."
  exit 0
fi
if [[ "$current" != "$HEAD_SHA" ]]; then
  note "Not labelled: the pull request has moved on to $current; that run labels it."
  exit 0
fi

body=$(mktemp)
trap 'rm -f "$body"' EXIT
label=""
label_failed=0
if [[ -f "$out/label" ]]; then
  label=$(cat "$out/label")
  [[ "$label" =~ ^risk:(very-low|low|medium|high|critical)$ ]] || { echo "unexpected label: $label" >&2; exit 1; }
  [[ "$(head -1 "$out/comment.md")" == "$marker" ]] || { echo "comment.md does not start with the marker" >&2; exit 1; }
  cat "$out/comment.md" > "$body"
else
  printf '%s\n### Risk tier: unavailable\n\nClassifying this commit failed; see the Risk tier job log. The Risk policy and Review coverage checks still decide.\n' "$marker" > "$body"
fi
printf '\n<sub>For commit %s.</sub>\n' "$HEAD_SHA" >> "$body"

if [[ -n "$label" ]]; then
  case "${label#risk:}" in
    very-low) color=0e8a16 ;; low) color=c2e0c6 ;; medium) color=fbca04 ;; high) color=d93f0b ;; *) color=b60205 ;;
  esac
  # Create the label coloured once; it exists after the first pull request, so a failure is fine.
  gh api "repos/$REPO/labels" -f name="$label" -f color="$color" \
    -f description="Risk tier from guardrails.yaml (review.tiers)" >/dev/null 2>&1 || true
  # Add the new label before removing the old ones: a cancelled run never leaves none.
  if ! error=$(gh api "repos/$REPO/issues/$PR/labels" -f "labels[]=$label" 2>&1 >/dev/null); then
    if [[ "${FORK:-}" == true ]]; then
      note "Not labelled: a fork's pull request gets a read-only token. Tier: $label."
      exit 0
    fi
    note "Not labelled ($label): $(head -c 200 <<< "$error" | tr -d '\r\n'). Any older risk label is kept."
    label_failed=1
  fi
fi
if [[ "$label_failed" == 1 ]]; then
  : # the new label is not on: keep the old one (add before remove), the comment has the new tier
elif olds=$(gh api --paginate "repos/$REPO/issues/$PR/labels?per_page=100" \
  | jq -r '.[].name | select(test("^risk:(very-low|low|medium|high|critical)$"))'); then
  for old in $olds; do
    if [[ "$old" != "$label" ]]; then
      gh api -X DELETE "repos/$REPO/issues/$PR/labels/$old" >/dev/null 2>&1 || true # gone already
    fi
  done
else
  note "Could not list the labels; an old risk label may remain."
fi

# One comment: this workflow's own, found by its author and its first line. Extra ones (two runs
# that both found none) are removed.
if ! ids=$(gh api --paginate "repos/$REPO/issues/$PR/comments?per_page=100" \
  | jq -r --arg m "$marker" '.[] | select(.user.login == "github-actions[bot]" and (.body | startswith($m))) | .id'); then
  note "Not commented: the comments could not be read."
  exit 0
fi
first=""
for id in $ids; do
  [[ "$id" =~ ^[0-9]+$ ]] || continue
  if [[ -z "$first" ]]; then
    first=$id
  else
    gh api -X DELETE "repos/$REPO/issues/comments/$id" >/dev/null 2>&1 || true
  fi
done
if [[ -n "$first" ]]; then
  if gh api -X PATCH "repos/$REPO/issues/comments/$first" -F "body=@$body" >/dev/null; then
    note "Updated the risk tier comment ($first): ${label:-tier unavailable}."
  else
    note "Not commented: updating comment $first failed."
  fi
elif gh api "repos/$REPO/issues/$PR/comments" -F "body=@$body" >/dev/null; then
  note "Posted the risk tier comment: ${label:-tier unavailable}."
else
  note "Not commented: posting the comment failed."
fi
