#!/usr/bin/env bash
# Tests that a Chatterbox backbone with no BOS, the start of its speech, is refused (no crash) through the built tts
# library, on the CPU, on made-up files; one with a BOS still loads; and a multilingual one with fewer tokens than its
# start-of-text token, or whose mmproj has no whole speech position, fails each request. After native/build.sh cpu tts;
# needs numpy. Fixed builds only: without the fix the refusal is missing, and speech from such a backbone ends the
# process.
#   native/test/nobos.sh
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$HERE/../..; LIBS=${LIBS:-$ROOT/build/native/linux-x86_64-cpu}; OUT=$(mktemp -d "${TMPDIR:-/tmp}/nobos.XXXXXX")
grep -q 'no start-of-speech token' "$ROOT/fornax-tts/native/fornax_tts.cpp" || { echo "not fixed: not run"; exit 1; }
g++ -std=c++17 -O1 -g "$HERE/nobos.cpp" -ldl -o "$OUT/t" || exit 2
GGUF_PY=$ROOT/engines-src/llama.cpp/gguf-py
for m in "" --mtl --mtl-no-speech --mtl-narrow; do
    python3 -I "$HERE/nobos_mmproj.py" "$GGUF_PY" "$OUT/mmproj$m.gguf" $m || exit 2
done
gen() { python3 -I "$HERE/novocab_gguf.py" "$GGUF_PY" "$OUT/$1.gguf" ${2:+"$2"} || exit 2; }
rc=0
run() {  # run <backbone> <the error, or -> [<mmproj option> <what each of two requests logs>]
    echo "== $1 ${3:-}"; "$OUT/t" "$LIBS/libfornax_tts.so" "$OUT/$1.gguf" "$OUT/mmproj${3:-}.gguf" "$2" ${3:+speak} 2> "$OUT/err"
    local r=$?
    [ $r -lt 128 ] || { echo "FAILED: the process ended by a signal ($r)"; r=1; }
    if [ -n "${3:-}" ] && [ "$(grep -c "$4" "$OUT/err")" != 2 ]; then echo "FAILED: not each request logged: $4"; r=1; fi
    (( r == 0 )) || rc=$r
}
# No BOS: the RWKV tokenizer has none; a "llama" one of one token has its default (1) out of range, which llama.cpp
# drops. Neither adds one, so the vocabulary check before passes them.
gen rwkv --rwkv; run rwkv 'no start-of-speech token'
gen nobos --no-bos-unadded; run nobos 'no start-of-speech token'
# The control: a BOS (1), so it loads.
gen vocab; run vocab -
# Multilingual, before its speaker is read: the start of text (255) is past the backbone's 9 tokens, or the speech
# positions can't be read. The tables are read again by the second request, not taken as read by the first.
gen speech --speech
run speech - --mtl 'backbone and mmproj do not match'
run speech - --mtl-no-speech 'speech_pos_emb read failed'
# Past the start of text (257 tokens), with a speech position narrower than the backbone.
gen speechmtl --speech-mtl; run speechmtl - --mtl-narrow 'backbone and mmproj do not match'
rm -rf "${OUT:?}"
exit $rc
