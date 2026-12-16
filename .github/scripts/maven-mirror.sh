#!/usr/bin/env bash
# Publishes a release's signed bundle, the zip the release uploads to the Maven Central Portal, to Liberation Data's own
# Maven repository, https://maven.liberation-data.com, which carries only Fornax4j's latest release (#923): a commit to
# liberation-data/maven, whose main branch GitHub Pages serves. GitHub Pages takes no upload (no HTTP PUT), so no Gradle
# or Maven repository can publish there; this pushes the files instead. Adapted from drivine4j's
# .github/scripts/maven-mirror.sh, which publishes org.drivine to the same repository.
#
#   maven-mirror.sh <signed bundle zip> <version>
#
# - The artifacts are the bundle's own bytes: each jar, POM, signature (.asc) and checksum is copied as the bundle holds
#   it, so a version is the same bytes here as on Central. Each artifact's maven-metadata.xml, which lists the versions
#   this repository holds, is written here, as a repository writes it, and is in no bundle.
# - Each artifact at the version the bundle holds it at: the release's for most, and their own for the natives jars
#   that have one (the engines', ONNX Runtime's and ffmpeg's), when this release published them.
# - Only the latest release is kept: in the same commit, every org.fornax4j artifact keeps only the versions the
#   release's BOM (org.fornax4j:fornax-bom:<version>) names, and the release's own. So a natives jar an earlier release
#   published stays while the BOM names it, and goes when it doesn't. Maven Central keeps the whole history. Nothing
#   outside org/fornax4j is touched (Drivine's org/drivine is in the same repository).
# - A version is published once. Run again with the same bytes (a re-run of the release), it publishes nothing; with
#   other bytes under a version already there, it fails and changes nothing.
# - Only a release version, x.y.z, is published. Another, such as a pre-release, is passed over, not failed, so its
#   release goes on to Central. So is a release older than the one there (a late re-run, or a fix to an earlier line).
# - The site GitHub Pages serves is capped at 1 GB: a commit that would take the whole repository past MIRROR_MAX_MB
#   (900 by default) fails before it is pushed.
# - FORNAX_MAVEN_TOKEN, a token that may write liberation-data/maven's contents and nothing else, is read from the
#   environment, and given to git alone, as a header, never in a URL or on a command line.
#
# Parameters, for another project of the same repository: MIRROR_GROUP (org.fornax4j), MIRROR_BOM (the BOM's artifactId,
# fornax-bom), MIRROR_TOKEN_VAR (the variable holding the token, FORNAX_MAVEN_TOKEN) and MIRROR_NAME (the project's
# name in messages and commits, Fornax4j). MIRROR_REPOSITORY (the git repository,
# https://github.com/liberation-data/maven.git by default) is for the dry run's stand-in and the test. Needs git, unzip, find, diff and sha*sum or shasum.
set -euo pipefail

bundle=${1:?usage: maven-mirror.sh <signed bundle zip> <version>}
version=${2:?usage: maven-mirror.sh <signed bundle zip> <version>}
group_id=${MIRROR_GROUP:-org.fornax4j}
group=${group_id//.//}
bom_id=${MIRROR_BOM:-fornax-bom}
token_var=${MIRROR_TOKEN_VAR:-FORNAX_MAVEN_TOKEN}
name=${MIRROR_NAME:-Fornax4j}
[[ "$group_id" =~ ^[a-z0-9]+(\.[a-z0-9]+)+$ && "$bom_id" =~ ^[a-z0-9._-]+$ && "$token_var" =~ ^[A-Z_][A-Z0-9_]*$ ]] \
    || { echo "::error::MIRROR_GROUP, MIRROR_BOM or MIRROR_TOKEN_VAR isn't a name."; exit 1; }
if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "::warning::$version is no release version (x.y.z), so it isn't published to maven.liberation-data.com."
    exit 0
fi
[[ -n "${!token_var:-}" ]] || { echo "::error::$token_var isn't set, so nothing is published to maven.liberation-data.com."; exit 1; }
token=${!token_var}
unset "$token_var"
repository=${MIRROR_REPOSITORY:-https://github.com/liberation-data/maven.git}
max_mb=${MIRROR_MAX_MB:-900}

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

unzip -q "$bundle" -d "$work/bundle"
# Files and directories alone: a link would be published as one, or followed by diff into the runner's files.
[[ -z "$(find "$work/bundle" ! -type f ! -type d -print -quit)" ]] || { echo "::error::$bundle holds an entry that is neither a file nor a directory, such as a link."; exit 1; }
# Nothing but the group's files: every file's path starts with it
[[ -z "$(cd "$work/bundle" && find . -type f ! -path "./$group/*" -print -quit)" ]] || { echo "::error::$bundle holds something beside $group."; exit 1; }
bom="$work/bundle/$group/$bom_id/$version/$bom_id-$version.pom"
[[ -f "$bom" ]] || { echo "::error::$bundle holds no $bom_id $version."; exit 1; }

# What the bundle holds: artifact/version, one line each
held=$(cd "$work/bundle/$group" && find . -mindepth 2 -maxdepth 2 -type d | sed 's#^\./##' | LC_ALL=C sort)
[[ -n "$held" ]] || { echo "::error::$bundle holds no artifact."; exit 1; }
# What is kept: artifact/version for every version the BOM names, and every artifact of the bundle's at the release
keep=$( {
    tr -d ' \t\r\n' < "$bom" | grep -o '<artifactId>[^<]*</artifactId><version>[^<]*</version>' \
        | sed 's#<artifactId>\([^<]*\)</artifactId><version>\([^<]*\)</version>#\1/\2#'
    grep "/$version\$" <<< "$held" || true
    echo "$bom_id/$version"
} | LC_ALL=C sort -u)
# Every artifact/version the bundle holds is one the release keeps: else it would be published and pruned at once
while IFS= read -r av; do
    grep -qxF "$av" <<< "$keep" || { echo "::error::$bundle holds $group/$av, which the $bom_id $version names at no such version."; exit 1; }
done <<< "$held"
echo "Publishing to maven.liberation-data.com: $(tr '\n' ' ' <<< "$held")"

# git is given the token as a header, from its environment, for this repository alone.
auth=$(printf 'x-access-token:%s' "$token" | base64 | tr -d '\n')
# GitHub masks the secret, not its base64: mask that too, in case git's answer quotes it.
[[ -z "${GITHUB_ACTIONS:-}" ]] || echo "::add-mask::$auth"
git_() { GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0="http.$repository.extraheader" GIT_CONFIG_VALUE_0="Authorization: Basic $auth" git "$@"; }

# GNU's md5sum and sha*sum where there (Linux), else macOS's md5 and shasum.
digest() {
    if command -v "${1}sum" > /dev/null; then "${1}sum" "$2"
    elif [[ "$1" == md5 ]]; then md5 -r "$2"
    else shasum -a "${1#sha}" "$2"; fi | cut -d' ' -f1
}

# An artifact's maven-metadata.xml, of every version there, its latest and release the highest, and its checksums.
metadata() {
    local dest=$1 artifact=$2 versions latest
    versions=$(find "$dest" -mindepth 1 -maxdepth 1 -type d -exec basename {} \; | sort -V)
    latest=$(tail -n 1 <<< "$versions")
    {
        echo '<?xml version="1.0" encoding="UTF-8"?>'
        echo '<metadata>'
        echo "  <groupId>$group_id</groupId>"
        echo "  <artifactId>$artifact</artifactId>"
        echo '  <versioning>'
        echo "    <latest>$latest</latest>"
        echo "    <release>$latest</release>"
        echo '    <versions>'
        sed 's|.*|      <version>&</version>|' <<< "$versions"
        echo '    </versions>'
        echo "    <lastUpdated>$(date -u +%Y%m%d%H%M%S)</lastUpdated>"
        echo '  </versioning>'
        echo '</metadata>'
    } > "$dest/maven-metadata.xml"
    for kind in md5 sha1 sha256 sha512; do digest "$kind" "$dest/maven-metadata.xml" > "$dest/maven-metadata.xml.$kind"; done
}

# Another release (Drivine's, or a re-run) may push between the clone and the push: then the whole of it is done again
# on the new head, metadata and all.
for attempt in 1 2 3; do
    rm -rf "$work/site"
    git_ clone -q --depth 1 --branch main "$repository" "$work/site"
    site="$work/site/$group"
    # The latest release only: an older one (a late re-run, or a fix to an earlier line) is passed over, not published
    # in the newer one's place.
    newest=$( { [[ ! -d "$site/$bom_id" ]] || ls "$site/$bom_id"; echo "$version"; } | grep -E '^[0-9]+\.[0-9]+\.[0-9]+$' | sort -V | tail -n 1)
    if [[ "$newest" != "$version" ]]; then
        echo "::warning::$name $version is older than the $newest there, so it isn't published to maven.liberation-data.com."
        exit 0
    fi
    changed=()
    while IFS= read -r av; do
        from="$work/bundle/$group/$av" dest="$site/$av"
        if [[ -e "$dest" ]]; then
            # Byte for byte, every file either side: a file added, missing or changed is other bytes.
            diff -r -q "$from" "$dest" > /dev/null || { echo "::error::$group_id:${av%/*}:${av#*/} is already on maven.liberation-data.com with other bytes. A version is published once."; exit 1; }
            continue
        fi
        mkdir -p "${dest%/*}"
        cp -R "$from" "$dest"
        changed+=("${av%/*}")
    done <<< "$held"
    # Only the latest release: every other version of every artifact of the group goes, and an artifact left with none
    pruned=()
    if [[ -d "$site" ]]; then
        while IFS= read -r av; do
            [[ -n "$av" ]] || continue
            grep -qxF "$av" <<< "$keep" && continue
            rm -rf "${site:?}/$av"; pruned+=("$av"); changed+=("${av%/*}")
        done < <(cd "$site" && find . -mindepth 2 -maxdepth 2 -type d | sed 's#^\./##' | LC_ALL=C sort)
    fi
    for artifact in $(printf '%s\n' "${changed[@]}" | LC_ALL=C sort -u); do
        if [[ -z "$(find "$site/$artifact" -mindepth 1 -maxdepth 1 -type d -print -quit)" ]]; then rm -rf "${site:?}/$artifact"
        else metadata "$site/$artifact" "$artifact"; fi
    done
    git -C "$work/site" add -A
    if git -C "$work/site" diff --cached --quiet; then
        echo "$name $version: already on maven.liberation-data.com, the same bytes."
        exit 0
    fi
    mb=$(du -sm --exclude=.git "$work/site" 2> /dev/null | cut -f1 || du -sm "$work/site" | cut -f1)
    (( mb <= max_mb )) || { echo "::error::maven.liberation-data.com would hold $mb MB with $name $version, past $max_mb MB (GitHub Pages serves 1 GB at most)."; exit 1; }
    git -C "$work/site" -c user.name="$name release" -c user.email="noreply@liberation-data.com" \
        commit -q -m "$group_id $version" -m "From ${GITHUB_REPOSITORY:-a release}${GITHUB_RUN_ID:+, run $GITHUB_RUN_ID}.${pruned[*]:+ Pruned: ${pruned[*]}.}"
    if git_ -C "$work/site" push -q origin HEAD:main; then
        echo "Published $name $version to maven.liberation-data.com${pruned[*]:+, and pruned ${pruned[*]}}."
        exit 0
    fi
    echo "The push to liberation-data/maven failed (try $attempt of 3), as when another release pushed first: publishing again on its new head."
    sleep $((attempt * 5))
done
echo "::error::Couldn't push to liberation-data/maven after 3 tries."
exit 1
