#!/usr/bin/env bash
# Tests that a model whose vocabulary would end the process is refused (no abort), and that one newer than llama.cpp is
# refused with a plain error (fornax_llama_load.h, its mapping first on made-up lines), through the built llama and tts
# libraries, on the CPU, on made-up files. After native/build.sh cpu llama tts; needs numpy. Fixed builds only: without
# the fix the process ends.
#   native/test/novocab.sh
set -u
ulimit -c 1
rc=0
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$HERE/../..; LIBS=${LIBS:-$ROOT/build/native/linux-x86_64-cpu}; OUT=$(mktemp -d "${TMPDIR:-/tmp}/novocab.XXXXXX")
grep -q 'which isn.t a token itself' "$ROOT/native/fornax_llama_vocab.h" || { echo "not fixed: not run"; exit 1; }
g++ -std=c++17 -O1 -g "$HERE/novocab.cpp" -ldl -o "$OUT/t" || exit 2
g++ -std=c++17 -O1 -g -Wall -Werror -fsanitize=address -I"$ROOT/native" "$HERE/load_refusal_test.cpp" -o "$OUT/load_refusal" || exit 2
"$OUT/load_refusal" || rc=1
gen() { python3 -I "$HERE/novocab_gguf.py" "$ROOT/engines-src/llama.cpp/gguf-py" "$OUT/$1.gguf" ${2:+"$2"} || exit 2; }
gen vocab
run() {  # run <file> <llama's error, or -> <tts's error, or ->
    echo "== $1"; "$OUT/t" "$LIBS/libfornax_llama.so" "$LIBS/libfornax_tts.so" "$OUT/$1.gguf" "$2" "$3" "$OUT/vocab.gguf" 2> "$OUT/err"; local r=$?
    [ $r -lt 128 ] || { echo "FAILED: the process ended by a signal ($r)"; r=1; }; (( r == 0 )) || rc=$r
}
# Refused from the header, before llama.cpp loads it: llama.cpp takes both "no_vocab" and "none" for no vocabulary.
gen none --no-vocab; run none 'has no vocabulary' 'has no vocabulary'
gen none2 --no-vocab=none; run none2 'has no vocabulary' 'has no vocabulary'
gen notokens --no-tokens; run notokens 'has no tokens' 'has no tokens'
gen bertbyte --bert-byte; run bertbyte 'no byte tokens' 'no byte tokens'
gen dup --dup-token; run dup 'has the text of an earlier one' 'has the text of an earlier one'
gen rwkvgap --rwkv-gap; run rwkvgap 'starts with byte 10, which' 'starts with byte 10, which'
# Refused after the load.
gen nobos --no-bos; run nobos 'has no BOS token' 'has no BOS token'
gen noeos --no-eos; run noeos 'has no EOS token' 'has no EOS token'
gen bert --bert; run bert 'has no SEP token' 'has no SEP token'
# Arrays of the wrong type: the check reads none of them (where reading one would assert), and llama.cpp refuses each.
gen tokensint --tokens-int; run tokensint 'unable to load model' 'unable to load model'
gen bertstrtypes --bert-str-types; run bertstrtypes 'unable to load model' 'unable to load model'
# A model newer than this llama.cpp: refused by llama.cpp as it loads, and the error says so in plain words, with the name
# the model gives (fornax_llama_load.h).
gen unknownpre --unknown-pre; run unknownpre "needs a newer Fornax4j engine: its tokenizer 'fornax-unknown-pre' is unknown" \
    "needs a newer Fornax4j engine: its tokenizer 'fornax-unknown-pre' is unknown"
gen unknowntok --unknown-tokenizer
run unknowntok "needs a newer Fornax4j engine: its tokenizer model 'fornax-unknown-tokenizer' is unknown" \
    "needs a newer Fornax4j engine: its tokenizer model 'fornax-unknown-tokenizer' is unknown"
gen unknownarch --unknown-arch
run unknownarch "needs a newer Fornax4j engine: its architecture 'fornax-unknown-arch' is unknown" \
    "needs a newer Fornax4j engine: its architecture 'fornax-unknown-arch' is unknown"
# The controls: each loads.
run vocab - -
gen rwkv --rwkv; run rwkv - -
rm -rf "${OUT:?}"
exit $rc
