#!/usr/bin/env bash
# Writes the SHA-256 of every artifact the root build resolves into gradle/verification-metadata.xml (#1166), from
# scratch: run it after any change that adds or bumps a dependency or plugin, and commit the file with the change.
# Gradle checks every artifact against it, so a build that resolves one it doesn't list, or one whose checksum differs,
# fails.
#
# It resolves what CI and the release resolve: the root build's `build` and its publishToMavenLocal (as ci.yml runs
# them), then resolveDependencies and spotlessCheck at the release's version with every combination of
# -Pfornax.natives.central, -Pfornax.onnxruntime.central and -Pfornax.ffmpeg.central (as release.yml's gradle-deps job
# does, with the same empty build/ directories for the natives built from source; a combination whose jars Maven Central
# hasn't got at artifact.version yet is left out, as the release can't take them either). That covers what the release
# signs and uploads. The test JDKs come from the machine (actions/setup-java in CI), not from a toolchain repository, so
# they are no artifacts here.
#
# samples/hello-fornax is a build of its own with no metadata, so nothing here writes one for it: it is what users
# copy, and its build checks nothing. What it resolves is Fornax4j's own modules and natives jars, and their one
# third-party dependency, xz, at the version the root build resolves and lists here (the sample's own download of it
# goes unchecked).
#
# The <configuration> block at the top of the file (the trusted artifacts, with their reasons) is kept; the components
# are rewritten, so entries nothing resolves any more go. Downloads from Maven Central and the Gradle Plugin Portal.
# Gradle runs as is: wrap the script in heavy-lock where machines are shared. Leaves no files outside the one it writes,
# the build's own outputs and Gradle's own cache.
set -euo pipefail
cd "$(dirname "$0")/.."

root_meta=gradle/verification-metadata.xml
# --refresh-dependencies: Gradle writes only the files it resolves through, and a warm cache can resolve a module from
# its .pom where a cold one, as in CI, takes its .module too (junit-bom), which would then fail unlisted.
gradle=(--no-daemon --refresh-dependencies -Pfornax.backend=cpu -Dkotlin.compiler.daemon=false --write-verification-metadata sha256)
version=$(sed -n 's/^version=//p' gradle.properties)
release=${version%-SNAPSHOT}
on_central=${ON_CENTRAL:-.github/scripts/on-central.sh}  # ON_CENTRAL (a stand-in answering as it does) is for the test

scratch=$(mktemp -d)
created=()

# The empty directory that makes settings.gradle include a platform's project, as the release's are, and only when it
# isn't there already: a machine that built the natives keeps its own.
platform_dir() {
  [ -e "$1" ] && return 0
  mkdir -p "$1"
  created+=("$1")
}
remove_created() {
  for d in ${created[@]+"${created[@]}"}; do rm -rf "$d"; rmdir -p "$(dirname "$d")" 2>/dev/null || true; done
  created=()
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

# Drops the components, keeping the configuration: Gradle merges what it resolves into the file and never removes.
sed -i.bak '/<components>/,/<\/components>/{/<components>/!{/<\/components>/!d;};}' "$root_meta"
rm -f "$root_meta.bak"

# Whether Maven Central has a natives jar at its artifact.version: <properties file> <artifact of its first platform>.
# 0 there, 1 not; exits when on-central.sh couldn't tell, or the file names no version or platform to ask about,
# rather than leave the release's Central combinations out.
on_central() {
  local v rc=0
  v=$(sed -n 's/^artifact\.version=//p' "$1")
  [ -n "$v" ] && [ "${2%-}" = "$2" ] || { echo "$1 has no artifact.version or platforms to ask Maven Central about" >&2; exit 1; }
  "$on_central" org.fornax4j "$2" "$v" pom > /dev/null || rc=$?
  case $rc in
    0 | 1) return $rc ;;
    *) echo "couldn't tell whether $2 $v is on Maven Central; run it again" >&2; exit 1 ;;
  esac
}
first_platform() { sed -n 's/^platforms=//p' "$1" | cut -d, -f1; }
choices() { if on_central "$1" "$2$(first_platform "$1")"; then echo "false true"; else echo false; fi; }
# Asked once each, before Gradle runs, and not inside the loops' $(...), where a failure would only end that subshell.
nat_choices=$(choices native/natives.properties fornax-natives-)
ort_choices=$(choices native/onnxruntime/onnxruntime.properties fornax-onnxruntime-)
ff_choices=$(choices native/ffmpeg/ffmpeg.properties fornax-ffmpeg-)

echo "== The root build, as ci.yml builds and publishes it"
platform_dir build/native/linux-x86_64-vulkan
./gradlew "${gradle[@]}" resolveDependencies spotlessCheck build -x test publishToMavenLocal -Dmaven.repo.local="$scratch/m2"
remove_created

for nat in $nat_choices; do
  for ort in $ort_choices; do
    for ff in $ff_choices; do
      echo "== The release's fetch at $release: natives.central=$nat onnxruntime.central=$ort ffmpeg.central=$ff"
      if [ "$nat" = false ]; then platform_dir build/native/linux-x86_64-vulkan; platform_dir build/native/macos-arm64-metal; fi
      if [ "$ort" = false ]; then
        for p in $(sed -n 's/^platforms=//p' native/onnxruntime/onnxruntime.properties | tr ',' ' '); do platform_dir "build/onnxruntime/$p"; done
      fi
      if [ "$ff" = false ]; then
        for p in $(sed -n 's/^platforms=//p' native/ffmpeg/ffmpeg.properties | tr ',' ' '); do platform_dir "build/ffmpeg/$p"; done
      fi
      ./gradlew "${gradle[@]}" -Pversion="$release" -Pfornax.natives.central="$nat" -Pfornax.onnxruntime.central="$ort" \
        -Pfornax.ffmpeg.central="$ff" resolveDependencies spotlessCheck
      remove_created
    done
  done
done

echo "Wrote $root_meta ($(grep -c '<component ' "$root_meta") components)"
