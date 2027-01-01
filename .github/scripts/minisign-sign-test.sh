#!/usr/bin/env bash
# minisign-sign.sh with keys made here: a release signs with the key it is given, each file's .minisig verifying with
# the release's public key and naming the file and version; a release with no key or password, a wrong password, or a
# key that isn't the release's fails; a dry run given a key fails, and otherwise signs with a throwaway key that
# fornax4j-release.pub doesn't verify; nothing it leaves on disk holds the key; files it can't sign are refused; a
# throwaway key minisign can't make, sign with, or that is the release's, and a trusted comment other than the one asked
# for, fail; the key and password reach no command it runs but minisign, and minisign neither on its command line. A
# stand-in for fornax4j-release.pub (MINISIGN_TEST_RELEASE_PUB) is taken off GitHub Actions alone. Needs minisign.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
rm=$(command -v rm) d=$(mktemp -d); trap '"$rm" -rf "${d:?}"' EXIT   # not the stand-in rm below
unset GITHUB_ACTIONS MINISIGN_SECRET_KEY MINISIGN_PASSWORD MINISIGN_TEST_RELEASE_PUB DRY_RUN
export TMPDIR=$d/tmp RUNNER_TEMP=$d/tmp
mkdir "$TMPDIR"
bad() { echo "FAILED: $*"; exit 1; }
# expect <exit> <text> <args...>: minisign-sign.sh <args>, its output in $out
expect() {
  local want=$1 text=$2 got=0; shift 2
  out=$("$here/minisign-sign.sh" "$@" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || bad "expected $want and '$text', got $got: $out"
}
help=$(minisign -h 2>&1 || true)
ed=(); if grep -q -- '^-E ' <<< "$help"; then ed=(-E); fi
# keygen <name> <password>: $d/<name>.pub and $d/<name>.key, with that password
keygen() { printf '%s\n%s\n' "$2" "$2" | minisign -G "${ed[@]}" -f -p "$d/$1.pub" -s "$d/$1.key" > /dev/null 2>&1; }
keygen release 'pass word'
keygen other 'other'
# fresh: $d/dist with two files to sign, no signatures
fresh() { rm -rf "$d/dist"; mkdir "$d/dist"; printf '{}\n' > "$d/dist/manifest.json"; printf 'x\n' > "$d/dist/a b.zip"; }

# a release: signed with the key given, verified with the release's public key, the trusted comment naming each file
fresh
export MINISIGN_TEST_RELEASE_PUB=$d/release.pub
MINISIGN_SECRET_KEY=$(cat "$d/release.key") MINISIGN_PASSWORD='pass word' \
  expect 0 "a b.zip: signed, and verified with release.pub" "$d/dist" 1.2.3 manifest.json "a b.zip"
for f in manifest.json "a b.zip"; do
  [ "$(minisign -V -Q -p "$d/release.pub" -m "$d/dist/$f" -x "$d/dist/$f.minisig")" = "file:$f version:1.2.3" ] \
    || bad "$f.minisig: not the release key's, or the wrong trusted comment"
  # legacy mode: algorithm Ed, which fornax-api's Minisign reads
  [ "$(sed -n 2p "$d/dist/$f.minisig" | base64 -d | head -c 2)" = Ed ] || bad "$f.minisig isn't legacy mode"
done
# ... and nothing on disk holds the key: minisign read it from a pipe. TMPDIR and RUNNER_TEMP are left empty, and the
# only file with the key's secret line is the one it was read from here.
keyline=$(sed -n 2p "$d/release.key")
[ -z "$(ls -A "$TMPDIR")" ] || bad "it wrote in TMPDIR: $(ls -A "$TMPDIR")"
[ "$(grep -rlF -- "$keyline" "$d")" = "$d/release.key" ] || bad "the key was written to disk: $(grep -rlF -- "$keyline" "$d")"
# ... the key and password never reach the environment of any command it runs (under any name), nor a command line,
# minisign's included; and no command but minisign gets fd 3, the key's pipe. printf and cat are here too: run from PATH
# rather than as bash's builtins, they would be given the key or password as an argument. PATH is the stand-ins alone
# (and bash, the script's own interpreter), so a command the script runs that has none here fails the test.
mkdir "$d/bin"
ln -s "$(command -v bash)" "$d/bin/bash"
for c in minisign dirname mktemp sed grep rm printf cat; do
  cat > "$d/bin/$c" << EOF
#!/usr/bin/env bash
for s in 'pass word' $(printf %q "$keyline"); do
  [[ \$(export -p) != *"\$s"* ]] || { echo "$c was given a secret in its environment"; exit 9; }
  [[ "\$*" != *"\$s"* ]] || { echo "$c was given a secret on its command line"; exit 9; }
done
[ $c = minisign ] || [ ! -e /dev/fd/3 ] || { echo "$c was given fd 3"; exit 9; }
exec $(printf %q "$(command -v "$c")") "\$@"
EOF
  chmod +x "$d/bin/$c"
done
fresh
MINISIGN_SECRET_KEY=$(cat "$d/release.key") MINISIGN_PASSWORD='pass word' PATH=$d/bin \
  expect 0 "manifest.json: signed" "$d/dist" 1.2.3 manifest.json
fresh
PATH=$d/bin DRY_RUN=true expect 0 "manifest.json: signed" "$d/dist" 1.2.3 manifest.json
rm -rf "${d:?}/bin"

# a release with no key, no password, or the wrong password: refused, and nothing verifies
fresh
MINISIGN_PASSWORD=x expect 1 "MINISIGN_SECRET_KEY isn't set in the release environment" "$d/dist" 1.2.3 manifest.json
MINISIGN_SECRET_KEY=$(cat "$d/release.key") expect 1 "MINISIGN_PASSWORD isn't set in the release environment" "$d/dist" 1.2.3 manifest.json
MINISIGN_SECRET_KEY=$(cat "$d/release.key") MINISIGN_PASSWORD=wrong expect 1 "minisign couldn't sign manifest.json" "$d/dist" 1.2.3 manifest.json
[ -z "$(ls -A "$TMPDIR")" ] || bad "it wrote in TMPDIR on a failure: $(ls -A "$TMPDIR")"
# ... signed by a key that isn't the release's: refused, before anything could be uploaded
MINISIGN_SECRET_KEY=$(cat "$d/other.key") MINISIGN_PASSWORD=other \
  expect 1 "manifest.json.minisig doesn't verify with release.pub" "$d/dist" 1.2.3 manifest.json

# a dry run given the key, or only its password: refused
fresh
DRY_RUN=true MINISIGN_SECRET_KEY=$(cat "$d/release.key") expect 1 "A dry run was given the minisign key" "$d/dist" 1.2.3 manifest.json
DRY_RUN=true MINISIGN_PASSWORD=x expect 1 "A dry run was given the minisign key" "$d/dist" 1.2.3 manifest.json
# ... otherwise a throwaway key, whose signature the release's public key refuses
DRY_RUN=true expect 0 "A dry run: signing with a throwaway minisign key" "$d/dist" 0.4.10 manifest.json "a b.zip"
[[ $out == *"manifest.json: signed, and verified with key.pub"* ]] || bad "the dry run's check: $out"
! minisign -V -q -p "$d/release.pub" -m "$d/dist/manifest.json" -x "$d/dist/manifest.json.minisig" 2> /dev/null \
  || bad "a dry run's signature verifies with the release key"
[ -z "$(ls -A "$TMPDIR")" ] || bad "the throwaway key's folder was left behind: $(ls -A "$TMPDIR")"
# ... and the repository's own fornax4j-release.pub isn't the throwaway's
unset MINISIGN_TEST_RELEASE_PUB
fresh; DRY_RUN=true expect 0 "A dry run" "$d/dist" 0.4.10 manifest.json
export MINISIGN_TEST_RELEASE_PUB=$d/release.pub

# the stand-in for fornax4j-release.pub isn't taken on GitHub Actions
fresh
GITHUB_ACTIONS=true MINISIGN_SECRET_KEY=$(cat "$d/release.key") MINISIGN_PASSWORD='pass word' \
  expect 1 "MINISIGN_TEST_RELEASE_PUB is for the test" "$d/dist" 1.2.3 manifest.json
# ... and without it, a key that isn't the repository's fails
unset MINISIGN_TEST_RELEASE_PUB
MINISIGN_SECRET_KEY=$(cat "$d/release.key") MINISIGN_PASSWORD='pass word' \
  expect 1 "manifest.json.minisig doesn't verify with fornax4j-release.pub" "$d/dist" 1.2.3 manifest.json
export MINISIGN_TEST_RELEASE_PUB=$d/release.pub

# minisign that goes wrong ($FAKE): a throwaway key it can't make, a throwaway key that is the release's, a throwaway
# key it can't sign with, a trusted comment other than the one asked for
mkdir "$d/fake"
cat > "$d/fake/minisign" << EOF
#!/usr/bin/env bash
a=("\$@")
case "\$FAKE \$1" in
  "nokey -G") exit 1 ;;
  "releasekey -G") $(printf %q "$(command -v minisign)") "\$@" || exit; cp $(printf %q "$d/release.pub") "\${a[\$# - 3]}"; exit ;;
  "nosign -S") exit 1 ;;
  "comment -S") for i in "\${!a[@]}"; do [ "\${a[i]}" != -t ] || a[i+1]="file:other version:0"; done ;;
esac
exec $(printf %q "$(command -v minisign)") "\${a[@]}"
EOF
chmod +x "$d/fake/minisign"
fresh
FAKE=nokey PATH=$d/fake:$PATH DRY_RUN=true expect 1 "couldn't make a throwaway key" "$d/dist" 1.2.3 manifest.json
FAKE=releasekey PATH=$d/fake:$PATH DRY_RUN=true expect 1 "the throwaway key is the release key" "$d/dist" 1.2.3 manifest.json
FAKE=nosign PATH=$d/fake:$PATH DRY_RUN=true expect 1 "minisign couldn't sign manifest.json with the throwaway key" "$d/dist" 1.2.3 manifest.json
FAKE=comment PATH=$d/fake:$PATH MINISIGN_SECRET_KEY=$(cat "$d/release.key") MINISIGN_PASSWORD='pass word' \
  expect 1 "manifest.json.minisig's trusted comment is 'file:other version:0'" "$d/dist" 1.2.3 manifest.json
[ -z "$(ls -A "$TMPDIR")" ] || bad "it left something in TMPDIR: $(ls -A "$TMPDIR")"

# files it can't sign: missing, a path, no folder; and usage
fresh
DRY_RUN=true expect 1 "SHA256SUMS is missing" "$d/dist" 1.2.3 manifest.json SHA256SUMS
DRY_RUN=true expect 1 "../x: a file name" "$d/dist" 1.2.3 ../x
DRY_RUN=true expect 1 "no folder $d/none" "$d/none" 1.2.3 manifest.json
expect 64 "usage" "$d/dist" 1.2.3
echo "minisign-sign.sh: all pass"
