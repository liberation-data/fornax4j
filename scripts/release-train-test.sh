#!/usr/bin/env bash
# release-train.sh against releases made up here (file: URLs): each thing that can be behind, the day's grace, and what
# can't be checked.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
F=$d/repos/liberation-data/fornax4j/releases; S=$d/repos/liberation-data/fornax-studio/releases; C=$d/fornax4j/jbang-catalog/HEAD
P=$d/liberation-data/fornax4j/HEAD/plugins/fornax4j/scripts; N=$d/liberation-data/fornax4j/HEAD/native
mkdir -p "$F" "$S" "$C" "$P" "$N"
ago() { jq -rn --argjson h "$1" '(now - $h * 3600) | floor | todateiso8601'; }
release() { jq -n --arg t "$1" --arg at "$(ago "$2")" --args '{tag_name: $t, published_at: $at, assets: [$ARGS.positional[] | {name: ., state: "uploaded"}]}' -- "${@:3}"; }
all=(a.deb a.rpm a.dmg a.zip)
catalog() { jq -n --args '{aliases: ($ARGS.positional | to_entries | map({key: "a\(.key)", value: {"script-ref": .value}}) | from_entries)}' -- "$@" > "$C/jbang-catalog.json"; }
plugin() { echo "VERSION=\${FORNAX_SKILLS_VERSION:-$1}" > "$P/fornax"; }
natives() { printf 'artifact.version=%s\n' "$1" > "$N/natives.properties"; [ -z "${2:-}" ] || echo "artifact.sha256.linux-x86_64-vulkan=$2" >> "$N/natives.properties"; }
set_up() { natives 1.2.3 abc; plugin 1.2.3; release v1.2.3 "${1:-25}" > "$F/latest"; release v1.2.3 1 "${all[@]}" > "$S/latest"; catalog org.fornax4j:fornax-cli:1.2.3{,}; }
expect() {
  local want=$1 text=$2 got=0 out
  out=$(RELEASE_TRAIN_API=file://$d RELEASE_TRAIN_RAW=file://$d "$here/release-train.sh" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: expected $want and '$text', got $got: $out"; exit 1; }
}
set_up; expect 0 "Studio, the JBang catalog and the skills plugin are on it"
release v1.2.2 900 "${all[@]}" > "$S/latest"; expect 1 "latest release is v1.2.2"
set_up 23; release v1.2.2 900 "${all[@]}" > "$S/latest"; expect 0 "still under way"
for k in 0 1 2 3; do set_up; some=("${all[@]}"); unset "some[$k]"; release v1.2.3 1 "${some[@]}" > "$S/latest"; expect 1 "has no .${all[$k]#a.}"; done
set_up; release v1.2.3 1 > "$S/latest"; expect 1 "has no .deb"
set_up; release v1.2.3 1 a.deb a.rpm a.dmg.blockmap a.zip > "$S/latest"; expect 1 "has no .dmg"
set_up; catalog org.fornax4j:fornax-cli:1.2.2; expect 1 "catalog names 1.2.2"
catalog org.fornax4j:fornax-cli:1.2.{2,3}; expect 1 "catalog names 1.2.2 1.2.3"
# an alias that doesn't run the release, beside one that does
catalog org.fornax4j:fornax-cli{:1.2.3,}; expect 1 "catalog names 1.2.3 org.fornax4j:fornax-cli"
echo '{"aliases": {"a": {"script-ref": "org.fornax4j:fornax-cli:1.2.3"}, "b": {}}}' > "$C/jbang-catalog.json"; expect 1 "catalog names 1.2.3 nothing"
catalog; expect 1 "names no version"
# in the day's grace too, what isn't a catalog couldn't be checked
for c in '{}' '<html>' ''; do set_up 1; echo "$c" > "$C/jbang-catalog.json"; expect 2 "JBang catalog isn't as expected"; done
# an upload that broke off: GitHub lists the asset, but can't serve it
set_up; jq '(.assets[] | select(.name == "a.dmg")).state = "starter"' "$S/latest" > "$d/broken"; mv "$d/broken" "$S/latest"; expect 1 "has no .dmg"
set_up 24; catalog org.fornax4j:fornax-cli:1.2.2; expect 1 "24 hours old"
GRACE_HOURS=48 expect 0 "fails after 48 hours"
set_up; plugin 1.2.2; expect 1 "skills plugin names 1.2.2"
set_up 23; plugin 1.2.2; expect 0 "still under way"
set_up; plugin ''; expect 2 "skills plugin's script isn't as expected"
set_up; rm "$P/fornax"; expect 2 "skills plugin's script didn't download"
# the script that is here is one it can read
set_up; cp "$here/../plugins/fornax4j/scripts/fornax" "$P/fornax"; v=$(sed -n 's/^VERSION=.*:-\(.*\)}$/\1/p' "$P/fornax")
release "v$v" 25 > "$F/latest"; release "v$v" 1 "${all[@]}" > "$S/latest"; catalog "org.fornax4j:fornax-cli:$v"; expect 0 "are on it"
# the token goes to the API, and to nothing else
mkdir "$d/bin"; printf '#!/bin/sh\necho "$@" >> "%s"; exec "%s" "$@"\n' "$d/curls" "$(command -v curl)" > "$d/bin/curl"; chmod +x "$d/bin/curl"
set_up; PATH=$d/bin:$PATH GITHUB_TOKEN=fake expect 0 "are on it"
[ "$(grep 'Authorization: Bearer fake' "$d/curls" | grep -c '/releases/latest')" = 2 ] && [ "$(grep -c fake "$d/curls")" = 2 ] \
    || { echo "FAILED: the token: $(cat "$d/curls")"; exit 1; }
set_up; rm "$C/jbang-catalog.json"; expect 2 "Couldn't check"
set_up; echo '{}' > "$F/latest"; expect 2 "isn't as expected"
set_up; rm "$S/latest"; expect 2 "Couldn't check"
set_up; echo '{}' > "$S/latest"; expect 2 "Studio's latest release isn't as expected"
set_up; rm "$F/latest"; expect 2 "GitHub didn't answer for Fornax"
# the natives: pinned once a release at or after their version has published them; not before
set_up; natives 1.2.3; expect 1 "pins no artifact.sha256 lines for the natives 1.2.3"
set_up; natives 1.2.0; expect 1 "for the natives 1.2.0"
set_up; natives 1.2.10; expect 0 "its natives are pinned"
set_up; natives 1.2.0 abc; expect 0 "are on it"
set_up; echo 'platforms=x' > "$N/natives.properties"; expect 2 "has no artifact.version"
set_up; rm "$N/natives.properties"; expect 2 "natives.properties didn't download"
echo "release-train.sh: all pass"
