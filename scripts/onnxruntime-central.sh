#!/usr/bin/env bash
# ONNX Runtime's natives jars, org.fornax4j:fornax-onnxruntime-<platform>, are published at a version of their own,
# artifact.version in native/onnxruntime/onnxruntime.properties, and only when Maven Central hasn't got it (#793).
#
# onnxruntime-central.sh check
#   Whether the release builds and publishes them, or takes the ones Central has. Exit 0 with on_central=false when
#   Central has none of them at artifact.version: the release builds them from source and publishes them. Exit 0 with
#   on_central=true when it has all of them, and each is the jar these inputs make: its library has the SHA-256 pinned
#   as artifact.sha256.<platform>, and its SOURCE.txt names the pinned version, repository, commit and inputs hash.
#   Exit 1 when they differ, or some are there and some not, or a pin is missing or left from an earlier version: the
#   release stops, since it can neither publish that version again nor ship jars unlike what this commit pins.
#   Exit 2 when it couldn't tell. on_central=... goes to $GITHUB_OUTPUT too, when that is set.
# onnxruntime-central.sh inputs
#   For a pull request that changes the inputs (the onnxruntime workflow): when Central has the jars at artifact.version,
#   the first platform's SOURCE.txt must name these inputs, or artifact.version wasn't raised with them; when it hasn't,
#   there must be no artifact.sha256 lines, left from the version before. Exit 0 when that holds, 1 when it doesn't, 2
#   when it couldn't tell. It downloads one jar, and
#   compares no SHA-256: the release's check does that.
# onnxruntime-central.sh pins <maven repository>
#   The artifact.sha256.<platform> lines for the jars at artifact.version in a local Maven repository (the release's
#   signed one, after it built them), for the commit that records them.
#
# Needs curl, unzip and sha256sum (or shasum). ONNXRUNTIME_PROPERTIES, ON_CENTRAL (a script answering as
# .github/scripts/on-central.sh does) and CENTRAL_REPOS (space-separated repository URLs to download from) are for the test.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
props=${ONNXRUNTIME_PROPERTIES:-$here/../native/onnxruntime/onnxruntime.properties}
on_central=${ON_CENTRAL:-$here/../.github/scripts/on-central.sh}
repos=${CENTRAL_REPOS:-https://repo1.maven.org/maven2 https://repo.maven.apache.org/maven2}

get() { awk -v k="$1" 'index($0, k "=") == 1 { print substr($0, length(k) + 2) }' "$props"; }
sha256() { if command -v sha256sum > /dev/null; then sha256sum | cut -d' ' -f1; else shasum -a 256 | cut -d' ' -f1; fi; }
lib_of() { case $1 in macos-*) echo "org/fornax4j/natives/$1/libonnxruntime.dylib" ;; *) echo "org/fornax4j/natives/$1/libonnxruntime.so" ;; esac; }
# the SHA-256 of the library in a jar; fails (pipefail: unzip's status) when the jar has none
lib_sha() { unzip -p "$1" "$(lib_of "$2")" 2> /dev/null | sha256; }

[ -f "$props" ] || { echo "no $props"; exit 2; }
v=$(get artifact.version)
[ -n "$v" ] || { echo "$props has no artifact.version"; exit 2; }
read -ra platforms <<< "$(get platforms | tr ',' ' ')"
[ "${#platforms[@]}" -gt 0 ] || { echo "$props has no platforms"; exit 2; }

case ${1:-} in
  pins)
    repo=${2:?usage: onnxruntime-central.sh pins <maven repository>}
    for p in "${platforms[@]}"; do
      jar="$repo/org/fornax4j/fornax-onnxruntime-$p/$v/fornax-onnxruntime-$p-$v.jar"
      [ -f "$jar" ] || { echo "no $jar" >&2; exit 1; }
      sha=$(lib_sha "$jar" "$p") || { echo "$jar has no $(lib_of "$p")" >&2; exit 1; }
      echo "artifact.sha256.$p=$sha"
    done
    exit 0 ;;
  check | inputs) ;;
  *) echo "usage: onnxruntime-central.sh check | inputs | pins <maven repository>"; exit 2 ;;
esac

tmp=$(mktemp -d) || exit 2; trap 'rm -rf "${tmp:?}"' EXIT
fail=0
problem() { echo "::error::fornax-onnxruntime-$p $v on Maven Central $1"; fail=1; }
# whether fornax-onnxruntime-$p is on Central at artifact.version: 0 there, 1 not; exits 2 when it couldn't tell
is_on_central() {
  local rc=0; "$on_central" org.fornax4j "fornax-onnxruntime-$p" "$v" || rc=$?
  case $rc in
    0 | 1) return $rc ;;
    *) echo "::error::couldn't tell whether fornax-onnxruntime-$p $v is on Maven Central; run it again"; exit 2 ;;
  esac
}
# fornax-onnxruntime-$p's jar from Central, into $tmp/$p.jar; exits 2 when it couldn't
download() {
  local path="org/fornax4j/fornax-onnxruntime-$p/$v/fornax-onnxruntime-$p-$v.jar" r
  for r in $repos; do
    curl -sSfL --retry 4 --retry-delay 15 --max-time 300 -o "$tmp/$p.jar" "$r/$path" 2> /dev/null && return 0
  done
  echo "::error::couldn't download $path; run it again"; exit 2
}
# a problem for each line of $tmp/$p.jar's SOURCE.txt that isn't the pinned version, repository, commit and inputs
check_source() {
  local source line k
  source=$(unzip -p "$tmp/$p.jar" META-INF/onnxruntime/SOURCE.txt 2> /dev/null)
  [[ $(head -1 <<< "$source") == "ONNX Runtime $(get version),"* ]] || problem "isn't ONNX Runtime $(get version): its SOURCE.txt starts '$(head -1 <<< "$source")'"
  for k in repository:source.repository commit:source.commit inputs:artifact.inputs; do
    line="${k%%:*}: $(get "${k#*:}")"
    grep -qxF "$line" <<< "$source" || problem "wasn't built from these inputs: its SOURCE.txt has no '$line' (raise artifact.version)"
  done
}

if [ "$1" = inputs ]; then
  p=${platforms[0]}
  if ! is_on_central; then
    # as check: pins beside a version Central hasn't got were left from an earlier one, and the release would stop
    if grep -q '^artifact\.sha256\.' "$props"; then
      echo "::error::onnxruntime.properties pins artifact.sha256 lines, but Maven Central has no jars at artifact.version $v: delete those lines, which are for an earlier version"
      exit 1
    fi
    echo "fornax-onnxruntime-$p $v isn't on Maven Central: nothing to compare these inputs with."; exit 0
  fi
  download
  check_source
  [ "$fail" = 0 ] || exit 1
  echo "fornax-onnxruntime-$p $v on Maven Central was built from these inputs."
  exit 0
fi

output() { echo "on_central=$1"; [ -z "${GITHUB_OUTPUT:-}" ] || echo "on_central=$1" >> "$GITHUB_OUTPUT"; }
there=() missing=()
for p in "${platforms[@]}"; do
  if is_on_central; then there+=("$p"); else missing+=("$p"); fi
done
pinned=$(grep -c '^artifact\.sha256\.' "$props")

if [ "${#there[@]}" = 0 ]; then
  # Pins beside a version Central hasn't got were recorded for an earlier one, and left when it was bumped.
  if [ "$pinned" != 0 ]; then
    echo "::error::onnxruntime.properties pins artifact.sha256 lines, but Maven Central has no jars at artifact.version $v: delete those lines, which are for an earlier version"
    exit 1
  fi
  echo "fornax-onnxruntime-* $v isn't on Maven Central: this release builds it from source and publishes it."
  echo "Then record the lines it prints (RELEASING.md)."
  output false
  exit 0
fi
if [ "${#missing[@]}" != 0 ]; then
  # Central takes a release as one deployment, so this is a platform added without a new artifact.version.
  echo "::error::Maven Central has fornax-onnxruntime $v for ${there[*]} but not for ${missing[*]}: raise artifact.version"
  exit 1
fi

for p in "${platforms[@]}"; do
  download
  sha=$(lib_sha "$tmp/$p.jar" "$p") || { problem "has no $(lib_of "$p")"; continue; }
  pin=$(get "artifact.sha256.$p")
  if [ -z "$pin" ]; then
    problem "has library SHA-256 $sha, and onnxruntime.properties pins none: record artifact.sha256.$p as the release that published it printed it (RELEASING.md), after checking it is $sha"
  elif [ "$sha" != "$pin" ]; then
    problem "has library SHA-256 $sha, not the pinned $pin"
  fi
  check_source
done
[ "$fail" = 0 ] || exit 1
echo "fornax-onnxruntime-* $v is on Maven Central for ${platforms[*]}, and each is the jar pinned here: this release doesn't build or publish it."
output true
