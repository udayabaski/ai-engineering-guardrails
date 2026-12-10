#!/usr/bin/env bash
# Fill a platform-mode workflow template (scripts/platform/ci.yml, scheduled-scans.yml): standard and
# enterprise profiles, the framework repository, the pin (a commit SHA, optionally "SHA # tag") and
# the Java version. Reads the template on standard input and writes the workflow to standard output.
# Used by scripts/new-java-project.sh --platform (from the pinned commit) and by PlatformCallerTest,
# so the framework tests exactly what the generator writes.
#
# Usage: fill.sh PROFILE PIN JAVA FRAMEWORK < template > workflow
set -euo pipefail

[[ $# -eq 4 ]] || { echo "usage: fill.sh PROFILE PIN JAVA FRAMEWORK < template" >&2; exit 2; }
profile=$1 pin=$2 java=$3 framework=$4
[[ "$profile" =~ ^(standard|enterprise)$ ]] || { echo "fill.sh: profile must be standard or enterprise" >&2; exit 2; }
[[ "$pin" =~ ^[0-9a-f]{40}(\ \#\ [A-Za-z0-9._-]+)?$ ]] || { echo "fill.sh: pin must be a full commit SHA" >&2; exit 2; }
[[ "$java" =~ ^(21|25)$ ]] || { echo "fill.sh: java must be 21 or 25" >&2; exit 2; }
[[ "$framework" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]] || { echo "fill.sh: framework must be OWNER/REPO" >&2; exit 2; }

review_needs=""
[[ $profile == enterprise ]] && review_needs=", review, report"
filled=$(FRAMEWORK="$framework" PIN="$pin" JAVA="$java" REVIEW_NEEDS="$review_needs" PROFILE="$profile" perl -0pe '
  s/[ \t]*# platform:enterprise:begin\n.*?[ \t]*# platform:enterprise:end\n//gs if $ENV{PROFILE} ne "enterprise";
  s/[ \t]*# platform:enterprise:(?:begin|end)\n//g;
  s/__FRAMEWORK__/$ENV{FRAMEWORK}/g; s/__PIN__/$ENV{PIN}/g; s/__JAVA__/$ENV{JAVA}/g;
  s/__REVIEW_NEEDS__/$ENV{REVIEW_NEEDS}/g;')
if grep -n '__[A-Z_]*__\|platform:enterprise' <<<"$filled" >&2; then
  echo "fill.sh: the lines above are left unfilled" >&2
  exit 1
fi
printf '%s\n' "$filled"
