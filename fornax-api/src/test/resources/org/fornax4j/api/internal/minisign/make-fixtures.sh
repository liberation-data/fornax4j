#!/usr/bin/env bash
# Makes MinisignTest's fixtures with minisign (#1378): a throwaway key pair made here, whose public key (test.pub) is
# kept and whose secret key is deleted at the end, so nothing can sign with it again; a file and its legacy signature
# (minisign -S -l, as releases sign); the same with one byte changed in the file, the signature, the trusted comment or
# its signature; a signature by a second throwaway key; a prehashed one (minisign -S without -l); a truncated and a
# garbled one; a manifest.json signed as the release workflow signs one, "file:manifest.json version:0.4.10"; and the
# same manifest signed naming a version no release has, "0.04.10" (bad-version.minisig). Run from this folder; it
# rewrites every fixture, as a new key can't sign the old ones. Made with Fedora 45's minisign 2.0.1 (-E, Ed25519
# keys); minisign 0.11 makes the same.
set -euo pipefail
command -v minisign > /dev/null || { echo "needs minisign"; exit 1; }
tmp=$(mktemp -d); trap 'rm -rf "${tmp:?}"' EXIT
keygen() {   # keygen <pub> <key>: an Ed25519 key pair with no password; 0.11 has no -E, 2.0.1 needs it for Ed25519
  local help; help=$(minisign -h 2>&1 || true)
  if grep -q -- '^-E ' <<< "$help"; then minisign -G -E -W -f -p "$1" -s "$2" > /dev/null
  else minisign -G -W -f -p "$1" -s "$2" > /dev/null; fi
}
keygen test.pub "$tmp/test.key"
keygen "$tmp/other.pub" "$tmp/other.key"
sign() {   # sign <key> <sig> [-l]
  minisign -S "${@:3}" -s "$1" -m good.txt -x "$2" -c "signature from MinisignTest's throwaway key" \
      -t "file:good.txt version:test" > /dev/null
}
# change <line> <column> <in> <out>: the base64 character at <column> (1-based) of <line> swapped for another
change() {
  awk -v l="$1" -v c="$2" 'NR == l { ch = substr($0, c, 1); $0 = substr($0, 1, c - 1) (ch == "A" ? "B" : "A") substr($0, c + 1) } { print }' "$3" > "$4"
}

printf 'The file MinisignTest checks signatures of.\n' > good.txt
sign "$tmp/test.key" good.txt.minisig -l
sed 's/checks/checkS/' good.txt > changed-file.txt
change 2 60 good.txt.minisig changed-signature.minisig
sed '3s/version:test/version:tesT/' good.txt.minisig > changed-comment.minisig
change 4 20 good.txt.minisig changed-global.minisig
sign "$tmp/other.key" other-key.minisig -l
sign "$tmp/test.key" prehashed.minisig
head -c 150 good.txt.minisig > truncated.minisig
sed '2s/.*/not base64 at all!/' good.txt.minisig > garbled.minisig
printf '{"format": 1, "version": "0.4.10"}\n' > manifest.json
minisign -S -l -s "$tmp/test.key" -m manifest.json -x manifest.json.minisig -t "file:manifest.json version:0.4.10" > /dev/null
minisign -S -l -s "$tmp/test.key" -m manifest.json -x bad-version.minisig -t "file:manifest.json version:0.04.10" > /dev/null
minisign -V -q -p test.pub -m good.txt -x good.txt.minisig
minisign -V -q -p test.pub -m manifest.json -x manifest.json.minisig
echo "made with key $(sed -n 's/.*public key //p' test.pub)"
