#!/usr/bin/env bash
# The changelog's next section, from the fragments in changelog.d/ (see changelog.d/README.md), so that pull requests
# don't all edit the top of CHANGELOG.md and conflict there.
#
#   changelog.sh section                  prints the section the fragments make, without a heading
#   changelog.sh release VERSION [DATE]   writes "## VERSION (DATE)" with that section into CHANGELOG.md, above the last
#                                         release, and deletes the fragments (git rm): the release commit's step. Then
#                                         makes the docs name VERSION where they named the last release, printing each
#                                         change and then every mention of the last release left, for a human to read,
#                                         and fails naming what is left to do by hand (website/scripts/
#                                         docs-markdown.ts version --fix; RELEASING.md step 1)
#   changelog.sh check BASE               for a pull request: fails when it changes shipped code and adds no fragment, or
#                                         edits CHANGELOG.md's releases, or has a fragment that isn't well formed
#
# The section lists added, then changed, then fixed, then removed, each by its number; security fixes follow under
# "### Security", as 0.3.5's did. CHANGELOG_ROOT (a repository) points it elsewhere, for its test.
set -euo pipefail
root=${CHANGELOG_ROOT:-$(cd "$(dirname "$0")/.." && pwd)}
dir=$root/changelog.d
file=$root/CHANGELOG.md
kinds=(added changed fixed removed security)
name_re='^[0-9]+(-[0-9]+)?\.(added|changed|fixed|removed|security)\.md$'

die() { echo "changelog: $*" >&2; exit 1; }

# The fragments of one kind, by number (then by -N), one path a line.
of_kind() {
  local kind=$1 f
  for f in "$dir"/*."$kind".md; do [ -e "$f" ] && basename "$f"; done | sort -t. -k1,1 -V | sed "s|^|$dir/|"
}

# What is wrong with one fragment, if anything.
malformed() {
  local f=$1 b first
  b=$(basename "$f")
  [[ $b =~ $name_re ]] || { echo "$b: not <number>.<kind>.md, with kind one of ${kinds[*]}"; return; }
  ! grep -q $'\r' "$f" || { echo "$b: has CRLF line ends; save it with LF ones"; return; }
  first=$(grep -m1 -v '^[[:space:]]*$' "$f" || true)
  [[ $first == "- "* ]] || { echo "$b: doesn't start with a bullet (\"- \"), as CHANGELOG.md's entries do"; return; }
  if grep -n -v -E '^(- |  |[[:space:]]*$)' "$f" | head -1 | grep -q .; then
    echo "$b: line $(grep -n -v -E '^(- |  |[[:space:]]*$)' "$f" | head -1 | cut -d: -f1) is neither a bullet nor indented under one"
  fi
}

section() {
  local f out=() sec=()
  for f in "$dir"/*.md; do
    [ -e "$f" ] || continue
    [ "$(basename "$f")" = README.md ] && continue
    local why; why=$(malformed "$f"); [ -z "$why" ] || die "$why"
  done
  for kind in added changed fixed removed; do while IFS= read -r f; do [ -n "$f" ] && out+=("$f"); done < <(of_kind "$kind"); done
  while IFS= read -r f; do [ -n "$f" ] && sec+=("$f"); done < <(of_kind security)
  for f in ${out[@]+"${out[@]}"}; do awk NF "$f"; done
  if [ ${#sec[@]} -gt 0 ]; then
    [ ${#out[@]} -eq 0 ] || echo
    echo "### Security"
    echo
    for f in "${sec[@]}"; do awk NF "$f"; done
  fi
}

release() {
  local version=${1:?usage: changelog.sh release VERSION [DATE]} date=${2:-$(date +%F)} body tmp
  [[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "not a version: $version"
  grep -q "^## $version " "$file" && die "CHANGELOG.md already has $version"
  body=$(section)
  [ -n "$body" ] || die "no fragments in ${dir#"$root"/}: nothing to release"
  tmp=$(mktemp)
  # through the environment: awk -v would take a backslash in an entry as an escape
  HEAD="## $version ($date)" BODY="$body" awk '
    !done && /^## [0-9]/ { print ENVIRON["HEAD"]; print ""; print ENVIRON["BODY"]; print ""; done = 1 }
    { print; last = $0 }
    END { if (!done) { if (last != "") print ""; print ENVIRON["HEAD"]; print ""; print ENVIRON["BODY"] } }' "$file" > "$tmp"
  mv "$tmp" "$file"
  local f
  for f in "$dir"/*.md; do
    [ -e "$f" ] || continue
    [ "$(basename "$f")" = README.md ] && continue
    if git -C "$root" ls-files --error-unmatch "$f" >/dev/null 2>&1; then git -C "$root" rm -q -f "$f"; else rm "$f"; fi
  done
  echo "CHANGELOG.md has $version ($date); the fragments are deleted"
  local ok=0
  (cd "$root/website" && node scripts/docs-markdown.ts version --fix) || ok=$?
  # The check reads versions as history by their wording; a human reads what is left of the last release, which the
  # check lets through as history or can't see (RELEASING.md step 1)
  local last
  last=$(sed -n 's/^## \([0-9][0-9.]*\) .*/\1/p' "$file" | sed -n 2p)
  if [ -n "$last" ]; then
    echo "Read these: the docs' mentions of $last, the last release, left after the fix. Each should be history:"
    (cd "$root/website" && grep -rnF -- "$last" src/content/docs src/data || echo "  (none)")
  fi
  [ "$ok" = 0 ] || die "the docs aren't $version's yet: fix by hand the lines the check named, above the list to read, then run (in website/) node scripts/docs-markdown.ts version"
}

# Whether a path is code that ships: an engine or library module's main sources, its native shim or the CLI's launchers
# (src/dist), the shared native shims and patches, or the skills plugin (published by merging).
shipped() { [[ $1 =~ ^[^/]+/(src/main|src/dist|native)/ || $1 =~ ^native/ || $1 =~ ^plugins/ ]]; }

check() {
  local base=${1:?usage: changelog.sh check BASE} p fragments=0 ships=0 problems=()
  local rel=${dir#"$root"/}
  git -C "$root" merge-base "$base" HEAD >/dev/null || die "no merge base of $base and HEAD: is $base fetched (fetch-depth: 0)?"
  while IFS=$'\t' read -r status p; do
    if [[ $p == "$rel"/* && $p != "$rel/README.md" ]]; then
      [ "$status" = D ] && continue
      fragments=$((fragments + 1))
      local why; why=$(malformed "$root/$p"); [ -z "$why" ] || problems+=("$why")
    elif shipped "$p"; then
      ships=1
    fi
  done < <(git -C "$root" diff --name-status --no-renames "$base"...HEAD)
  # A release commit deletes fragments and writes CHANGELOG.md; any other change to it is to an old release's entries,
  # or is an entry that belongs in a fragment.
  if git -C "$root" diff --name-only "$base"...HEAD -- "$(basename "$file")" | grep -q .; then
    git -C "$root" diff --name-status "$base"...HEAD -- "$rel" | grep -q '^D' \
      || problems+=("CHANGELOG.md is changed: a new entry goes in ${rel}/<number>.<kind>.md instead (see ${rel}/README.md)")
  fi
  [ "$ships" = 0 ] || [ "$fragments" -gt 0 ] \
    || problems+=("this changes shipped code but adds no ${rel}/<number>.<kind>.md; add one, or label the pull request no-changelog if nobody using Fornax4j would notice")
  if [ ${#problems[@]} -gt 0 ]; then printf 'changelog: %s\n' "${problems[@]}" >&2; exit 1; fi
  echo "changelog: ok ($fragments fragment(s))"
}

case ${1:-} in
  section) section ;;
  release) shift; release "$@" ;;
  check) shift; check "$@" ;;
  *) die "usage: changelog.sh section | release VERSION [DATE] | check BASE" ;;
esac
