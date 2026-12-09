#!/usr/bin/env bash
# Install the Maven distribution the wrapper pins, trying up to three times.
#
# CI jobs whose verdict judges a pull request (CodeQL, the SBOM scan, review coverage and policy, the
# AI review's harness build) run without a Maven cache, because jobs that run pull request code can
# write one. So every one of them downloads Maven, and one failed download used to fail the check.
#
# Trying again is safe: the wrapper downloads into a fresh temporary directory, checks the archive
# against distributionSha256Sum in .mvn/wrapper/maven-wrapper.properties, and moves it into place only
# if it matches. A failed or killed try leaves nothing installed. Each try is limited to 60 seconds,
# so a stalled download is retried, not waited out. Later tries log verbosely, to show why the first
# one failed.
set -uo pipefail
cd "$(dirname "$0")/.."

limit=()
if command -v timeout > /dev/null; then
  limit=(timeout 60)
fi
for try in 1 2 3; do
  verbose=
  if [[ $try != 1 ]]; then
    verbose=true
  fi
  if MVNW_VERBOSE=$verbose ${limit[@]+"${limit[@]}"} ./mvnw -B -q --version >&2; then
    exit 0
  fi
  if [[ $try != 3 ]]; then
    echo "fetch-maven: try $try of 3 failed; trying again in $((try * 20)) seconds" >&2
    sleep $((try * 20))
  fi
done
echo "fetch-maven: could not install Maven after 3 tries" >&2
exit 1
