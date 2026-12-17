#!/usr/bin/env bash
# Whether Fornax's latest release is out everywhere (RELEASING.md): Fornax Studio's latest release is that version, with
# its downloads, and the JBang catalog and the skills plugin on main name it; and, once a release has published the
# engines' natives jars, main pins them (native/natives.properties' artifact.sha256 lines, without which the next release
# stops, #795). Exits 0 when all do, or while the release
# is less than a day old (GRACE_HOURS, 24); 1 when something is behind; 2 when it couldn't check. Reads only; needs curl and jq.
# GITHUB_TOKEN, when set, is for the API's rate limit. RELEASE_TRAIN_API and RELEASE_TRAIN_RAW are for the test.
set -uo pipefail
api=${RELEASE_TRAIN_API:-https://api.github.com}
raw=${RELEASE_TRAIN_RAW:-https://raw.githubusercontent.com}
couldnt() { echo "Couldn't check: $1"; exit 2; }
fetch() { curl -sSfL --retry 3 --max-time 30 "$@"; }
github() { fetch ${GITHUB_TOKEN:+-H "Authorization: Bearer $GITHUB_TOKEN"} "$api/repos/$1/releases/latest"; }

fornax=$(github liberation-data/fornax4j) || couldnt "GitHub didn't answer for Fornax's latest release"
tag=$(jq -er .tag_name <<< "$fornax") && age=$(jq -er '((now - (.published_at | fromdateiso8601)) / 3600) | floor' <<< "$fornax") \
    || couldnt "Fornax's latest release isn't as expected"
studio=$(github liberation-data/fornax-studio) || couldnt "GitHub didn't answer for Studio's latest release"
has=$(jq -er .tag_name <<< "$studio") || couldnt "Studio's latest release isn't as expected"
catalog=$(fetch "$raw/fornax4j/jbang-catalog/HEAD/jbang-catalog.json") || couldnt "the JBang catalog didn't download"
# every alias's script-ref, as release.yml checks them
names=$(jq -er '[.aliases[] | ."script-ref" // "nothing" | ltrimstr("org.fornax4j:fornax-cli:")] | unique | join(" ")' <<< "$catalog") \
    || couldnt "the JBang catalog isn't as expected"
pin=$(fetch "$raw/liberation-data/fornax4j/HEAD/plugins/fornax4j/scripts/fornax") || couldnt "the skills plugin's script didn't download"
pin=$(sed -n 's/^VERSION=${FORNAX_SKILLS_VERSION:-\([0-9][0-9.]*\)}$/\1/p' <<< "$pin"); [ -n "$pin" ] || couldnt "the skills plugin's script isn't as expected"
natives=$(fetch "$raw/liberation-data/fornax4j/HEAD/native/natives.properties") || couldnt "natives.properties didn't download"
nv=$(sed -n 's/^artifact\.version=//p' <<< "$natives"); [ -n "$nv" ] || couldnt "natives.properties has no artifact.version"

behind=()
[ "$has" = "$tag" ] || behind+=("Fornax4j Studio's latest release is $has")
for kind in deb rpm dmg zip; do
  jq -e --arg k ".$kind" 'any(.assets[]?; .state == "uploaded" and (.name | endswith($k)))' <<< "$studio" > /dev/null || behind+=("Studio $has has no .$kind")
done
[ "v$names" = "$tag" ] || behind+=("the JBang catalog names ${names:-no version}")
[ "v$pin" = "$tag" ] || behind+=("the skills plugin names $pin")
# natives at this release or an earlier one were published by it: their pins belong on main (RELEASING.md)
if [ "$(printf '%s\n' "$nv" "${tag#v}" | sort -V | tail -1)" = "${tag#v}" ] && ! grep -q '^artifact\.sha256\.' <<< "$natives"; then
  behind+=("native/natives.properties pins no artifact.sha256 lines for the natives $nv")
fi

if [ ${#behind[@]} = 0 ]; then echo "Fornax $tag: Studio, the JBang catalog and the skills plugin are on it, and its natives are pinned."; exit 0; fi
echo "Fornax's latest release is $tag, $age hours old. Not on it:"
printf '  %s\n' "${behind[@]}"
if [ "$age" -lt "${GRACE_HOURS:-24}" ]; then echo "It is still under way; this fails after ${GRACE_HOURS:-24} hours."; exit 0; fi
exit 1
