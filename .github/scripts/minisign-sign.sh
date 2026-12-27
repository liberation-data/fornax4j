#!/usr/bin/env bash
# minisign-sign.sh <dir> <version> <file>...: signs each <file> in <dir> with minisign in legacy mode (-l: Ed25519 over
# the file itself, which fornax-api's Minisign checks with the JDK alone), writing <file>.minisig beside it with the
# trusted comment "file:<file> version:<version>", then checks every signature and its trusted comment (#1378). The
# release's publish job signs its downloads with it; portal-token-check.yml signs a throwaway file with it.
#
# The key is the release environment's (MINISIGN_SECRET_KEY, the key file, and MINISIGN_PASSWORD), which a dry run
# doesn't enter. With DRY_RUN=true both must be empty (the workflow gives a dry run none; anything else is a workflow
# that hands a dry run the release's key), and the key is a throwaway one made here, never the release's. Otherwise both
# must be set: a release with no key fails here, and never signs with a throwaway one.
#
# The key and password are copied out of the environment first of all, and held only while the release's files are
# signed: that is one loop of bash builtins and minisign, and they are unset after it. minisign reads the key from a
# pipe (-s /dev/fd/3, which bash's own printf writes to) and the password from its stdin, so neither is ever written to
# disk, nor on any command line, nor in the environment of anything this runs; every other command runs after the
# unset. Every signature must verify with the key it must be: fornax4j-release.pub at the repository's root in a
# release, so one signed with any other key fails before anything is uploaded; the throwaway key's in a dry run.
#
# Needs minisign (0.11 or 2.x). Exit 0 signed and checked, 1 refused (each reason said), 64 usage.
set -euo pipefail
key=${MINISIGN_SECRET_KEY:-} pw=${MINISIGN_PASSWORD:-}
unset MINISIGN_SECRET_KEY MINISIGN_PASSWORD

# Bash builtins alone from here until `unset key pw` below, but for minisign signing with the release's key.
usage() { echo "usage: minisign-sign.sh <dir> <version> <file>..." >&2; exit 64; }
fail() { echo "::error::$*"; exit 1; }
[ $# -ge 3 ] || usage
dir=$1 version=$2; shift 2
[ -d "$dir" ] || fail "no folder $dir"
for f in "$@"; do
  [[ $f != */* ]] || fail "$f: a file name in $dir, not a path"
  [ -f "$dir/$f" ] || fail "$f is missing"
done
# minisign-sign-test.sh's stand-in for fornax4j-release.pub, off GitHub Actions alone: a workflow can't move the pin
[ -z "${MINISIGN_TEST_RELEASE_PUB:-}" ] || [ -z "${GITHUB_ACTIONS:-}" ] \
  || fail "MINISIGN_TEST_RELEASE_PUB is for the test, off GitHub Actions"
dry_run=false; [ "${DRY_RUN:-}" != true ] || dry_run=true

if [ $dry_run = true ]; then
  [ -z "$key" ] && [ -z "$pw" ] || fail "A dry run was given the minisign key: the workflow must give a dry run none"
else
  [ -n "$key" ] || fail "MINISIGN_SECRET_KEY isn't set in the release environment"
  [ -n "$pw" ] || fail "MINISIGN_PASSWORD isn't set in the release environment"
  for f in "$@"; do
    # The password on minisign's stdin, the key on its fd 3, each written by bash's own printf (a pipe's and a process
    # substitution's subshell run the builtin, and exec nothing).
    printf '%s\n' "$pw" | minisign -S -l -s /dev/fd/3 -m "$dir/$f" -x "$dir/$f.minisig" \
        -t "file:$f version:$version" 3< <(printf '%s\n' "$key") > /dev/null \
      || fail "minisign couldn't sign $f: see above (a wrong MINISIGN_PASSWORD says \"Wrong password\")"
  done
fi
unset key pw
# No secret from here on.

here=$(cd "$(dirname "$0")" && pwd)
pub_release=${MINISIGN_TEST_RELEASE_PUB:-$here/../../fornax4j-release.pub}
cd "$dir"
if [ $dry_run = true ]; then
  keys=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/minisign.XXXXXX")
  trap 'rm -rf "${keys:?}"' EXIT
  # 0.11 (Ubuntu 24.04) makes Ed25519 keys alone; 2.x needs -E for one, as -l signs with Ed25519 alone
  help=$(minisign -h 2>&1 || true)
  ed=(); if grep -q -- '^-E ' <<< "$help"; then ed=(-E); fi
  minisign -G "${ed[@]}" -W -p "$keys/key.pub" -s "$keys/key" > /dev/null < /dev/null || fail "couldn't make a throwaway key"
  pub=$keys/key.pub
  [ "$(sed -n 2p "$pub")" != "$(sed -n 2p "$pub_release")" ] || fail "the throwaway key is the release key"
  echo "A dry run: signing with a throwaway minisign key, $(sed -n 's/.*public key //p' "$pub")"
  for f in "$@"; do
    # the throwaway key has no password
    minisign -S -l -s "$keys/key" -m "$f" -x "$f.minisig" -t "file:$f version:$version" < /dev/null > /dev/null \
      || fail "minisign couldn't sign $f with the throwaway key: see above"
  done
else
  pub=$pub_release
fi
for f in "$@"; do
  comment=$(minisign -V -Q -p "$pub" -m "$f" -x "$f.minisig") \
    || fail "$f.minisig doesn't verify with ${pub##*/}: is the release environment's MINISIGN_SECRET_KEY the key of fornax4j-release.pub?"
  [ "$comment" = "file:$f version:$version" ] || fail "$f.minisig's trusted comment is '$comment'"
  echo "$f: signed, and verified with ${pub##*/}"
done
