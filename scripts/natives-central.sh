#!/usr/bin/env bash
# The natives jars are each published at a version of their own, and only when Maven Central hasn't got it: ONNX
# Runtime's org.fornax4j:fornax-onnxruntime-<platform> (#793), ffmpeg's org.fornax4j:fornax-ffmpeg-<platform> (#894) and
# the engines' org.fornax4j:fornax-natives-<platform> (#795), at artifact.version in native/onnxruntime/onnxruntime.properties,
# native/ffmpeg/ffmpeg.properties or native/natives.properties. <natives> below is onnxruntime, ffmpeg or natives.
#
# natives-central.sh <natives> check
#   Whether the release builds and publishes them, or takes the ones Central has. Exit 0 with on_central=false when
#   Central has none of them at artifact.version: the release builds them from source and publishes them. Exit 0 with
#   on_central=true when it has all of them, and each is the jar these inputs make: its libraries have the SHA-256
#   pinned as artifact.sha256.<platform>, and its SOURCE.txt names the pinned version, repository, commit and inputs
#   hash. Exit 1 when they differ, or some are there and some not, or a pin is missing or left from an earlier version:
#   the release stops, since it can neither publish that version again nor ship jars unlike what this commit pins.
#   Exit 2 when it couldn't tell. on_central=... goes to $GITHUB_OUTPUT too, when that is set.
# natives-central.sh <natives> portal
#   The release's step before check, the only one with the Central Portal token: asks the Portal whether it has
#   published each platform's jar at artifact.version (.github/scripts/central.sh published), and answers as that does:
#   answer=yes (all), no (none) or mixed, to $GITHUB_OUTPUT. Downloads nothing; exits non-zero when it can't tell, and
#   check then asks repo1.maven.org alone.
# natives-central.sh <natives> inputs
#   For a pull request that changes the inputs or the pins (the onnxruntime or ffmpeg workflow): check's every test, so
#   that what passes the pull request doesn't stop the release after the tag (a version Central has from other inputs, a
#   pin missing, unlike Central's jar or left from an earlier version, a platform added without a new version). The same
#   exits, without on_central: it downloads each jar Central has at artifact.version.
# natives-central.sh <natives> pins <maven repository>
#   The artifact.sha256.<platform> lines for the jars at artifact.version in a local Maven repository (the release's
#   signed one, after it built them), for the commit that records them.
#
# A pin is the SHA-256 of the jar's libraries, the files under org/fornax4j/natives/<platform>/: of the library itself
# when there is one (ONNX Runtime's), and of the list sha256sum makes of them, sorted by name, when there are several
# (ffmpeg's four, fornax-av's shim and on Linux fornax-av-sandbox, and their ffmpeg.sha256). The jar must hold its one library that is always there
# (libonnxruntime; the shim, libfornax_av). The engines' jars hold their libraries packed (natives.tar.xz), with the list
# of their SHA-256s that unpacking checks them by (natives.sha256): their pin is that list's SHA-256.
#
# check and inputs ask repo1.maven.org with one GET of each jar (.github/scripts/central.sh fetch): the jar is wanted
# when it is there, and a plain 404 says it isn't. With PORTAL_ANSWER (portal's answer, from the step before; check
# only) they ask the Portal's word instead: no is none there, and nothing is downloaded; yes is all there, and each
# is downloaded, a 404 then being couldn't tell (repo1 doesn't serve it yet); mixed stops the release. Empty: the
# Portal couldn't tell, and repo1 decides alone (#1126). Downloads share one budget of 20 minutes, which fits the job's
# limit, and wait out repo1's 429s within it: Retry-After when given, else gaps growing to 3 minutes. A 429 to the end
# is exit 2, never "not there". No step that runs this with check or inputs has the Portal token.
#
# Needs curl, jq, unzip and sha256sum (or shasum). NATIVES_PROPERTIES (in place of the properties file) and
# CENTRAL_BUDGET (the budget, in seconds) are for the test; REPO1_URL passes to central.sh.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
natives=${1:-}
case $natives in
  onnxruntime) title="ONNX Runtime" ;;
  ffmpeg) title=FFmpeg ;;
  natives) title="Fornax4j natives" ;;
  *) echo "usage: natives-central.sh onnxruntime|ffmpeg|natives check | portal | inputs | pins <maven repository>"; exit 2 ;;
esac
shift
artifact=fornax-$natives
if [ "$natives" = natives ]; then props=${NATIVES_PROPERTIES:-$here/../native/natives.properties}
else props=${NATIVES_PROPERTIES:-$here/../native/$natives/$natives.properties}; fi
central=$here/../.github/scripts/central.sh
budget=${CENTRAL_BUDGET:-1200}
[[ $budget =~ ^[0-9]{1,6}$ ]] || { echo "::error::CENTRAL_BUDGET must be a whole number of seconds"; exit 2; }
deadline=$(( $(date +%s) + 10#$budget ))

get() { awk -v k="$1" 'index($0, k "=") == 1 { print substr($0, length(k) + 2) }' "$props"; }
sha256() { if command -v sha256sum > /dev/null; then sha256sum | cut -d' ' -f1; else shasum -a 256 | cut -d' ' -f1; fi; }
# the library every jar of these natives holds, for a platform
lib_of() {
  local ext=so; case $1 in macos-*) ext=dylib ;; windows-*) ext=dll ;; esac
  case $natives in
    onnxruntime) echo "org/fornax4j/natives/$1/libonnxruntime.$ext" ;;
    ffmpeg) if [ "$ext" = dll ]; then echo "org/fornax4j/natives/$1/fornax_av.dll"; else echo "org/fornax4j/natives/$1/libfornax_av.$ext"; fi ;;
    natives) echo "org/fornax4j/natives/$1/natives.sha256" ;;
  esac
}
# the SHA-256 of a jar's libraries (above); fails when the jar hasn't got the one it always has
lib_sha() {
  local jar=$1 dir="org/fornax4j/natives/$2/" files f
  unzip -Z1 "$jar" "$(lib_of "$2")" > /dev/null 2>&1 || return 1
  if [ "$natives" = natives ]; then unzip -p "$jar" "$(lib_of "$2")" | sha256; return; fi
  files=$(unzip -Z1 "$jar" 2> /dev/null | grep "^${dir}[^/]\{1,\}\$" | LC_ALL=C sort)
  if [ "$(wc -l <<< "$files")" = 1 ]; then unzip -p "$jar" "$files" | sha256; return; fi
  for f in $files; do printf '%s  %s\n' "$(unzip -p "$jar" "$f" | sha256)" "${f#"$dir"}"; done | sha256
}

[ -f "$props" ] || { echo "no $props"; exit 2; }
v=$(get artifact.version)
[ -n "$v" ] || { echo "$props has no artifact.version"; exit 2; }
read -ra platforms <<< "$(get platforms | tr ',' ' ')"
[ "${#platforms[@]}" -gt 0 ] || { echo "$props has no platforms"; exit 2; }

case ${1:-} in
  pins)
    repo=${2:?usage: natives-central.sh <natives> pins <maven repository>}
    for p in "${platforms[@]}"; do
      jar="$repo/org/fornax4j/$artifact-$p/$v/$artifact-$p-$v.jar"
      [ -f "$jar" ] || { echo "no $jar" >&2; exit 1; }
      sha=$(lib_sha "$jar" "$p") || { echo "$jar has no $(lib_of "$p")" >&2; exit 1; }
      echo "artifact.sha256.$p=$sha"
    done
    exit 0 ;;
  portal)
    artifacts=()
    for p in "${platforms[@]}"; do artifacts+=("$artifact-$p"); done
    exec "$central" published org.fornax4j "$v" "${artifacts[@]}" ;;
  check | inputs) mode=$1 ;;
  *) echo "usage: natives-central.sh onnxruntime|ffmpeg|natives check | portal | inputs | pins <maven repository>"; exit 2 ;;
esac

tmp=$(mktemp -d) || exit 2; trap 'rm -rf "${tmp:?}"' EXIT
fail=0
problem() { echo "::error::$artifact-$p $v on Maven Central $1"; fail=1; }
# the seconds left of the budget; exits 2 when none are
left() {
  local s=$(( deadline - $(date +%s) ))
  (( s > 0 )) || { echo "::error::Maven Central kept us waiting past this check's budget; run it again" >&2; exit 2; }
  echo "$s"
}
# $artifact-$p's jar from repo1.maven.org into $tmp/$p.jar (central.sh fetch, which waits out throttling within what is
# left of the budget): 0 fetched, 1 a plain 404; exits 2 when it couldn't tell. Its answer is read from the output
# file it writes, never from its exit.
fetch() {
  local s
  [ -f "$tmp/$p.jar" ] && return 0
  s=$(left) || exit 2
  : > "$tmp/answer"
  GITHUB_OUTPUT=$tmp/answer CENTRAL_BUDGET=$s "$central" fetch org.fornax4j "$artifact-$p" "$v" "$tmp/$p.jar" > /dev/null || true
  case $(cat "$tmp/answer") in
    answer=fetched) [ -f "$tmp/$p.jar" ] || exit 2; return 0 ;;
    answer=absent) return 1 ;;
    *) echo "::error::couldn't tell whether $artifact-$p $v is on Maven Central; run it again"; exit 2 ;;
  esac
}
# a problem for each line of $tmp/$p.jar's SOURCE.txt that isn't the pinned version, repository, commit and inputs
# (the engines' jars: the stamp beside their libraries, naming artifact.version and the inputs hash)
check_source() {
  local source line k keys=(repository:source.repository commit:source.commit inputs:artifact.inputs) first
  if [ "$natives" = natives ]; then
    source=$(unzip -p "$tmp/$p.jar" "org/fornax4j/natives/$p/SOURCE.txt" 2> /dev/null); first="$title $v"; keys=(inputs:artifact.inputs)
  else
    source=$(unzip -p "$tmp/$p.jar" "META-INF/$natives/SOURCE.txt" 2> /dev/null); first="$title $(get version)"
  fi
  [[ $(head -1 <<< "$source") == "$first"[,:]* ]] || problem "isn't $first: its SOURCE.txt starts '$(head -1 <<< "$source")'"
  for k in "${keys[@]}"; do
    line="${k%%:*}: $(get "${k#*:}")"
    grep -qxF "$line" <<< "$source" || problem "wasn't built from these inputs: its SOURCE.txt has no '$line' (raise artifact.version)"
  done
}

# check decides the release; inputs, on a pull request, decides nothing
output() { [ "$mode" = check ] || return 0; echo "on_central=$1"; [ -z "${GITHUB_OUTPUT:-}" ] || echo "on_central=$1" >> "$GITHUB_OUTPUT"; }
pinned=$(grep -c '^artifact\.sha256\.' "$props")
portal_answer=${PORTAL_ANSWER:-}
[ "$mode" = check ] || portal_answer=""
case $portal_answer in
  yes | no | '') ;;
  mixed)
    # Central takes a release as one deployment, so this is a platform added without a new artifact.version.
    echo "::error::The Central Portal has published $artifact $v for some of ${platforms[*]} but not all: raise artifact.version"
    exit 1 ;;
  *) echo "::error::PORTAL_ANSWER is yes, no, mixed or empty"; exit 2 ;;
esac
case $portal_answer in
  yes) echo "The Central Portal says every $artifact-* $v is published" ;;
  no) echo "The Central Portal says no $artifact-* $v is published" ;;
  *) [ "$mode" = inputs ] || echo "The Central Portal couldn't tell: asking repo1.maven.org alone" ;;
esac
there=() missing=()
for p in "${platforms[@]}"; do
  case $portal_answer in
    no) missing+=("$p") ;;
    yes) fetch || { echo "::error::The Central Portal says $artifact-$p $v is published, but repo1.maven.org doesn't serve it yet; run it again"; exit 2; }
         there+=("$p") ;;
    *) if fetch; then there+=("$p"); else missing+=("$p"); fi ;;
  esac
done

if [ "${#there[@]}" = 0 ]; then
  # Pins beside a version Central hasn't got were recorded for an earlier one, and left when it was bumped.
  if [ "$pinned" != 0 ]; then
    echo "::error::$natives.properties pins artifact.sha256 lines, but Maven Central has no jars at artifact.version $v: delete those lines, which are for an earlier version"
    exit 1
  fi
  echo "$artifact-* $v isn't on Maven Central: the release builds it from source and publishes it."
  echo "Then record the lines it prints (RELEASING.md)."
  output false
  exit 0
fi
if [ "${#missing[@]}" != 0 ]; then
  # Central takes a release as one deployment, so this is a platform added without a new artifact.version.
  echo "::error::Maven Central has $artifact $v for ${there[*]} but not for ${missing[*]}: raise artifact.version"
  exit 1
fi

for p in "${platforms[@]}"; do
  [ -f "$tmp/$p.jar" ] || exit 2
  sha=$(lib_sha "$tmp/$p.jar" "$p") || { problem "has no $(lib_of "$p")"; continue; }
  pin=$(get "artifact.sha256.$p")
  if [ -z "$pin" ]; then
    problem "has library SHA-256 $sha, and $natives.properties pins none: record artifact.sha256.$p as the release that published it printed it (RELEASING.md), after checking it is $sha"
  elif [ "$sha" != "$pin" ]; then
    problem "has library SHA-256 $sha, not the pinned $pin"
  fi
  check_source
done
[ "$fail" = 0 ] || exit 1
echo "$artifact-* $v is on Maven Central for ${platforms[*]}, and each is the jar pinned here: the release doesn't build or publish it."
output true
