#!/usr/bin/env bash
# The release's Gradle and Maven dependencies (#737, #1165): what release.yml's gradle-deps job fetches before the
# approval, and release-deps.yml keeps warm for it on main.
#
# release-deps.sh key
#   The warm cache's key, release-deps-<natives>-<hash>, and its restore prefix, release-deps-<natives>-, to stdout and
#   as key= and prefix= to $GITHUB_OUTPUT when that is set. <natives> is NAT's, ORT's and FF's on_central (t or f each):
#   they decide which projects settings.gradle includes and so what resolves, and they change when Maven Central
#   publishes natives, with no file changed. <hash> is the SHA-256 of each file below that exists, its path then its
#   bytes, in this order. They are what decides the resolved set; there are no lockfiles, no version catalog and no
#   dependency verification metadata today, and they are listed so that one added later changes the key:
#   - settings.gradle: the plugin repositories, and the projects it includes;
#   - build.gradle, gradle.properties and every */build.gradle*: the plugins, the dependencies and their versions
#     (gradle.properties holds jitllmVersion), and the module repositories;
#   - gradle/libs.versions.toml, gradle/verification-metadata.xml and every gradle.lockfile, if any;
#   - gradle/wrapper/gradle-wrapper.properties: the Gradle distribution, into ~/.gradle/wrapper/dists;
#   - the sample's build files, gradle.properties, wrapper and pom.xml: its own Gradle and plugins, and the Maven
#     plugins the sample's mvn step runs;
#   - native/natives.properties, native/onnxruntime/onnxruntime.properties and native/ffmpeg/ffmpeg.properties: the
#     versions of the natives jars the build takes from Maven Central when on_central is true;
#   - this script: how they are fetched.
#   The release's version isn't in it: it changes every release, and decides nothing fetched but Fornax's own natives
#   jars, which natives.properties' artifact.version names.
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
#   into a log, and a failed or stopped try shows what the servers answered. RELEASE_DEPS_BUDGET (seconds) is for tests.
#
# Needs NAT, ORT and FF (-Pfornax.<natives>.central=true|false, as publish passes them), and for fetch VERSION (the
# release's, as publish passes it), RESOLVE (the maven-dependency-plugin coordinates) and RUNNER_TEMP.
#
# Why a warm cache can go into a release: it holds jars and plugins that run in the build, so who writes it matters. The
# key is written only by release-deps.yml run on main (on a push or a schedule, whose runs are main's), from code on
# main, and it resolves the same repositories, over HTTPS, that a cold release would. GitHub scopes a cache to the ref
# that saved it: a tag's runs read main's caches and their own, and a pull request's are seen only by that pull request.
# release.yml only restores this key, and saves only its own run's (release-deps- is no prefix of gradle-release-), so
# a tag or pull request can't put anything under it that a release would read. So a restored cache holds nothing a
# fresh fetch from main's build files couldn't have, and nobody who can't already change main can change it. Gradle
# checks no checksums or signatures of what it fetches here (there is no gradle/verification-metadata.xml), cold or
# warm, so a warm cache neither adds that check nor loses it.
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
  echo "key=release-deps-$natives-$hash"
  echo "prefix=release-deps-$natives-"
  if [ -n "${GITHUB_OUTPUT:-}" ]; then
    { echo "key=release-deps-$natives-$hash"; echo "prefix=release-deps-$natives-"; } >> "$GITHUB_OUTPUT"
  fi
}

fetch() {
  if [ "$NAT" = -Pfornax.natives.central=false ]; then mkdir -p build/native/linux-x86_64-vulkan build/native/macos-arm64-metal; fi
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
  fetch) fetch ;;
  *) echo "usage: release-deps.sh key | fetch" >&2; exit 2 ;;
esac
