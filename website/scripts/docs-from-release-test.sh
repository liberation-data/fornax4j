#!/usr/bin/env bash
# docs-from-release.sh against a repository made up here: a page main added or removed since the tag, a docs path only
# main has, the tag's CHANGELOG.md, a shallow clone without the tag, a tag whose docs name another version or two (a
# warning only, saying why, and not for node's own warnings), and, through a fake gh, the newest release by version with
# its docs (past a newer one with only some, a draft and a pre-release, saying so), none, or gh failing.
set -euo pipefail
website=$(cd "$(dirname "$0")/.." && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
o=$d/origin; docs=website/src/content/docs/docs
git init -q -b main "$o"
git -C "$o" config user.email t@example.test; git -C "$o" config user.name t
mkdir -p "$o/website/scripts" "$o/website/src/lib" "$o/$docs" "$o/website/src/data" "$o/website/public"
cp "$website/scripts/docs-from-release.sh" "$website/scripts/docs-markdown.ts" "$o/website/scripts/"
for f in "$website"/src/lib/*.ts; do case $f in *.test.ts) ;; *) cp "$f" "$o/website/src/lib/" ;; esac; done
page() { printf -- '---\ntitle: %s\n---\n`org.fornax4j:fornax-core:%s`\n' "$1" "$2" > "$o/$docs/$1.md"; }
sidebar() { printf "// %s\nexport const sidebar = [{ label: 'Docs', items: ['docs/kept'] }];\n" "$1" > "$o/website/src/sidebar.mjs"; }
config() { printf "// %s\nexport default { description: 'd' };\n" "$1" > "$o/website/astro.config.mjs"; }
commit() { git -C "$o" add -A && git -C "$o" commit -q --allow-empty -m "$1"; }

page kept 1.0.0; page removed-on-main 1.0.0
sidebar tag; config tag; echo tag > "$o/website/src/data/catalog.json"; echo tag > "$o/website/public/install.sh"
echo '## 1.0.0' > "$o/CHANGELOG.md"
commit 'release 1.0.0'; git -C "$o" tag v1.0.0
commit 'release 1.0.1, its docs not frozen'; git -C "$o" tag v1.0.1
page kept 1.0.3; commit 'release 1.0.3, half frozen'; git -C "$o" tag v1.0.3
git -C "$o" rm -q "$docs/removed-on-main.md"; page added-on-main 1.0.0; page kept 1.1.0
mkdir -p "$o/website/public/benchmarks"; echo main > "$o/website/public/benchmarks/only-on-main.png"
sidebar main; config main; echo main > "$o/website/src/data/catalog.json"; echo main > "$o/website/public/landing.css"
printf '## 1.1.0\n\n## 1.0.0\n' > "$o/CHANGELOG.md"
commit main

c=$d/clone
expect() { # <exit status> <text> <docs-from-release.sh's arguments>
  local want=$1 text=$2 got=0; shift 2
  rm -rf "$c" "$d/env"; git clone -q --depth=1 --no-tags "file://$o" "$c"
  out=$(cd "$c" && PATH=$d/bin:$PATH GITHUB_ENV=$d/env website/scripts/docs-from-release.sh "$@" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: $* expected $want and '$text', got $got: $out"; exit 1; }
}
check() { [ "$@" ] || { echo "FAILED: [ $* ] in the clone"; exit 1; }; }

expect 0 "the docs are v1.0.0's" v1.0.0
[[ $out != *::warning::* ]] || { echo "FAILED: a warning for v1.0.0: $out"; exit 1; }
check -f "$c/$docs/removed-on-main.md"; check ! -e "$c/$docs/added-on-main.md"
check "$(grep -o 'core:[0-9.]*' "$c/$docs/kept.md")" = core:1.0.0
check ! -e "$c/website/public/benchmarks"
for f in src/sidebar.mjs src/data/catalog.json public/install.sh; do check "$(cat "$c/website/$f")" = "$(git -C "$o" show "v1.0.0:website/$f")"; done
check "$(cat "$c/CHANGELOG.md")" = '## 1.0.0'
check "$(head -n 1 "$c/website/astro.config.mjs")" = '// main'; check "$(cat "$c/website/public/landing.css")" = main
check -z "$(git -C "$c" diff --cached --name-only)"
check "$(cat "$d/env")" = "$(printf 'FORNAX_DOCS_TAG=v1.0.0\nFORNAX_DOCS_RELEASE=v1.0.0 %s' "$(git -C "$o" rev-parse v1.0.0)")"

# docs naming another version: taken all the same, with a warning (release.yml's freeze check is the gate)
expect 0 "::warning::docs-from-release: v1.0.1's docs don't name Fornax4j 1.0.1" v1.0.1
check "$(grep -o 'core:[0-9.]*' "$c/$docs/kept.md")" = core:1.0.0; check -s "$d/env"
# docs naming two versions: the warning says why. And node's own warnings on stderr don't make a match a mismatch.
expect 0 "in their coordinates (the docs name more than one Fornax4j version: 1.0.3" v1.0.3
mkdir -p "$d/bin"; printf '#!/bin/sh\necho "(node) ExperimentalWarning: noise" >&2\nexec %s "$@"\n' "$(command -v node)" > "$d/bin/node"
chmod +x "$d/bin/node"; expect 0 "the docs are v1.0.0's" v1.0.0; rm "$d/bin/node"
[[ $out != *::warning::* ]] || { echo "FAILED: node's stderr made a warning: $out"; exit 1; }
expect 1 "main isn't a release tag" main

# The newest published release by version that has its docs (the zip, the .md and their .sha256 files), not by its date
# or its place in GitHub's list, past a newer one with only some of them, a draft and a pre-release; the newer one named.
release() { # <tag> <published_at> <draft> <prerelease> <asset...>
  local tag=$1 at=$2 draft=$3 pre=$4; shift 4
  printf '{"tag_name":"%s","published_at":"%s","draft":%s,"prerelease":%s,"assets":[%s]}' "$tag" "$at" "$draft" "$pre" \
    "$(for a in "$@"; do printf '{"name":"%s"},' "$a"; done | sed 's/,$//')"
}
docs() { # <version>: the files docs-assets attaches
  echo "fornax4j-docs-$1.zip fornax4j-docs-$1.zip.sha256 fornax4j-docs-$1.md fornax4j-docs-$1.md.sha256"
}
fake_gh() { # the releases list it answers with, as JSON
  mkdir -p "$d/bin"; printf '%s' "$1" > "$d/releases.json"
  printf '#!/bin/sh\ncase "$*" in "api repos/"*"/releases?per_page=100") cat "%s" ;; *) echo "unexpected: gh $*" >&2; exit 2 ;; esac\n' \
    "$d/releases.json" > "$d/bin/gh"; chmod +x "$d/bin/gh"
}
# shellcheck disable=SC2046 # docs' names are split on purpose
fake_gh "[$(release v0.9.0 2027-02-01T00:00:00Z false false $(docs 0.9.0)),
  $(release v1.3.0 2027-01-04T00:00:00Z false false fornax4j-docs-1.3.0.zip fornax4j-docs-1.3.0.zip.sha256 SHA256SUMS),
  $(release v1.2.0 2027-01-03T00:00:00Z true false $(docs 1.2.0)),
  $(release v1.1.0 2027-01-02T00:00:00Z false true $(docs 1.1.0)),
  $(release v1.0.2 2027-01-02T00:00:00Z false false $(docs 1.0.1)),
  $(release v1.0.0 2027-01-01T00:00:00Z false false fornax4j-cli.zip $(docs 1.0.0))]"
expect 0 "the docs are v1.0.0's"
[[ $out == *"Fornax4j 1.3.0's release doesn't have its docs yet (no fornax4j-docs-1.3.0.md, fornax4j-docs-1.3.0.md.sha256"*"Fornax4j 1.0.0's, the newest release that has them"* ]] \
  || { echo "FAILED: no line naming 1.3.0 and 1.0.0: $out"; exit 1; }
check "$(head -n 1 "$d/env")" = FORNAX_DOCS_TAG=v1.0.0
fake_gh "[$(release v1.3.0 2027-01-04T00:00:00Z false false SHA256SUMS fornax4j-docs-1.3.0.zip)]"
expect 1 "no published release of liberation-data/fornax4j (not a draft or pre-release; 1 in GitHub's list) has its docs zip"
printf '#!/bin/sh\necho "HTTP 502" >&2; exit 1\n' > "$d/bin/gh"; expect 1 "HTTP 502"
check ! -e "$d/env"; check -z "$(git -C "$c" status --porcelain)"
echo "docs-from-release-test: all passed"
