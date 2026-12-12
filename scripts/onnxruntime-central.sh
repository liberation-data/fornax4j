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
#   For a pull request that changes the inputs or the pins (the onnxruntime workflow): check's every test, so that what
#   passes the pull request doesn't stop the release after the tag (a version Central has from other inputs, a pin
#   missing, unlike Central's jar or left from an earlier version, a platform added without a new version). The same
#   exits, without on_central: it downloads each jar Central has at artifact.version.
# onnxruntime-central.sh pins <maven repository>
#   The artifact.sha256.<platform> lines for the jars at artifact.version in a local Maven repository (the release's
#   signed one, after it built them), for the commit that records them.
#
# Asks Central as little as it can: when every platform is pinned, a release published them, so it downloads each jar
# with one GET and asks whether it is there only when that fails; else one HEAD each (on-central.sh). Its probes and
# downloads share one budget of 20 minutes, which fits the job's limit; past it, exit 2.
#
# Needs curl, unzip and sha256sum (or shasum). ONNXRUNTIME_PROPERTIES, ON_CENTRAL (a script answering as
# .github/scripts/on-central.sh does), CENTRAL_REPO (the repository URL to download from) and CENTRAL_BUDGET (the
# budget, in seconds) are for the test.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
props=${ONNXRUNTIME_PROPERTIES:-$here/../native/onnxruntime/onnxruntime.properties}
on_central=${ON_CENTRAL:-$here/../.github/scripts/on-central.sh}
repo=${CENTRAL_REPO:-https://repo1.maven.org/maven2}
deadline=$(( $(date +%s) + ${CENTRAL_BUDGET:-1200} ))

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
  check | inputs) mode=$1 ;;
  *) echo "usage: onnxruntime-central.sh check | inputs | pins <maven repository>"; exit 2 ;;
esac

tmp=$(mktemp -d) || exit 2; trap 'rm -rf "${tmp:?}"' EXIT
fail=0
problem() { echo "::error::fornax-onnxruntime-$p $v on Maven Central $1"; fail=1; }
# the seconds left of the budget; exits 2 when none are
left() {
  local s=$(( deadline - $(date +%s) ))
  (( s > 0 )) || { echo "::error::Maven Central kept us waiting past this check's budget; run it again" >&2; exit 2; }
  echo "$s"
}
# whether fornax-onnxruntime-$p is on Central at artifact.version: 0 there, 1 not; exits 2 when it couldn't tell
is_on_central() {
  local rc=0 s; s=$(left) || exit 2
  ON_CENTRAL_BUDGET=$s "$on_central" org.fornax4j "fornax-onnxruntime-$p" "$v" || rc=$?
  case $rc in
    0 | 1) return $rc ;;
    *) echo "::error::couldn't tell whether fornax-onnxruntime-$p $v is on Maven Central; run it again"; exit 2 ;;
  esac
}
# fornax-onnxruntime-$p's jar from Central, into $tmp/$p.jar: 0 when it could, else 1
fetch() {
  local s
  [ -f "$tmp/$p.jar" ] && return 0
  s=$(left) || exit 2
  # curl's own retries on a throttle (429, 503, ...): the same host, after Retry-After when given, else a doubling
  # backoff; at most 7 of them within what is left of the budget. Never another host or route to Central instead.
  curl -sSfL --retry 7 --retry-max-time "$s" --max-time "$s" -o "$tmp/$p.jar" \
      "$repo/org/fornax4j/fornax-onnxruntime-$p/$v/fornax-onnxruntime-$p-$v.jar" 2> /dev/null && return 0
  rm -f "$tmp/$p.jar"; return 1
}
# as fetch, but exits 2 when it couldn't
download() { fetch || { echo "::error::couldn't download fornax-onnxruntime-$p $v; run it again"; exit 2; }; }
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

# check decides the release; inputs, on a pull request, decides nothing
output() { [ "$mode" = check ] || return 0; echo "on_central=$1"; [ -z "${GITHUB_OUTPUT:-}" ] || echo "on_central=$1" >> "$GITHUB_OUTPUT"; }
pinned=$(grep -c '^artifact\.sha256\.' "$props")
all_pinned=true
for p in "${platforms[@]}"; do [ -n "$(get "artifact.sha256.$p")" ] || all_pinned=false; done
there=() missing=()
for p in "${platforms[@]}"; do
  # pinned: the jar is wanted anyway, and is most likely there; a GET that fails asks whether it is, so that a 404
  # still reads as not there, and anything else as couldn't tell
  if $all_pinned && fetch; then there+=("$p")
  elif is_on_central; then
    $all_pinned && { echo "::error::couldn't download fornax-onnxruntime-$p $v, though Maven Central has it; run it again"; exit 2; }
    there+=("$p")
  else missing+=("$p"); fi
done

if [ "${#there[@]}" = 0 ]; then
  # Pins beside a version Central hasn't got were recorded for an earlier one, and left when it was bumped.
  if [ "$pinned" != 0 ]; then
    echo "::error::onnxruntime.properties pins artifact.sha256 lines, but Maven Central has no jars at artifact.version $v: delete those lines, which are for an earlier version"
    exit 1
  fi
  echo "fornax-onnxruntime-* $v isn't on Maven Central: the release builds it from source and publishes it."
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
echo "fornax-onnxruntime-* $v is on Maven Central for ${platforms[*]}, and each is the jar pinned here: the release doesn't build or publish it."
output true
