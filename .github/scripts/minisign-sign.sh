#!/usr/bin/env bash
# minisign-sign.sh <dir> <version> <file>...: signs each <file> in <dir> with minisign in legacy mode (-l: Ed25519 over
# the file itself, which fornax-api's Minisign checks with the JDK alone), writing <file>.minisig beside it with the
# trusted comment "file:<file> version:<version>", then checks every signature and its trusted comment (#1378). The
# release's publish job signs its downloads with it; portal-token-check.yml signs a throwaway file with it.
#
# The key is the release environment's (MINISIGN_SECRET_KEY, the key file, and MINISIGN_PASSWORD), which a dry run
# doesn't enter. With DRY_RUN=true both must be empty (the workflow gives a dry run none; anything else is a workflow
# that hands a dry run the release's key), and the key is a throwaway one made here, never the release's. Otherwise both
# must be set: a release with no key fails here, and never signs with a throwaway one. The key file is written in a
# folder of its own, readable by this user alone, and deleted when this ends, however it ends; the password reaches
# minisign on its stdin, never its command line, and neither is left in the environment of anything this runs. Every
# signature must verify with the key it must be: fornax4j-release.pub at the repository's root in a release, so one
# signed with any other key fails before anything is uploaded; the throwaway key's in a dry run.
#
# Needs minisign (0.11 or 2.x). Exit 0 signed and checked, 1 refused (each reason said), 64 usage.
set -euo pipefail
key=${MINISIGN_SECRET_KEY:-} pw=${MINISIGN_PASSWORD:-}
unset MINISIGN_SECRET_KEY MINISIGN_PASSWORD   # before anything runs: dirname below is a command too
here=$(cd "$(dirname "$0")" && pwd)
pub_release=$here/../../fornax4j-release.pub
# minisign-sign-test.sh's stand-in for fornax4j-release.pub, off GitHub Actions alone: a workflow can't move the pin
if [ -n "${MINISIGN_TEST_RELEASE_PUB:-}" ]; then
  [ -z "${GITHUB_ACTIONS:-}" ] || { echo "::error::MINISIGN_TEST_RELEASE_PUB is for the test, off GitHub Actions"; exit 1; }
  pub_release=$MINISIGN_TEST_RELEASE_PUB
fi

usage() { echo "usage: minisign-sign.sh <dir> <version> <file>..." >&2; exit 64; }
fail() { echo "::error::$*"; exit 1; }
[ $# -ge 3 ] || usage
dir=$1 version=$2; shift 2
[ -d "$dir" ] || fail "no folder $dir"
for f in "$@"; do
  [[ $f != */* ]] || fail "$f: a file name in $dir, not a path"
  [ -f "$dir/$f" ] || fail "$f is missing"
done

umask 077
keys=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/minisign.XXXXXX")
trap 'rm -rf "${keys:?}"' EXIT
if [ "${DRY_RUN:-}" = true ]; then
  [ -z "$key" ] && [ -z "$pw" ] || fail "A dry run was given the minisign key: the workflow must give a dry run none"
  # 0.11 (Ubuntu 24.04) makes Ed25519 keys alone; 2.x needs -E for one, as -l signs with Ed25519 alone
  help=$(minisign -h 2>&1 || true)
  ed=(); if grep -q -- '^-E ' <<< "$help"; then ed=(-E); fi
  minisign -G "${ed[@]}" -W -p "$keys/key.pub" -s "$keys/key" > /dev/null < /dev/null || fail "couldn't make a throwaway key"
  pub=$keys/key.pub
  [ "$(sed -n 2p "$pub")" != "$(sed -n 2p "$pub_release")" ] || fail "the throwaway key is the release key"
  echo "A dry run: signing with a throwaway minisign key, $(sed -n 's/.*public key //p' "$pub")"
else
  [ -n "$key" ] || fail "MINISIGN_SECRET_KEY isn't set in the release environment"
  [ -n "$pw" ] || fail "MINISIGN_PASSWORD isn't set in the release environment"
  printf '%s\n' "$key" > "$keys/key"
  pub=$pub_release
fi
key=

cd "$dir"
for f in "$@"; do
  sign=(minisign -S -l -s "$keys/key" -m "$f" -x "$f.minisig" -t "file:$f version:$version")
  if [ "${DRY_RUN:-}" = true ]; then
    "${sign[@]}" < /dev/null > /dev/null   # the throwaway key has no password
  else
    # printf is bash's own, so the password is on no command line: minisign reads it from its stdin
    printf '%s\n' "$pw" | "${sign[@]}" > /dev/null
  fi || fail "minisign couldn't sign $f: see above (a wrong MINISIGN_PASSWORD says \"Wrong password\")"
done
pw=
for f in "$@"; do
  comment=$(minisign -V -Q -p "$pub" -m "$f" -x "$f.minisig") \
    || fail "$f.minisig doesn't verify with ${pub##*/}: is the release environment's MINISIGN_SECRET_KEY the key of fornax4j-release.pub?"
  [ "$comment" = "file:$f version:$version" ] || fail "$f.minisig's trusted comment is '$comment'"
  echo "$f: signed, and verified with ${pub##*/}"
done
