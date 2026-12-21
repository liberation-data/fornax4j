#!/usr/bin/env bash
# Writes the SHA-256 of every artifact the builds resolve into gradle/verification-metadata.xml and
# samples/hello-fornax/gradle/verification-metadata.xml (#1166), from scratch: run it after any change that adds or
# bumps a dependency or plugin, and commit both files with the change. Gradle checks every artifact against them, so a
# build that resolves one they don't list, or one whose checksum differs, fails.
#
# It resolves what CI and the release resolve: the root build's `build` and its publishToMavenLocal (as ci.yml runs
# them), then resolveDependencies and spotlessCheck at the release's version with every combination of
# -Pfornax.natives.central, -Pfornax.onnxruntime.central and -Pfornax.ffmpeg.central (as release.yml's gradle-deps job
# does, with the same empty build/ directories for the natives built from source; a combination whose jars Maven Central
# hasn't got at artifact.version yet is left out, as the release can't take them either), then the sample against the
# Fornax4j it just published and against the release gradle.properties names. The test JDKs come from the machine
# (actions/setup-java in CI), not from a toolchain repository, so they are no artifacts here.
#
# The <configuration> block at the top of each file (the trusted artifacts, with their reasons) is kept; the components
# are rewritten, so entries nothing resolves any more go. Downloads from Maven Central and the Gradle Plugin Portal.
# Gradle runs as is: wrap the script in heavy-lock where machines are shared. Leaves no files outside the two it writes
# and Gradle's own cache.
set -euo pipefail
cd "$(dirname "$0")/.."

root_meta=gradle/verification-metadata.xml
sample_meta=samples/hello-fornax/gradle/verification-metadata.xml
gradle=(--no-daemon -Pfornax.backend=cpu -Dkotlin.compiler.daemon=false --write-verification-metadata sha256)
version=$(sed -n 's/^version=//p' gradle.properties)
release=${version%-SNAPSHOT}
repo=${CENTRAL_REPO:-https://repo1.maven.org/maven2}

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
# A run that fails part-way puts both files back as they were, rather than leave them with only some components.
cp "$root_meta" "$scratch/root.xml"
cp "$sample_meta" "$scratch/sample.xml"
finish() {
  local status=$?
  remove_created
  if [ "$status" != 0 ]; then
    cp "$scratch/root.xml" "$root_meta"; cp "$scratch/sample.xml" "$sample_meta"
    echo "Failed: $root_meta and $sample_meta are left as they were" >&2
  fi
  rm -rf "$scratch"
}
trap finish EXIT
# A signal (Ctrl-C during Gradle) would run finish with status 0 and leave the files with no components: exit non-zero.
trap 'exit 130' INT; trap 'exit 143' TERM; trap 'exit 129' HUP

# Drops the components, keeping the configuration: Gradle merges what it resolves into the file and never removes.
reset_components() {
  if [ -f "$1" ]; then
    sed -i.bak '/<components>/,/<\/components>/{/<components>/!{/<\/components>/!d;};}' "$1"
    rm -f "$1.bak"
  fi
}
reset_components "$root_meta"
reset_components "$sample_meta"

# Whether Maven Central has a natives jar at its artifact.version: <properties file> <artifact of its first platform>.
on_central() {
  local v
  v=$(sed -n 's/^artifact\.version=//p' "$1")
  curl -sfIL -o /dev/null --retry 3 "$repo/org/fornax4j/$2/$v/$2-$v.pom"
}
first_platform() { sed -n 's/^platforms=//p' "$1" | cut -d, -f1; }
choices() { if on_central "$1" "$2$(first_platform "$1")"; then echo "false true"; else echo false; fi; }

echo "== The root build, as ci.yml builds and publishes it"
platform_dir build/native/linux-x86_64-vulkan
./gradlew "${gradle[@]}" resolveDependencies spotlessCheck build -x test publishToMavenLocal -Dmaven.repo.local="$scratch/m2"
remove_created

for nat in $(choices native/natives.properties fornax-natives-); do
  for ort in $(choices native/onnxruntime/onnxruntime.properties fornax-onnxruntime-); do
    for ff in $(choices native/ffmpeg/ffmpeg.properties fornax-ffmpeg-); do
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

echo "== The sample, against the Fornax4j just published and against the release it names"
sample=(samples/hello-fornax/gradlew "${gradle[@]}" -p samples/hello-fornax)
"${sample[@]}" installDist -PfornaxLocal=true -PfornaxVersion="$version" -Dmaven.repo.local="$scratch/m2"
"${sample[@]}" installDist

echo "Wrote $root_meta ($(grep -c '<component ' "$root_meta") components) and $sample_meta ($(grep -c '<component ' "$sample_meta" || true) components)"
