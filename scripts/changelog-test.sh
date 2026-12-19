#!/usr/bin/env bash
# changelog.sh against a repository made up here: the section the fragments make, in CHANGELOG.md's format; a release
# written in and its fragments deleted; and a pull request's check.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
export CHANGELOG_ROOT=$d GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@example.org GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@example.org
cl() { "$here/changelog.sh" "$@"; }
fail() { echo "FAILED: $*"; exit 1; }
# expect STATUS TEXT -- ARGS: changelog.sh ARGS exits STATUS and says TEXT
expect() {
  local want=$1 text=$2 got=0 out; shift 3
  out=$(cl "$@" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || fail "changelog.sh $*: expected $want and '$text', got $got: $out"
}

git -C "$d" init -q -b main
mkdir -p "$d/changelog.d" "$d/fornax-x/src/main" "$d/fornax-x/src/test" "$d/website"
printf 'How to write a fragment.\n' > "$d/changelog.d/README.md"
# The docs' fix (website/scripts/docs-markdown.ts, tested in website/): here it only says how it ran, from where, and
# fails when $d/docs-fail exists.
mkdir -p "$d/website/scripts"
cat > "$d/website/scripts/docs-markdown.ts" <<'EOF2'
const { existsSync } = await import('node:fs');
console.log(`docs: ${process.argv.slice(2).join(' ')} in ${process.cwd()}`);
if (existsSync('../docs-fail')) { console.log('docs: a.md:1 names 0.1.0'); process.exit(1); }
EOF2
cat > "$d/CHANGELOG.md" <<'EOF'
# Changelog

## 0.1.0 (2026-01-01)

- The first one.
EOF
echo a > "$d/fornax-x/src/main/A.java"
git -C "$d" add -A && git -C "$d" commit -qm base

frag() { printf '%s\n' "${@:2}" > "$d/changelog.d/$1"; }

# --- the section: kinds in order, each by its number; security under its own heading; a backslash kept
frag 20.fixed.md '- Fixed twenty.'
frag 3.added.md '- Added three, over' '  two lines.'
frag 100.added.md '- Added a hundred.'
frag 20-2.fixed.md '- Fixed twenty, again.'
frag 7.changed.md '- Changed seven: `"\n\n"` stays as it is.'
frag 9.removed.md '- Removed nine.'
frag 5.security.md '- A security fix.'
want='- Added three, over
  two lines.
- Added a hundred.
- Changed seven: `"\n\n"` stays as it is.
- Fixed twenty.
- Fixed twenty, again.
- Removed nine.

### Security

- A security fix.'
got=$(cl section); [ "$got" = "$want" ] || fail "section:
$got"

# a blank line in a fragment, before or after, isn't carried into the section
printf '\n- Added three.\n\n' > "$d/changelog.d/3.added.md"
out=$(cl section); [ "${out%%$'\n'*}" = '- Added three.' ] || fail "a padded fragment's blank line was kept: $out"
frag 3.added.md '- Added three, over' '  two lines.'

# a fragment with no newline at its end isn't run into the next one's first line
printf -- '- Added three.' > "$d/changelog.d/3.added.md"
out=$(cl section); [[ $out == *$'- Added three.\n- Added a hundred.'* ]] || fail "a fragment without a last newline: $out"
frag 3.added.md '- Added three, over' '  two lines.'

# only security fixes: no blank line above the heading
mkdir "$d/only"; ( export CHANGELOG_ROOT=$d/only; mkdir "$d/only/changelog.d"; printf -- '- S.\n' > "$d/only/changelog.d/1.security.md"
  out=$("$here/changelog.sh" section); [ "${out%%$'\n'*}" = '### Security' ] ) || fail "security alone"

# --- fragments that aren't well formed
frag 12.feature.md '- A kind there isn'"'"'t.'; expect 1 "12.feature.md: not <number>.<kind>.md" -- section; rm "$d/changelog.d/12.feature.md"
frag 13.added.md 'No bullet.'; expect 1 "13.added.md: doesn't start with a bullet" -- section
frag 13.added.md '- A bullet,' 'then a line out of it.'; expect 1 "13.added.md: line 2 is neither" -- section
frag 13.added.md '## A heading'; expect 1 "13.added.md: doesn't start with a bullet" -- section; rm "$d/changelog.d/13.added.md"
# a line of spaces between entries is a blank line, as it is for the first entry (and awk NF drops it), not "neither"
printf -- '- One.\n \n- Two.\n' > "$d/changelog.d/13.added.md"; out=$(cl section) || fail "a line of spaces refused: $out"
printf -- '- CRLF.\r\n' > "$d/changelog.d/13.added.md"; expect 1 "13.added.md: has CRLF line ends" -- section; rm "$d/changelog.d/13.added.md"
frag notanumber.added.md '- x'; expect 1 "notanumber.added.md: not <number>.<kind>.md" -- section; rm "$d/changelog.d/notanumber.added.md"

# --- a pull request's check (against main)
git -C "$d" add -A && git -C "$d" commit -qm fragments
git -C "$d" checkout -q -b pr
echo b >> "$d/fornax-x/src/main/A.java"; git -C "$d" commit -qam code
expect 1 "changes shipped code but adds no changelog.d/<number>.<kind>.md" -- check main
frag 30.fixed.md '- Fixed thirty.'; git -C "$d" add -A; git -C "$d" commit -qm fragment
expect 0 "changelog: ok (1 fragment(s))" -- check main
frag 31.fixed.md 'not a bullet'; git -C "$d" add -A; git -C "$d" commit -qm bad
expect 1 "31.fixed.md: doesn't start with a bullet" -- check main
# a base that isn't there (not fetched) fails, rather than finding nothing changed
expect 1 "no merge base of nosuchref and HEAD" -- check nosuchref
git -C "$d" checkout -q main
# native/, an engine's native shim, the CLI's launchers and plugins/ ship too
for p in native/patches/x.patch fornax-x/native/fornax_x.cpp fornax-x/src/dist/bin/fornax plugins/fornax4j/scripts/fornax; do
  git -C "$d" checkout -q main; git -C "$d" checkout -q -B ships; mkdir -p "$d/${p%/*}"; echo x > "$d/$p"
  git -C "$d" add -A; git -C "$d" commit -qm ships; expect 1 "changes shipped code but adds no" -- check main
done
git -C "$d" checkout -q main
# a change that ships nothing needs no fragment: tests, docs
git -C "$d" checkout -q -b docs; echo t > "$d/fornax-x/src/test/T.java"; echo w > "$d/website/w.md"
git -C "$d" add -A; git -C "$d" commit -qm docs; expect 0 "changelog: ok (0 fragment(s))" -- check main
# an entry written into CHANGELOG.md, as before, is sent to a fragment
git -C "$d" checkout -q main; git -C "$d" checkout -q -b old-way
sed -i 's/^## 0.1.0/- An entry the old way.\n\n## 0.1.0/' "$d/CHANGELOG.md"; git -C "$d" commit -qam old
expect 1 "CHANGELOG.md is changed: a new entry goes in changelog.d" -- check main
git -C "$d" checkout -q main

# --- the release: the section under its heading, above the last release; the fragments deleted
git -C "$d" checkout -q -b release
expect 0 "CHANGELOG.md has 0.2.0 (2026-02-02); the fragments are deleted" -- release 0.2.0 2026-02-02
grep -qx '## 0.2.0 (2026-02-02)' "$d/CHANGELOG.md" || fail "no heading"
[ "$(grep -n '^## ' "$d/CHANGELOG.md" | head -2 | cut -d: -f2-)" = "## 0.2.0 (2026-02-02)
## 0.1.0 (2026-01-01)" ] || fail "the new section isn't above the last release: $(cat "$d/CHANGELOG.md")"
awk '/^## 0.2.0/{f=1;next} /^## 0.1.0/{exit} f' "$d/CHANGELOG.md" | sed '1{/^$/d}' | sed '${/^$/d}' > "$d/released"
[ "$(cat "$d/released")" = "$want" ] || fail "the released section:
$(cat "$d/released")"
[ "$(ls "$d/changelog.d")" = README.md ] || fail "fragments left: $(ls "$d/changelog.d")"
git -C "$d" commit -qam release
expect 0 "changelog: ok" -- check main          # the release commit passes the check
expect 1 "already has 0.2.0" -- release 0.2.0
expect 1 "no fragments in changelog.d" -- release 0.3.0
expect 1 "not a version" -- release v0.3
# a fragment that isn't well formed stops the release before CHANGELOG.md is written or a fragment deleted
frag 40.fixed.md 'not a bullet'; before=$(cat "$d/CHANGELOG.md")
expect 1 "40.fixed.md: doesn't start with a bullet" -- release 0.3.0
[ "$(cat "$d/CHANGELOG.md")" = "$before" ] && [ -e "$d/changelog.d/40.fixed.md" ] || fail "a refused release changed things"
rm "$d/changelog.d/40.fixed.md"

# a release with a fragment edited but not committed takes the edit and deletes it; the section goes below a heading that
# isn't a release (## Unreleased); a changelog with no release yet gets one after a blank line
git -C "$d" checkout -q main; git -C "$d" checkout -q -b edge
printf '# Changelog\n\n## Unreleased\n\n## 0.1.0 (2026-01-01)\n\n- The first one.\n' > "$d/CHANGELOG.md"
git -C "$d" commit -qam unreleased; frag 20.fixed.md '- Fixed twenty, edited.'
expect 0 "the fragments are deleted" -- release 0.2.0 2026-02-02
[ "$(grep '^## ' "$d/CHANGELOG.md" | head -2)" = "## Unreleased
## 0.2.0 (2026-02-02)" ] || fail "the release isn't below ## Unreleased: $(cat "$d/CHANGELOG.md")"
grep -qx -- '- Fixed twenty, edited.' "$d/CHANGELOG.md" || fail "the uncommitted edit wasn't released"
[ "$(ls "$d/changelog.d")" = README.md ] || fail "fragments left after a release over an edit: $(ls "$d/changelog.d")"
printf '# Changelog\n' > "$d/CHANGELOG.md"; frag 1.fixed.md '- One.'
expect 0 "the fragments are deleted" -- release 0.3.0 2026-03-03
[ "$(cat "$d/CHANGELOG.md")" = "# Changelog

## 0.3.0 (2026-03-03)

- One." ] || fail "a first release: $(cat "$d/CHANGELOG.md")"

# the release then runs the docs' fix in website/; when the docs still need a hand it fails, the release written
frag 2.fixed.md '- Two.'
expect 0 "docs: version --fix in $d/website" -- release 0.4.0 2026-04-04
# then it lists each mention of the last release (the second heading) left in the docs pages and data, to be read
mkdir -p "$d/website/src/content/docs" "$d/website/src/data"; frag 21.fixed.md '- Twenty-one.'
expect 0 "the last release, left after the fix. Each should be history:
  (none)" -- release 0.4.1 2026-04-05
echo 'Since 0.4.1, it does.' > "$d/website/src/content/docs/a.md"; echo '{"v": "0.3.0"}' > "$d/website/src/data/d.json"
frag 22.fixed.md '- Twenty-two.'
out=$(cl release 0.4.2 2026-04-06 2>&1) || fail "a release with mentions to read: $out"
[[ $out == *"Read these: the docs' mentions of 0.4.1, the last release, left after the fix. Each should be history:
src/content/docs/a.md:1:Since 0.4.1, it does."* && $out != *0.3.0* ]] || fail "the mentions to read: $out"
frag 3.fixed.md '- Three.'; touch "$d/docs-fail"
expect 1 "the docs aren't 0.5.0's yet: fix by hand the lines the check named" -- release 0.5.0 2026-05-05
grep -qx '## 0.5.0 (2026-05-05)' "$d/CHANGELOG.md" || fail "a release whose docs need a hand wasn't written"
echo "changelog.sh: all checks passed"
