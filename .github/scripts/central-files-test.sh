#!/usr/bin/env bash
# Tests central-files.sh on a scratch tree: each natives family's platform jars at its own artifact.version, not the
# release's (#1257), its selector POM at the release's; the BOM first; and a properties file without a version or
# platforms is an error, never an empty line.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
fails=0
bad() { echo "FAIL: $*"; fails=$((fails + 1)); }

tree() {
  rm -rf "$d/t"; mkdir -p "$d/t/native/onnxruntime" "$d/t/native/ffmpeg"
  printf 'platforms=linux-x86_64-vulkan,macos-aarch64-metal\nartifact.version=0.4.7\n' > "$d/t/native/natives.properties"
  printf 'platforms=linux-x86_64,osx-aarch64\nartifact.version=1.29.0-1\n' > "$d/t/native/onnxruntime/onnxruntime.properties"
  printf 'platforms=linux-x86_64\nartifact.version=8.0-2\n' > "$d/t/native/ffmpeg/ffmpeg.properties"
}

tree
out=$("$here/central-files.sh" 0.4.8 "$d/t")
[ "$(head -1 <<< "$out")" = "org.fornax4j fornax-bom 0.4.8 pom" ] || bad "the BOM isn't first"
for l in "fornax-natives 0.4.8 pom" \
         "fornax-natives-linux-x86_64-vulkan 0.4.7 pom" "fornax-natives-linux-x86_64-vulkan 0.4.7 jar" \
         "fornax-natives-macos-aarch64-metal 0.4.7 pom" "fornax-natives-macos-aarch64-metal 0.4.7 jar" \
         "fornax-onnxruntime 0.4.8 pom" "fornax-onnxruntime-osx-aarch64 1.29.0-1 jar" \
         "fornax-ffmpeg 0.4.8 pom" "fornax-ffmpeg-linux-x86_64 8.0-2 jar" \
         "fornax-core 0.4.8 jar" "fornax-cli 0.4.8 pom"; do
  grep -qxF "org.fornax4j $l" <<< "$out" || bad "missing: $l"
done
grep -E '^org\.fornax4j fornax-natives-[a-z0-9_-]+ 0\.4\.8 ' <<< "$out" && bad "a platform natives jar at the release's version"
[ "$(wc -l <<< "$out")" -eq 46 ] || bad "$(wc -l <<< "$out") lines, not 46"
[ "$(sort <<< "$out" | uniq -d)" = "" ] || bad "a line twice"

# a release that published the natives itself: every family line at its version
tree; sed -i 's/^artifact.version=.*/artifact.version=0.4.8/' "$d/t/native/natives.properties"
[ "$("$here/central-files.sh" 0.4.8 "$d/t" | grep -c '^org\.fornax4j fornax-natives-[a-z].* 0\.4\.8 ')" -eq 4 ] ||
  bad "natives published in this release aren't at its version"

# no version, or no platforms: an error naming the file
for k in artifact.version platforms; do
  tree; sed -i "/^$k=/d" "$d/t/native/ffmpeg/ffmpeg.properties"
  if err=$("$here/central-files.sh" 0.4.8 "$d/t" 2>&1 > /dev/null); then bad "no $k: passed"
  else grep -qF "native/ffmpeg/ffmpeg.properties has no $k" <<< "$err" || bad "no $k: said '$err'"; fi
done
tree; sed -i 's/^artifact.version=.*/artifact.version=/' "$d/t/native/natives.properties"
"$here/central-files.sh" 0.4.8 "$d/t" > /dev/null 2>&1 && bad "an empty artifact.version passed"
# a family's properties file missing altogether: an error, not a list without it
tree; rm "$d/t/native/onnxruntime/onnxruntime.properties"
"$here/central-files.sh" 0.4.8 "$d/t" > /dev/null 2>&1 && bad "a missing onnxruntime.properties passed"

# usage
"$here/central-files.sh" > /dev/null 2>&1 && bad "no version passed"
"$here/central-files.sh" "" > /dev/null 2>&1 && bad "an empty version passed"

# the repository's own list, run as release.yml's step does (from the root, no <root>): every natives jar at its
# family's version
own=$(cd "$here/../.." && /usr/bin/bash .github/scripts/central-files.sh 9.9.9)
[ "$(head -1 <<< "$own")" = "org.fornax4j fornax-bom 9.9.9 pom" ] || bad "the repository's list doesn't start with the BOM"
grep -qE '^org\.fornax4j fornax-natives-[a-z0-9_-]+ 9\.9\.9 ' <<< "$own" && bad "the repository's list asks natives at the release's version"

[ "$fails" -eq 0 ] && echo "central-files-test: all passed" || { echo "central-files-test: $fails failed"; exit 1; }
