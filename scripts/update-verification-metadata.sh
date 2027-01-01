#!/usr/bin/env bash
# Writes the SHA-256 of every artifact the root build resolves into gradle/verification-metadata.xml (#1166), from
# scratch: run it after any change that adds or bumps a dependency or plugin, and commit the file with the change.
# Gradle checks every artifact against it, so a build that resolves one it doesn't list, or one whose checksum differs,
# fails.
#
# It resolves what CI and the release resolve, in three Gradle runs:
# - the root build's `build` and its publishToMavenLocal, as ci.yml runs them;
# - resolveDependencies and spotlessCheck at the release's version with every natives jar built here
#   (-Pfornax.natives.central, -Pfornax.onnxruntime.central and -Pfornax.ffmpeg.central all false, with the empty
#   build/ directories for every platform, as release.yml's gradle-deps job makes them): what a contributor who built
#   the natives resolves, and every release that builds some of them;
# - the same with each kind's flag true where this tree pins its jars (artifact.sha256.<platform> lines in its
#   properties file): the release's own combination. scripts/natives-central.sh holds a release to the pins (pins mean
#   Maven Central has the jars at artifact.version, and the release takes them; no pins mean it hasn't, and the release
#   builds them, anything else stops it), so the tree decides, with no need to ask Central. A kind not pinned yet has
#   its Central jars' entries added by the pull request that pins them (RELEASING.md, step 5), by running this again.
# The flags switch independent projects, so these runs resolve what every mix of them would. That covers what the
# release signs and uploads. The test JDKs come from the machine (actions/setup-java in CI), not from a toolchain
# repository, so they are no artifacts here.
#
# Gradle runs cold, in a Gradle home of its own under a temporary directory that is deleted after (the Gradle
# distribution copied in from the caller's Gradle home when it has it): Gradle writes only the files it resolves
# through, and a warm cache can resolve a module from its .pom where a cold one, as in CI, takes its .module too
# (junit-bom), which would then fail unlisted. Its own home also keeps the caller's gradle.properties (a
# fornax.onnxruntime.source=microsoft, say) out of what it resolves. Nothing is written to the caller's Gradle home or
# Maven repository.
#
# samples/hello-fornax is a build of its own with no metadata, so nothing here writes one for it: it is what users
# copy, and its build checks nothing. What it resolves is Fornax4j's own modules and natives jars, and their one
# third-party dependency, xz, at the version the root build resolves and lists here (the sample's own download of it
# goes unchecked).
#
# The <configuration> block at the top of the file (the trusted artifacts, with their reasons) is kept; the components
# are rewritten, so entries nothing resolves any more go. Downloads from Maven Central and the Gradle Plugin Portal.
# Wrap the script in heavy-lock where machines are shared. Leaves no files outside the one it writes and the build's own
# outputs: the platform directories it makes, and those settings.gradle makes for them, go after each run.
set -euo pipefail
cd "$(dirname "$0")/.."

root_meta=gradle/verification-metadata.xml
gradle=(--no-daemon -Pfornax.backend=cpu -Dkotlin.compiler.daemon=false --write-verification-metadata sha256)
version=$(sed -n 's/^version=//p' gradle.properties)
release=${version%-SNAPSHOT}

# Whether this tree pins <properties file>'s jars: true when it has artifact.sha256 lines. Stops, before Gradle runs,
# on a file with no artifact.version or platforms, which no release could take either way.
pinned() {
  [ -n "$(sed -n 's/^artifact\.version=//p' "$1")" ] && [ -n "$(sed -n 's/^platforms=//p' "$1")" ] \
    || { echo "$1 has no artifact.version or platforms" >&2; exit 1; }
  if grep -q '^artifact\.sha256\.' "$1"; then echo true; else echo false; fi
}
platforms() { sed -n 's/^platforms=//p' "$1" | tr ',' ' '; }
nat=$(pinned native/natives.properties)
ort=$(pinned native/onnxruntime/onnxruntime.properties)
ff=$(pinned native/ffmpeg/ffmpeg.properties)

scratch=$(mktemp -d)
created=()
# The project directories settings.gradle makes for each platform it includes (build/fornax-*/<platform>), as they were
# before any run: those a run adds are removed after it
project_dirs() { find build/fornax-natives build/fornax-onnxruntime build/fornax-ffmpeg -mindepth 1 -maxdepth 1 2> /dev/null | sort || true; }
before=$(project_dirs)

# The empty directory that makes settings.gradle include a platform's project, as the release's are, and only when it
# isn't there already: a machine that built the natives keeps its own.
platform_dir() {
  [ -e "$1" ] && return 0
  mkdir -p "$1"
  created+=("$1")
}
remove_created() {
  local p
  for p in ${created[@]+"${created[@]}"}; do rm -rf "$p"; done
  created=()
  # the project directories settings.gradle made for them, and their parents (and build/) when that leaves them empty
  while IFS= read -r p; do
    if [ -n "$p" ] && ! grep -qxF -- "$p" <<< "$before"; then rm -rf "$p"; fi
  done < <(project_dirs)
  for p in build/fornax-natives build/fornax-onnxruntime build/fornax-ffmpeg build/native build/onnxruntime build/ffmpeg build; do
    rmdir "$p" 2> /dev/null || true
  done
}
# A run that fails part-way puts the file back as it was, rather than leave it with only some components.
cp "$root_meta" "$scratch/root.xml"
finish() {
  local status=$?
  remove_created
  if [ "$status" != 0 ]; then
    cp "$scratch/root.xml" "$root_meta"
    echo "Failed: $root_meta is left as it was" >&2
  fi
  rm -rf "$scratch"
}
trap finish EXIT
# A signal (Ctrl-C during Gradle) would run finish with status 0 and leave the file with no components: exit non-zero.
trap 'exit 130' INT; trap 'exit 143' TERM; trap 'exit 129' HUP

# Gradle's own home, cold; the wrapper's distribution copied in from the caller's when there (read, never written):
# theirs is GRADLE_USER_HOME when they set it, as the wrapper takes it
caller_home=${GRADLE_USER_HOME:-$HOME/.gradle}
export GRADLE_USER_HOME=$scratch/gradle-home
dist=$(sed -n 's|^distributionUrl=.*/\(gradle-[^/]*\)\.zip$|\1|p' gradle/wrapper/gradle-wrapper.properties)
if [ -n "$dist" ] && [ -d "$caller_home/wrapper/dists/$dist" ]; then
  mkdir -p "$GRADLE_USER_HOME/wrapper/dists"
  cp -a "$caller_home/wrapper/dists/$dist" "$GRADLE_USER_HOME/wrapper/dists/"
fi

# Drops the components, keeping the configuration: Gradle merges what it resolves into the file and never removes.
sed -i.bak '/<components>/,/<\/components>/{/<components>/!{/<\/components>/!d;};}' "$root_meta"
rm -f "$root_meta.bak"

echo "== The root build, as ci.yml builds and publishes it"
platform_dir build/native/linux-x86_64-vulkan
./gradlew "${gradle[@]}" resolveDependencies spotlessCheck build -x test publishToMavenLocal -Dmaven.repo.local="$scratch/m2"
remove_created

# release <natives> <onnxruntime> <ffmpeg>: the release's fetch with those flags, a directory for each platform built here
release() {
  echo "== The release's fetch at $release: natives.central=$1 onnxruntime.central=$2 ffmpeg.central=$3"
  local p
  if [ "$1" = false ]; then for p in $(platforms native/natives.properties); do platform_dir "build/native/${p/#macos-aarch64-/macos-arm64-}"; done; fi
  if [ "$2" = false ]; then for p in $(platforms native/onnxruntime/onnxruntime.properties); do platform_dir "build/onnxruntime/$p"; done; fi
  if [ "$3" = false ]; then for p in $(platforms native/ffmpeg/ffmpeg.properties); do platform_dir "build/ffmpeg/$p"; done; fi
  ./gradlew "${gradle[@]}" -Pversion="$release" -Pfornax.natives.central="$1" -Pfornax.onnxruntime.central="$2" \
    -Pfornax.ffmpeg.central="$3" resolveDependencies spotlessCheck
  remove_created
}
release false false false
if [ "$nat$ort$ff" != falsefalsefalse ]; then release "$nat" "$ort" "$ff"; fi

GRADLE_USER_HOME=$scratch/gradle-home ./gradlew --stop > /dev/null 2>&1 || true
echo "Wrote $root_meta ($(grep -c '<component ' "$root_meta") components)"
