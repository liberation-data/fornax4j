#!/bin/sh
# Puts the docs of a Fornax4j release into this checkout, so fornax4j.org documents what is on Maven Central while the
# rest of the site comes from main (#857). The Website workflow runs it on a push to main, the daily build and a run by
# hand (which a release's docs-assets job starts); a pull request's build skips it and builds its own head.
#
#   website/scripts/docs-from-release.sh [<tag>]
#
# Without a tag it takes the newest release by version (not a draft or a pre-release) that has its docs:
# fornax4j-docs-<version>.zip, its .md and their .sha256 files, picked by scripts/docs-markdown.ts docs-tag
# (newestWithDocs in src/lib/docs-release.ts, which a pull request's build picks with too), which says when it passes
# over the newest release. release.yml attaches them only once Maven Central serves the release (docs-assets, after
# verify-central), so the release it picks is on Central. It fetches the tag if the checkout hasn't got it (a shallow
# one), and warns unless the tag's docs name its version in their org.fornax4j coordinates (scripts/docs-markdown.ts
# coordinates): the release workflow's freeze check is what holds a release to that. Test: docs-from-release-test.sh.
#
# Each path below is made exactly the tag's: deleted first, so a page main added for an unreleased feature is gone,
# then written from the tag, so a page main has removed since is back. The working tree changes; git's index doesn't.
# On GitHub Actions it exports FORNAX_DOCS_TAG (src/lib/docs-release.ts takes /docs.zip from that release, so the pages
# and the downloads are the same release's) and FORNAX_DOCS_RELEASE, the tag and its commit (the pages'
# fornax4j:docs-release meta tag), to the steps after it through $GITHUB_ENV.
set -eu

# The release's docs: what they say Fornax4j does, and what they show. Everything else under website/ (astro.config.mjs,
# src/content.config.ts, src/pages, the landing page, src/components, src/lib, src/styles, src/assets, the other files
# in public/, package.json, the scripts) is the site's and comes from main. The components, src/lib and
# src/content.config.ts render the tag's pages and data, so a change there must still read the latest release's.
DOCS_PATHS='
website/src/content/docs
website/src/sidebar.mjs
website/src/data
website/public/guides
website/public/benchmarks
website/public/install.sh
CHANGELOG.md
'
# Why each:
#   src/content/docs     the pages: guides, reference, models, benchmarks, getting started
#   src/sidebar.mjs      the docs' sidebar, which must list exactly the tag's pages (Starlight fails on a sidebar slug
#                        with no page), with the Next badges; astro.config.mjs imports it
#   src/data             what those pages render: the model catalogue (written from the tag's ModelCatalog, which the
#                        landing page's showcase reads too, so it names only released models) and the measurements
#   public/guides        the guides' pictures
#   public/benchmarks    the benchmarks page's pictures and recordings
#   public/install.sh    the installer the release tested against its own downloads (release.yml)
#   CHANGELOG.md         the releases npm test checks the docs against, the top heading theirs (docs-markdown.ts
#                        version, RELEASING.md step 1); main's names the next release from its freeze on, before that
#                        release has its docs zip. The site doesn't show it

root=$(git rev-parse --show-toplevel)
cd "$root"

tag=${1:-}
if [ -z "$tag" ]; then
    # One page of 100, newest first: the release with the docs zip is among the last few.
    releases=$(gh api "repos/${GITHUB_REPOSITORY:-liberation-data/fornax4j}/releases?per_page=100")
    tag=$(printf '%s' "$releases" | (cd website && node scripts/docs-markdown.ts docs-tag)) || {
        echo "docs-from-release: no release to take the docs from" >&2
        exit 1
    }
fi
case $tag in
    v[0-9]*.[0-9]*.[0-9]*) ;;
    *) echo "docs-from-release: $tag isn't a release tag (v<version>)" >&2; exit 1 ;;
esac
version=${tag#v}
if ! git rev-parse -q --verify "refs/tags/$tag^{commit}" >/dev/null; then
    git fetch -q --no-tags --depth=1 origin "refs/tags/$tag:refs/tags/$tag"
fi
commit=$(git rev-parse "$tag^{commit}")

for path in $DOCS_PATHS; do
    rm -rf "$path"
    if git cat-file -e "$commit:$path" 2>/dev/null; then
        git archive "$commit" -- "$path" | tar -x
    fi
done

echo "docs-from-release: the docs are $tag's ($commit); what differs from this checkout's:"
# shellcheck disable=SC2086 # the paths are split on purpose
git status --short --untracked-files=all -- $DOCS_PATHS | sed 's/^/  /'

# One line: the version (its stdout alone, so a warning node prints doesn't make it differ), or why there isn't one.
err=$(mktemp)
named=$(cd website && node scripts/docs-markdown.ts coordinates 2>"$err") \
    || named=$(tr '\n' ' ' <"$err" | sed 's/ *$//' | cut -c1-300)
rm -f "$err"
if [ "$named" != "$version" ]; then
    echo "::warning::docs-from-release: $tag's docs don't name Fornax4j $version in their coordinates" \
        "($named); a release's freeze names it (RELEASING.md step 1)"
fi

if [ -n "${GITHUB_ENV:-}" ]; then
    printf 'FORNAX_DOCS_TAG=%s\nFORNAX_DOCS_RELEASE=%s %s\n' "$tag" "$tag" "$commit" >>"$GITHUB_ENV"
else
    echo "docs-from-release: build with FORNAX_DOCS_TAG=$tag FORNAX_DOCS_RELEASE='$tag $commit' npm run build"
fi
