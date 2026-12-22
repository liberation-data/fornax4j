#!/usr/bin/env bash
# signing-key.sh: the key the release's publish job signs with (#1171). The release's signing key (SIGNING_KEY, an
# armored secret key, and SIGNING_PASSWORD) is a secret of the `release` environment alone, which a dry run doesn't
# enter: so a dry run signs with a throwaway key made here, and a release with the environment's key or not at all.
#
#   signing-key.sh run <key id file> -- <command...>
#       Runs <command> (the Gradle build that signs) with ORG_GRADLE_PROJECT_signingInMemoryKey and
#       ORG_GRADLE_PROJECT_signingInMemoryKeyPassword set, and writes the long id of the key they hold to <key id
#       file>, for check. With DRY_RUN=true: SIGNING_KEY and SIGNING_PASSWORD must be empty (the workflow gives a dry
#       run none; anything else is a workflow that hands a dry run the release's key), and the key is a new one, made in a
#       temporary GnuPG home that is deleted after. Otherwise SIGNING_KEY and SIGNING_PASSWORD must both be set: a
#       release with no key fails here, and never signs with a throwaway one. Exits with <command>'s exit.
#   signing-key.sh check <key id file> <dir>
#       Every .asc under <dir> is a signature by the key run used: its issuer is the id in <key id file>. In a dry run
#       that id must not be the release's (RELEASE_KEY_ID); in a release it must be.
#
# The release key's id is pinned below: a release signed by any other key (say, another project's put into the
# environment by mistake) fails at check, before anything is uploaded. A new release key changes it in the same pull
# request that says so. Needs gpg. Exit 0 done, 1 refused (each reason said), 64 usage.
set -euo pipefail
RELEASE_KEY_ID=D69F0A52E1FB250B
# signing-key-test.sh's stand-in for the release key, off GitHub Actions alone: a workflow can't move the pin
if [ -n "${SIGNING_TEST_RELEASE_KEY_ID:-}" ]; then
  [ -z "${GITHUB_ACTIONS:-}" ] || { echo "::error::SIGNING_TEST_RELEASE_KEY_ID is for the test, off GitHub Actions"; exit 1; }
  RELEASE_KEY_ID=$SIGNING_TEST_RELEASE_KEY_ID
fi

usage() { echo "usage: signing-key.sh run <key id file> -- <command...> | check <key id file> <dir>" >&2; exit 64; }
fail() { echo "::error::$*"; exit 1; }
dry() { [ "${DRY_RUN:-}" = true ]; }
# the issuer key ids (16 upper-case hex) of the signature in $1, one a line
issuers() {
  local home
  home=$(mktemp -d)
  GNUPGHOME=$home gpg --batch --list-packets -- "$1" 2> /dev/null | sed -n 's/.*:signature packet: .*keyid \([0-9A-Fa-f]\{16\}\).*/\1/p' | tr a-f A-F
  rm -rf "${home:?}"
}

case ${1:-} in
  run)
    [ $# -ge 4 ] && [ "$3" = -- ] || usage
    out=$2; shift 3
    if dry; then
      [ -z "${SIGNING_KEY:-}" ] || fail "A dry run was given SIGNING_KEY: the workflow must give a dry run none (it signs with a throwaway key)"
      [ -z "${SIGNING_PASSWORD:-}" ] || fail "A dry run was given SIGNING_PASSWORD: the workflow must give a dry run none (it signs with a throwaway key)"
      home=$(mktemp -d); trap 'gpgconf --homedir "$home" --kill all 2> /dev/null || true; rm -rf "${home:?}"' EXIT
      pw=$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n')
      [ -z "${GITHUB_ACTIONS:-}" ] || echo "::add-mask::$pw"
      GNUPGHOME=$home gpg --batch --quiet --pinentry-mode loopback --passphrase "$pw" \
          --quick-gen-key "Fornax4j dry run (throwaway) <dry-run@invalid>" ed25519 sign 1d 2> /dev/null \
          || fail "couldn't make a throwaway key"
      id=$(GNUPGHOME=$home gpg --batch --with-colons --list-secret-keys | awk -F: '$1 == "sec" { print toupper($5); exit }')
      [[ $id =~ ^[0-9A-F]{16}$ ]] || fail "couldn't read the throwaway key's id"
      [ "$id" != "$RELEASE_KEY_ID" ] || fail "the throwaway key has the release key's id"
      key=$(GNUPGHOME=$home gpg --batch --pinentry-mode loopback --passphrase "$pw" --armor --export-secret-keys "$id")
      echo "A dry run: signing with a throwaway key, $id"
    else
      [ -n "${SIGNING_KEY:-}" ] || fail "SIGNING_KEY isn't set in the release environment: a release signs with the release key or not at all"
      [ -n "${SIGNING_PASSWORD:-}" ] || fail "SIGNING_PASSWORD isn't set in the release environment"
      key=$SIGNING_KEY pw=$SIGNING_PASSWORD id=$RELEASE_KEY_ID
    fi
    unset SIGNING_KEY SIGNING_PASSWORD
    printf '%s\n' "$id" > "$out"
    rc=0
    ORG_GRADLE_PROJECT_signingInMemoryKey=$key ORG_GRADLE_PROJECT_signingInMemoryKeyPassword=$pw "$@" || rc=$?
    exit "$rc" ;;
  check)
    [ $# = 3 ] || usage
    want=$(cat -- "$2" 2> /dev/null) || fail "no key id in $2: run signing-key.sh run first"
    [[ $want =~ ^[0-9A-F]{16}$ ]] || fail "$2 doesn't hold a key id"
    if dry; then
      [ "$want" != "$RELEASE_KEY_ID" ] || fail "A dry run signed with the release key"
    else
      [ "$want" = "$RELEASE_KEY_ID" ] || fail "A release signed with $want, not the release key $RELEASE_KEY_ID"
    fi
    n=0
    while IFS= read -r -d '' f; do
      got=$(issuers "$f")
      [ "$got" = "$want" ] || fail "${f#"$3"/} is signed by ${got:-no key it can read}, not $want"
      n=$((n + 1))
    done < <(find "$3" -name '*.asc' -type f -print0)
    [ "$n" -gt 0 ] || fail "no signatures under $3"
    echo "All $n signatures are by $want$(dry && echo ' (a throwaway key: a dry run)')" ;;
  *) usage ;;
esac
