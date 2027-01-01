#!/usr/bin/env bash
# The release's Gradle and Maven dependencies (#737, #1165): what release.yml's gradle-deps job fetches before the
# approval, and release-deps.yml keeps warm for it on main.
#
# release-deps.sh key
#   The warm cache's key, release-deps-<natives>-<hash>-<week>, to stdout and as key= to $GITHUB_OUTPUT when that is
#   set, with the release's restore prefixes, newest of each first: files=release-deps-<natives>-<hash>- (the same files
#   and flags, an older week) and prefix=release-deps-<natives>- (the same flags). <week> is the ISO week, in UTC, as
#   2026w52 (RELEASE_DEPS_WEEK overrides it, for tests): release-deps.yml rebuilds a key it hasn't got from empty, so
#   with it in the key the warm cache starts again from nothing at least weekly, even when nothing else changed, rather
#   than carrying whatever it once fetched forever. <natives> is NAT's, ORT's and FF's on_central (t or f each):
#   they decide which projects settings.gradle includes and so what resolves, and they change when Maven Central
#   publishes natives, with no file changed. <hash> is the SHA-256 of each file below that exists, its path then its
#   bytes, in this order. They are what decides the resolved set and what Gradle accepts of it; there are no lockfiles
#   and no version catalog today, and they are listed so that one added later changes the key:
#   - settings.gradle: the plugin repositories, and the projects it includes;
#   - build.gradle, gradle.properties and every */build.gradle*: the plugins, the dependencies and their versions
#     (gradle.properties holds jitllmVersion), and the module repositories;
#   - gradle/verification-metadata.xml (#1166): the checksums the root build accepts, so a regenerated file starts a
#     new key; and gradle/libs.versions.toml and every gradle.lockfile, if any;
#   - gradle/wrapper/gradle-wrapper.properties: the Gradle distribution, into ~/.gradle/wrapper/dists;
#   - the sample's build files, gradle.properties, wrapper and pom.xml: its own Gradle and plugins, and the Maven
#     plugins the sample's mvn step runs;
#   - native/natives.properties, native/onnxruntime/onnxruntime.properties and native/ffmpeg/ffmpeg.properties: the
#     versions of the natives jars the build takes from Maven Central when on_central is true;
#   - this script: how they are fetched.
#   The release's version isn't in it: it changes every release, and decides nothing fetched but Fornax's own natives
#   jars, which natives.properties' artifact.version names.
#
# release-deps.sh match <key> <matched key>
#   Says which warm cache a release restored, given the key it computed and the restore's cache-matched-key (empty when
#   it restored nothing or failed): exact, an older week of the same files and flags, the same flags only, any, or none
#   (cold). As a ::notice:: line, and to $GITHUB_STEP_SUMMARY when that is set. A matched key is printed only when it
#   has the key's own form; any other is named as unrecognised, without it.
#
# release-deps.sh fetch
#   Fetches them into ~/.gradle and $RUNNER_TEMP/m2, from whatever a cache restored there: resolveDependencies
#   (build.gradle) resolves every configuration of every project, and the plugins as the build configures;
#   spotlessCheck fetches the formatter, which no configuration holds. Empty natives, ONNX Runtime and ffmpeg
#   directories make settings.gradle include those projects, as in publish (ONNX Runtime's and ffmpeg's only when the
#   release builds them); nothing builds them here. The sample configures with its own wrapper. Maven fetches the
#   plugins the sample's mvn step runs, into the repository that step uses, through the sample's POM at the release it
#   names (its BOM import needs one that is on Central); that release's own files are deleted after.
#   Tries as many times as fit in 40 minutes (seven when each fails at once, fewer when they stall; the cap of 8 is
#   only reached with a longer RELEASE_DEPS_BUDGET), each stopped after 8 (a healthy fetch takes about one, and less
#   from a warm cache), so a stalled try still leaves room for the next and its report. Between tries the wait doubles
#   from 60 s to at most 480 (60, 120, 240, 480, 480, ...), so a throttle that outlasts the first waits meets longer
#   ones, and tries that fail fast keep trying for the whole budget: seven of them span 34 minutes, where a throttle
#   once lasted 20 (#1165). Gradle reports no Retry-After to its caller, so there is none to honour here; Maven's own retries are
#   MAVEN_ARGS' (the workflows set it). The fetch fails, without a wait, when the wait would leave less than a minute
#   of the budget for a try after it. Every try runs with --info
#   into a log, and a failed or stopped try shows what the servers answered. A try that fails on dependency
#   verification (an artifact not in gradle/verification-metadata.xml, or with another SHA-256) ends the fetch at once,
#   with verification-hint.sh's hint: no later try would download anything else. RELEASE_DEPS_BUDGET (seconds) is for
#   tests.
#
# Needs NAT, ORT and FF (-Pfornax.<natives>.central=true|false, as publish passes them), and for fetch VERSION (the
# release's, as publish passes it), RESOLVE (the maven-dependency-plugin coordinates) and RUNNER_TEMP.
#
# Why a warm cache can go into a release: it holds jars and plugins that run in the build, so who writes it matters.
# GitHub scopes a cache to the ref that saved it: a tag's runs read their own tag's caches first, then main's; a
# branch's read their own and main's; a pull request's are seen only by that pull request. In main's scope only
# release-deps.yml saves under release-deps-: it is the only workflow on main that saves that prefix (release.yml saves
# only gradle-release-<run>, which release-deps- is no prefix of), and nothing but code on main runs in main's scope
# (no workflow here runs on pull_request_target or workflow_run). A run on a tag could save under release-deps- into
# that tag's own scope, which that tag's release reads first; but whoever can push a tag already chooses the code the
# release builds, workflows included. A branch's or pull request's caches no tag reads. That is all that holds: it
# fetches from the same repositories, over HTTPS, that a cold release would, and the root build checks the SHA-256 of
# every artifact it resolves, cold or warm, against gradle/verification-metadata.xml (#1166), which is in the key; it
# checks no signatures. The sample's build has no metadata of its own and checks nothing: its third-party artifacts are
# ones the root's metadata lists, and the rest are Fornax4j's own. So a bad answer the root's checksums don't catch is
# one the metadata itself let in, and a bad answer that a fetch once took in stays in that key's cache for as long as
# the key does: a week at most, since a new week's key starts from empty (release-deps.yml), though a release that
# finds no exact key may restore an older one.
set -euo pipefail
cd "$(dirname "$0")/../.."

flag() {
  case $1 in
    *=true) echo t ;;
    *=false) echo f ;;
    *) echo "release-deps.sh: not a natives flag: '$1'" >&2; exit 2 ;;
  esac
}

key() {
  local natives files=() f
  # One at a time: set -e sees only the last command substitution of an assignment.
  natives=$(flag "$NAT"); natives+=$(flag "$ORT"); natives+=$(flag "$FF")
  shopt -s nullglob
  files=(settings.gradle build.gradle gradle.properties */build.gradle */build.gradle.kts
    gradle/libs.versions.toml gradle/verification-metadata.xml gradle/wrapper/gradle-wrapper.properties)
  while IFS= read -r f; do files+=("$f"); done < <(find . -name gradle.lockfile -not -path './.git/*' \
    -not -path '*/node_modules/*' -not -path './build/*' | sed 's|^\./||' | LC_ALL=C sort)
  files+=(samples/hello-fornax/settings.gradle.kts samples/hello-fornax/build.gradle.kts
    samples/hello-fornax/gradle.properties samples/hello-fornax/gradle/wrapper/gradle-wrapper.properties
    samples/hello-fornax/pom.xml
    native/natives.properties native/onnxruntime/onnxruntime.properties native/ffmpeg/ffmpeg.properties
    .github/scripts/release-deps.sh)
  local hash
  hash=$(for f in "${files[@]}"; do
    [ -f "$f" ] || continue
    printf '%s\n' "$f"; cat "$f"
  done | sha256sum | cut -d' ' -f1)
  local week=${RELEASE_DEPS_WEEK:-$(date -u +%Gw%V)}
  [[ $week =~ ^[0-9]{4}w[0-9]{2}$ ]] || { echo "release-deps.sh: not a week: '$week'" >&2; exit 2; }
  local out="key=release-deps-$natives-$hash-$week
files=release-deps-$natives-$hash-
prefix=release-deps-$natives-"
  echo "$out"
  if [ -n "${GITHUB_OUTPUT:-}" ]; then echo "$out" >> "$GITHUB_OUTPUT"; fi
}

# The form of every key key() makes: release-deps-<natives>-<hash>-<week>.
KEY_FORM='^release-deps-([tf]{3})-([0-9a-f]{64})-([0-9]{4}w[0-9]{2})$'

match() {
  local key=$1 matched=$2 what
  [[ $key =~ $KEY_FORM ]] || { echo "release-deps.sh: not a warm key: '$key'" >&2; exit 2; }
  local natives=${BASH_REMATCH[1]} hash=${BASH_REMATCH[2]}
  if [ -z "$matched" ]; then
    what="none: the fetch starts cold"
  elif ! [[ $matched =~ $KEY_FORM ]]; then
    what="an unrecognised key: not shown"
  elif [ "$matched" = "$key" ]; then
    what="exact: $matched"
  elif [ "${BASH_REMATCH[1]}" = "$natives" ] && [ "${BASH_REMATCH[2]}" = "$hash" ]; then
    what="the same files and flags from week ${BASH_REMATCH[3]}: $matched"
  elif [ "${BASH_REMATCH[1]}" = "$natives" ]; then
    what="the same flags, other files: $matched"
  else
    what="any, other flags: $matched"
  fi
  echo "::notice title=Warm cache::Restored $what (wanted $key)"
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    echo "Warm dependency cache restored: $what (wanted \`$key\`)" >> "$GITHUB_STEP_SUMMARY"
  fi
}

fetch() {
  # a directory for each platform the release builds (build.sh's arm64 on macOS), Windows' included when listed
  if [ "$NAT" = -Pfornax.natives.central=false ]; then
    for p in $(sed -n 's/^platforms=//p' native/natives.properties | tr ',' ' '); do mkdir -p "build/native/${p/#macos-aarch64-/macos-arm64-}"; done
  fi
  if [ "$ORT" = -Pfornax.onnxruntime.central=false ]; then
    for p in $(sed -n 's/^platforms=//p' native/onnxruntime/onnxruntime.properties | tr ',' ' '); do mkdir -p "build/onnxruntime/$p"; done
  fi
  if [ "$FF" = -Pfornax.ffmpeg.central=false ]; then
    for p in $(sed -n 's/^platforms=//p' native/ffmpeg/ffmpeg.properties | tr ',' ' '); do mkdir -p "build/ffmpeg/$p"; done
  fi
  try_once() {
    ./gradlew --no-daemon -Pversion="$VERSION" "$NAT" "$ORT" "$FF" "$@" resolveDependencies spotlessCheck \
      && samples/hello-fornax/gradlew --no-daemon "$@" -p samples/hello-fornax help \
      && mvn -B -ntp -f samples/hello-fornax/pom.xml "${RESOLVE%:*}:resolve-plugins" -Dmaven.repo.local="$RUNNER_TEMP/m2"
  }
  export -f try_once
  local log="$RUNNER_TEMP/gradle-deps.log" budget=${RELEASE_DEPS_BUDGET:-2400} per_try=480 tries=8
  local attempt left limit try status delay
  SECONDS=0
  for (( attempt = 1; attempt <= tries; attempt++ )); do
    left=$((budget - SECONDS))
    limit=$((left < per_try ? left : per_try))
    # Into a file, not a pipe: a process the stop leaves behind can't hold the step open. Its task lines are shown
    # as they come, so their timestamps say where a slow try spends its time.
    : > "$log"
    timeout -k 30 "$limit" bash -c 'try_once --info' > "$log" 2>&1 & try=$!
    tail -n +1 -f --pid="$try" "$log" | grep --line-buffered -E '^(> Task |BUILD )' || true
    status=0
    wait "$try" || status=$?
    [ "$status" != 0 ] || { echo "Fetched on try $attempt in $SECONDS s"; break; }
    echo "::group::Try $attempt: what the servers answered"
    [ "$status" != 124 ] && [ "$status" != 137 ] || echo "Try $attempt was stopped after $limit s"
    grep -Ei 'status code|resource missing|could not (get|head|resolve)|refused|timed out|reset|forbidden|too many requests' "$log" | sort | uniq -c | head -50 || true
    tail -40 "$log"
    echo "::endgroup::"
    # A checksum that isn't in the metadata, or differs, is the same on every try: no wait, no retry.
    if .github/scripts/verification-hint.sh --log "$log"; then
      echo "::error::Try $attempt failed dependency verification: not tried again"; exit 1
    fi
    delay=$((60 << (attempt - 1))); [ "$delay" -le 480 ] || delay=480
    # No wait when no try could follow it: a minute of the budget must be left after the wait.
    [ "$attempt" -lt "$tries" ] && [ $((budget - SECONDS - delay)) -ge 60 ] \
      || { echo "::error::Gradle or Maven couldn't fetch the release's dependencies in $attempt tries ($SECONDS s)"; exit 1; }
    echo "Try $attempt failed; trying again in $delay s"
    sleep "$delay"
  done
  rm -rf "$RUNNER_TEMP/m2/org/fornax4j"
}

case ${1:-} in
  key) key ;;
  match) [ $# = 3 ] || { echo "usage: release-deps.sh match <key> <matched key>" >&2; exit 2; }; match "$2" "$3" ;;
  fetch) fetch ;;
  *) echo "usage: release-deps.sh key | match <key> <matched key> | fetch" >&2; exit 2 ;;
esac
