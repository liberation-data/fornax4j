#!/usr/bin/env bash
# release-manifest.sh on a made-up release folder (#1378): the manifest has the spec's fields, an entry per fornax-cli
# zip keyed by its platform, with the zip's URL, size, unzipped size, SHA-256 and signature URL; 0.y is the line before
# 1.0 and the major version from 1.0; the docs and SHA256SUMS beside the zips are left out; no zip, a zip that names no
# platform or can't be read, a bad version or time are refused; and arguments it can't take are a usage error.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
fail() { echo "FAILED: $*"; exit 1; }
script=$here/release-manifest.sh
# expect STATUS TEXT ARGS...: release-manifest.sh ARGS exits STATUS and says TEXT
expect() {
  local want=$1 text=$2 got=0 out; shift 2
  out=$("$script" "$@" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || fail "release-manifest.sh $*: expected $want and '$text', got $got: $out"
}
# mkzip ZIP: a zip in $d/dist of two files, 1000 and 234 bytes
mkzip() {
  rm -rf "$d/content"; mkdir -p "$d/content/bin"
  head -c 1000 /dev/zero > "$d/content/bin/fornax"; head -c 234 /dev/zero > "$d/content/README"
  (cd "$d/content" && zip -qrX "$d/dist/$1" .)
}

mkdir -p "$d/dist"
mkzip fornax-cli-0.4.10-linux-x86_64-vulkan.zip
mkzip fornax-cli-0.4.10-macos-aarch64-metal.zip
printf 'docs' > "$d/dist/fornax4j-docs-0.4.10.zip"
printf 'sums' > "$d/dist/SHA256SUMS"
# a rerun's signatures and checksums beside the zips aren't platforms
printf 'sig' > "$d/dist/fornax-cli-0.4.10-linux-x86_64-vulkan.zip.minisig"
printf 'sum' > "$d/dist/fornax-cli-0.4.10-linux-x86_64-vulkan.zip.sha256"
expect 0 '"format": 1' "$d/dist" 0.4.10 2027-01-08T10:00:00Z
m=$d/dist/manifest.json
url=https://github.com/liberation-data/fornax4j/releases/download/v0.4.10
[ "$(jq -c 'del(.platforms)' "$m")" = '{"format":1,"version":"0.4.10","line":"0.4","released":"2027-01-08T10:00:00Z","minimumClient":"0.4.10"}' ] \
  || fail "the manifest's fields: $(cat "$m")"
[ "$(jq -r '.platforms | keys | join(" ")' "$m")" = "linux-x86_64-vulkan macos-aarch64-metal" ] || fail "the platforms: $(cat "$m")"
for p in linux-x86_64-vulkan macos-aarch64-metal; do
  z=$d/dist/fornax-cli-0.4.10-$p.zip
  want=$(jq -cn --arg u "$url/fornax-cli-0.4.10-$p.zip" --argjson s "$(wc -c < "$z" | tr -d ' ')" \
      --arg h "$(sha256sum "$z" | cut -d' ' -f1)" \
      '{url: $u, size: $s, installedSize: 1234, sha256: $h, signature: ($u + ".minisig")}')
  [ "$(jq -c --arg p "$p" '.platforms[$p]' "$m")" = "$want" ] || fail "$p's entry: $(jq -c --arg p "$p" '.platforms[$p]' "$m"), not $want"
done
[ ! -e "$m.tmp" ] || fail "manifest.json.tmp left behind"

# the line from 1.0 is the major version; released defaults to now, in UTC
mkdir "$d/one"; mv "$d/dist/fornax-cli-0.4.10-linux-x86_64-vulkan.zip" "$d/one/fornax-cli-1.2.3-rc1-linux-x86_64-vulkan.zip"
expect 0 '"line": "1"' "$d/one" 1.2.3-rc1
jq -e '.released | test("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$")' "$d/one/manifest.json" > /dev/null \
  || fail "released isn't a UTC time: $(cat "$d/one/manifest.json")"

# refused
expect 1 "no fornax-cli-0.4.11-*.zip in" "$d/dist" 0.4.11
expect 1 "not a version: 0.4" "$d/dist" 0.4
# ... nor one CompatibilityLine.of can't read, whose line a client wouldn't work out the same
expect 1 "not a version: 0.04.10" "$d/dist" 0.04.10
expect 1 "not a version: 01.4.10" "$d/dist" 01.4.10
expect 1 "not a version: 0.4.10.1" "$d/dist" 0.4.10.1
expect 1 "not a UTC time: yesterday" "$d/dist" 0.4.10 yesterday
mkdir "$d/odd"; printf 'x' > "$d/odd/fornax-cli-0.4.10-linux.zip"
expect 1 "fornax-cli-0.4.10-linux.zip names no <os>-<arch>-<backend> platform" "$d/odd" 0.4.10
# ... a zip unzip can't read, or one with nothing in it
mkdir "$d/broken"; printf 'x' > "$d/broken/fornax-cli-0.4.10-linux-x86_64-vulkan.zip"
expect 1 "couldn't read fornax-cli-0.4.10-linux-x86_64-vulkan.zip's unzipped size" "$d/broken" 0.4.10
mkdir "$d/empty"; : > "$d/empty/e"; (cd "$d/empty" && zip -q fornax-cli-0.4.10-linux-x86_64-vulkan.zip e)
expect 1 "couldn't read fornax-cli-0.4.10-linux-x86_64-vulkan.zip's unzipped size" "$d/empty" 0.4.10
expect 1 "no folder $d/none" "$d/none" 0.4.10
expect 64 "usage" "$d/dist"
expect 64 "usage" "$d/dist" 0.4.10 2027-01-08T10:00:00Z extra
echo "release-manifest.sh: all checks passed"
