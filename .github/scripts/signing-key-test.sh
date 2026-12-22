#!/usr/bin/env bash
# signing-key.sh with keys made here and a stand-in for the Gradle build that signs (it imports the key it is handed
# and signs a few files): a dry run signs with a throwaway key and never the release's; a release with no key fails
# before it builds; check refuses a signature by any key but the one run used, and a release key that isn't the pinned
# one. SIGNING_TEST_RELEASE_KEY_ID stands in for the pinned id, as no test can sign with the real key.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d)
trap 'for h in "$d"/gpg-*; do gpgconf --homedir "$h" --kill all 2> /dev/null || true; done; rm -rf "${d:?}"' EXIT
unset GITHUB_ACTIONS SIGNING_KEY SIGNING_PASSWORD SIGNING_TEST_RELEASE_KEY_ID DRY_RUN
bad() { echo "FAILED: $*"; exit 1; }
# expect <exit> <text> <args...>: signing-key.sh <args>, its output in $out
expect() {
  local want=$1 text=$2 got=0; shift 2
  out=$("$here/signing-key.sh" "$@" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || bad "expected $want and '$text', got $got: $out"
}
# the stand-in build: signs $d/repo's files with the key in ORG_GRADLE_PROJECT_signingInMemoryKey, as Gradle would
cat > "$d/build.sh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
# the build gets the key as Gradle's properties alone
[ -z "${SIGNING_KEY:-}${SIGNING_PASSWORD:-}" ] || { echo "the build was given SIGNING_KEY or SIGNING_PASSWORD"; exit 9; }
h=$(mktemp -d "$1/gpg-build.XXXX")
printf '%s' "$ORG_GRADLE_PROJECT_signingInMemoryKey" | GNUPGHOME=$h gpg --batch --quiet --pinentry-mode loopback \
    --passphrase "$ORG_GRADLE_PROJECT_signingInMemoryKeyPassword" --import 2> /dev/null
rm -rf "$1/repo"; mkdir -p "$1/repo/a/1"
for f in a-1.pom a-1.jar; do
  echo "$f" > "$1/repo/a/1/$f"
  GNUPGHOME=$h gpg --batch --quiet --pinentry-mode loopback --passphrase "$ORG_GRADLE_PROJECT_signingInMemoryKeyPassword" \
      --armor --detach-sign -o "$1/repo/a/1/$f.asc" "$1/repo/a/1/$f"
done
touch "$1/built"
SH
chmod +x "$d/build.sh"
# a key of our own, standing in for the release's: its armored secret key, password and long id
mkkey() {   # <name>: $d/<name>.key, $d/<name>.id
  local h="$d/gpg-$1"; mkdir -m 700 "$h"
  GNUPGHOME=$h gpg --batch --quiet --pinentry-mode loopback --passphrase pw-$1 --quick-gen-key "$1 <$1@invalid>" ed25519 sign 1d 2> /dev/null
  GNUPGHOME=$h gpg --batch --with-colons --list-secret-keys 2> /dev/null | awk -F: '$1 == "sec" { print toupper($5); exit }' > "$d/$1.id"
  GNUPGHOME=$h gpg --batch --pinentry-mode loopback --passphrase pw-$1 --armor --export-secret-keys "$(cat "$d/$1.id")" > "$d/$1.key"
}
mkkey release; mkkey other
rel=$(cat "$d/release.id")

# a dry run: a throwaway key, not the release's, and every signature by it
DRY_RUN=true SIGNING_TEST_RELEASE_KEY_ID=$rel expect 0 "signing with a throwaway key" run "$d/id" -- "$d/build.sh" "$d"
[ -f "$d/built" ] || bad "the build didn't run"
[ "$(cat "$d/id")" != "$rel" ] || bad "the dry run's key is the release's"
DRY_RUN=true SIGNING_TEST_RELEASE_KEY_ID=$rel expect 0 "All 2 signatures are by $(cat "$d/id") (a throwaway key: a dry run)" check "$d/id" "$d/repo"
# ... its GnuPG home (and check's) deleted after: TMPDIR left empty
mkdir "$d/tmp"
TMPDIR=$d/tmp DRY_RUN=true expect 0 "throwaway" run "$d/id" -- "$d/build.sh" "$d"
TMPDIR=$d/tmp DRY_RUN=true expect 0 "All 2 signatures" check "$d/id" "$d/repo"
[ -z "$(ls -A "$d/tmp")" ] || bad "left behind: $(ls -A "$d/tmp")"
# ... the command's exit is run's
out=$(DRY_RUN=true "$here/signing-key.sh" run "$d/id" -- sh -c 'exit 3' 2>&1) && got=0 || got=$?
[ "$got" = 3 ] || bad "a failing build's exit: $got $out"
# ... each run a new one
cp "$d/id" "$d/id-first"
DRY_RUN=true expect 0 "throwaway" run "$d/id" -- "$d/build.sh" "$d"
[ "$(cat "$d/id")" != "$(cat "$d/id-first")" ] || bad "two dry runs made the same key"
# ... handed the release key: refused, nothing built
rm -f "$d/built"
DRY_RUN=true SIGNING_KEY=$(cat "$d/release.key") SIGNING_PASSWORD=pw-release expect 1 "A dry run was given SIGNING_KEY" run "$d/id" -- "$d/build.sh" "$d"
[ ! -f "$d/built" ] || bad "built with the release key in a dry run"
DRY_RUN=true SIGNING_PASSWORD=pw-release expect 1 "A dry run was given SIGNING_PASSWORD" run "$d/id" -- "$d/build.sh" "$d"
[ ! -f "$d/built" ] || bad "built with the release key's password in a dry run"
# ... and a dry run's check refuses the release key's id, and signatures that aren't the id's
echo "$rel" > "$d/id-rel"
DRY_RUN=true SIGNING_TEST_RELEASE_KEY_ID=$rel expect 1 "A dry run signed with the release key" check "$d/id-rel" "$d/repo"
cat "$d/other.id" > "$d/id-other"
DRY_RUN=true expect 1 "is signed by" check "$d/id-other" "$d/repo"

# a release: the environment's key, which must be the pinned one
SIGNING_KEY=$(cat "$d/release.key") SIGNING_PASSWORD=pw-release SIGNING_TEST_RELEASE_KEY_ID=$rel expect 0 "" run "$d/id" -- "$d/build.sh" "$d"
[ "$(cat "$d/id")" = "$rel" ] || bad "a release's id file: $(cat "$d/id")"
SIGNING_TEST_RELEASE_KEY_ID=$rel expect 0 "All 2 signatures are by $rel" check "$d/id" "$d/repo"
# ... a signature by the release key and another beside it in one .asc: refused
GNUPGHOME=$d/gpg-other gpg --batch --quiet --pinentry-mode loopback --passphrase pw-other --armor --detach-sign \
    -o "$d/extra.asc" "$d/repo/a/1/a-1.pom"
cat "$d/extra.asc" >> "$d/repo/a/1/a-1.pom.asc"
SIGNING_TEST_RELEASE_KEY_ID=$rel expect 1 "a/1/a-1.pom.asc is signed by $rel" check "$d/id" "$d/repo"
# ... with SIGNING_KEY or SIGNING_PASSWORD missing: fails before the build, never a throwaway key
for unset_one in SIGNING_KEY SIGNING_PASSWORD; do
  rm -f "$d/built" "$d/id"
  vars=(SIGNING_KEY="$(cat "$d/release.key")" SIGNING_PASSWORD=pw-release)
  [ "$unset_one" = SIGNING_KEY ] && vars=("${vars[1]}") || vars=("${vars[0]}")
  out=$(env "${vars[@]}" SIGNING_TEST_RELEASE_KEY_ID="$rel" "$here/signing-key.sh" run "$d/id" -- "$d/build.sh" "$d" 2>&1) && got=0 || got=$?
  [ "$got" = 1 ] && [[ $out == *"$unset_one isn't set in the release environment"* ]] || bad "a release without $unset_one: $got $out"
  [ ! -f "$d/built" ] && [ ! -f "$d/id" ] || bad "a release without $unset_one built or wrote an id"
  [[ $out != *throwaway* ]] || bad "a release without $unset_one fell back to a throwaway key: $out"
done
# ... signed by another key (say another project's, put in the environment by mistake): check refuses it
SIGNING_KEY=$(cat "$d/other.key") SIGNING_PASSWORD=pw-other SIGNING_TEST_RELEASE_KEY_ID=$rel expect 0 "" run "$d/id" -- "$d/build.sh" "$d"
SIGNING_TEST_RELEASE_KEY_ID=$rel expect 1 "is signed by $(cat "$d/other.id"), not $rel" check "$d/id" "$d/repo"
# ... and against the real pin: an id file naming it, signatures by our key, refused
echo D69F0A52E1FB250B > "$d/id-pin"
expect 1 "is signed by $(cat "$d/other.id"), not D69F0A52E1FB250B" check "$d/id-pin" "$d/repo"
# a release whose id file names another key than the pin
SIGNING_TEST_RELEASE_KEY_ID=$rel expect 1 "A release signed with $(cat "$d/other.id"), not the release key" check "$d/id-other" "$d/repo"

# check's other refusals: no id file, a garbled one, no signatures, a signature it can't read
expect 1 "no key id in" check "$d/none" "$d/repo"
echo nope > "$d/id-bad"; expect 1 "doesn't hold a key id" check "$d/id-bad" "$d/repo"
mkdir -p "$d/empty"; DRY_RUN=true expect 1 "no signatures under" check "$d/id-other" "$d/empty"
echo "not a signature" > "$d/repo/a/1/a-1.jar.asc"; DRY_RUN=true expect 1 "is signed by no key it can read" check "$d/id-other" "$d/repo"
# the test's stand-in for the pin is refused on GitHub Actions
GITHUB_ACTIONS=true SIGNING_TEST_RELEASE_KEY_ID=$rel expect 1 "is for the test" check "$d/id" "$d/repo"
# usage
expect 64 "usage:" run "$d/id" "$d/build.sh"
expect 64 "usage:" check "$d/id"
expect 64 "usage:" sign
echo "signing-key.sh: all pass"
