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
# one failed, and, unless the caller set its own repository (MVNW_REPOURL, kept on every try),
# download from Google's mirror of Maven Central: Maven Central answers bursts of CI downloads with
# HTTP 429 to every try. The archive is the same, and the pinned checksum still decides whether it is
# installed. Only this download moves; the build's own dependencies still come from Maven Central.
#
# The wrapper installs each distribution in a directory named after a hash of the URL it came from
# (MAVEN_HOME in mvnw). A copy from the mirror therefore lands beside the directory a plain ./mvnw
# looks in, and the caller's next ./mvnw, which does not set MVNW_REPOURL, would download from Maven
# Central again. So after a try from the mirror succeeds, the directory a plain ./mvnw looks in is
# linked to that copy, and a plain ./mvnw is run once to show that it finds it.
set -uo pipefail

retry_repo=${MVNW_REPOURL:-https://maven-central.storage-download.googleapis.com/maven2}
cd "$(dirname "$0")/.."

limit=()
if command -v timeout > /dev/null; then
  limit=(timeout 60)
fi

# mvnw's hash_string, unchanged. FetchMavenScriptTest runs the real mvnw against the link, so a
# wrapper upgrade that changes how mvnw names the directory fails that test.
hash_string() {
  str="${1:-}" h=0
  while [ -n "$str" ]; do
    char="${str%"${str#?}"}"
    h=$(((h * 31 + $(LC_CTYPE=C printf %d "'$char")) % 4294967296))
    str="${str#?}"
  done
  printf %x\\n $h
}

# Link the directory a plain ./mvnw installs into to the copy installed from $1, as mvnw computes both.
link_plain_install() {
  local pattern=/org/apache/maven/ url name dists from to
  url=$(sed -n 's/^distributionUrl=//p' .mvn/wrapper/maven-wrapper.properties | tr -d '[:space:]')
  if [[ $url != *"$pattern"*-bin.zip ]]; then
    echo "fetch-maven: cannot work out where the wrapper installs $url" >&2
    return 1
  fi
  name=${url##*/}
  name=${name%.*}
  name=${name%-bin}
  dists="${MAVEN_USER_HOME:-$HOME/.m2}/wrapper/dists/$name"
  from="$dists/$(hash_string "$1$pattern${url#*"$pattern"}")"
  to="$dists/$(hash_string "$url")"
  if [[ ! -d $from ]]; then
    echo "fetch-maven: the copy from $1 is not at $from" >&2
    return 1
  fi
  # A link left by an earlier run whose copy is gone points nowhere: replace it rather than fail.
  if [[ -L $to && ! -e $to ]]; then
    rm -f "$to"
  fi
  [[ -e $to ]] || ln -s "$from" "$to"
}

for try in 1 2 3; do
  verbose= repo=${MVNW_REPOURL-}
  if [[ $try != 1 ]]; then
    verbose=true repo=$retry_repo
  fi
  if MVNW_VERBOSE=$verbose MVNW_REPOURL=$repo ${limit[@]+"${limit[@]}"} ./mvnw -B -q --version >&2; then
    if [[ $repo == "${MVNW_REPOURL-}" ]]; then
      exit 0
    fi
    # Installed from the mirror: the caller's plain ./mvnw must find this copy, not download again.
    if link_plain_install "$repo" && MVNW_VERBOSE=true ${limit[@]+"${limit[@]}"} ./mvnw -B -q --version >&2; then
      exit 0
    fi
    echo "fetch-maven: Maven came from $repo, but a plain ./mvnw does not find it" >&2
    exit 1
  fi
  if [[ $try != 3 ]]; then
    echo "fetch-maven: try $try of 3 failed; trying again in $((try * 20)) seconds from $retry_repo" >&2
    sleep $((try * 20))
  fi
done
echo "fetch-maven: could not install Maven after 3 tries" >&2
exit 1
