#!/usr/bin/env bash
# release-manifest.sh <dist dir> <version> [<released>]: writes <dist dir>/manifest.json, the release manifest the
# sharing spec describes (website/src/content/docs/docs/sharing.md, "The release manifest", #1378), for the fornax-cli
# downloads in <dist dir>. The release's publish job runs it once it has built them, then signs the manifest with
# minisign; release-assets attaches both to the GitHub release.
#
# Each fornax-cli-<version>-<platform>.zip in <dist dir> is one entry of `platforms`, keyed by <platform> as the zip
# names it (linux-x86_64-vulkan, macos-aarch64-metal): its download URL on the release, its size, its unzipped size
# (installedSize), its SHA-256, and the URL of its .minisig. `line` is 0.y before 1.0 and the major version from 1.0,
# as CompatibilityLine.of says. `minimumClient`, the oldest fornax-api that reads this manifest, is this release itself
# until an older one can. `released` is now in UTC, or <released> (for the test). Needs jq, unzip and sha256sum.
# Exit 0 written, 1 refused (the reason said), 64 usage.
set -euo pipefail

usage() { echo "usage: release-manifest.sh <dist dir> <version> [<released>]" >&2; exit 64; }
fail() { echo "::error::$*" >&2; exit 1; }
[ $# -ge 2 ] && [ $# -le 3 ] || usage
dist=$1 version=$2 released=${3:-$(date -u +%Y-%m-%dT%H:%M:%SZ)}

[ -d "$dist" ] || fail "no folder $dist"
# a version CompatibilityLine.of reads, so the line is the one a client works out: no leading zeros, a -suffix alone
[[ $version =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-[0-9A-Za-z.-]+)?$ ]] || fail "not a version: $version"
if [ "${BASH_REMATCH[1]}" = 0 ]; then line="0.${BASH_REMATCH[2]}"; else line=${BASH_REMATCH[1]}; fi
[[ $released =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]] || fail "not a UTC time: $released"
base="https://github.com/liberation-data/fornax4j/releases/download/v$version"

# One JSON object a line, {"key": {...}}, for each zip; jq joins them.
entries=()
shopt -s nullglob
for zip in "$dist/fornax-cli-$version-"*.zip; do
  name=${zip##*/}
  platform=${name#"fornax-cli-$version-"}; platform=${platform%.zip}
  [[ $platform =~ ^[a-z0-9]+-[a-z0-9_]+-[a-z0-9]+$ ]] || fail "$name names no <os>-<arch>-<backend> platform"
  size=$(wc -c < "$zip" | tr -d ' ')
  # unzip -Zt's last line: "<n> files, <bytes> bytes uncompressed, <bytes> bytes compressed: ..."; a file that isn't a
  # zip fails unzip, and is refused below, saying so
  installed=$(unzip -Zt "$zip" 2> /dev/null | sed -n 's/^[0-9]* files\{0,1\}, \([0-9]*\) bytes uncompressed.*/\1/p') \
    || installed=
  [[ $installed =~ ^[1-9][0-9]*$ ]] || fail "couldn't read $name's unzipped size"
  sha=$(sha256sum "$zip" | cut -d' ' -f1)
  entries+=("$(jq -cn --arg p "$platform" --arg url "$base/$name" --argjson size "$size" \
      --argjson installed "$installed" --arg sha "$sha" \
      '{($p): {url: $url, size: $size, installedSize: $installed, sha256: $sha, signature: ($url + ".minisig")}}')")
done
[ ${#entries[@]} -gt 0 ] || fail "no fornax-cli-$version-*.zip in $dist"

printf '%s\n' "${entries[@]}" | jq -s --arg version "$version" --arg line "$line" --arg released "$released" \
    '{format: 1, version: $version, line: $line, released: $released, minimumClient: $version, platforms: add}' \
    > "$dist/manifest.json.tmp"
mv "$dist/manifest.json.tmp" "$dist/manifest.json"
cat "$dist/manifest.json"
