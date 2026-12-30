#!/usr/bin/env bash
# Tests patch 0035 (no thought before a response format when thinking is off, #1392) in llama.cpp's chat code, with no
# model: with thinking off, the grammar of a json_schema request rejects a thought before the JSON and takes an empty
# one, which parses to the answer; with thinking on it takes a thought. On llama.cpp's copy of Gemma 4's 31B template
# (models/templates), as it is and without the empty thought it writes for thinking off, as E4B's template writes none;
# and on E4B's own template, read from its GGUF (native/test/templates).
# With GEMMA4_GGUF set to a Gemma 4 GGUF (E4B's), again on its own template and tokens, its vocabulary alone loaded.
# After native/build.sh cpu llama:  [GEMMA4_GGUF=<gemma-4-E4B-it .gguf>] native/test/gemma4_no_thought.sh
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; L=$SRC/llama.cpp; B=$L/${BUILD:-build-cpu}
OUT=$(mktemp -d "${TMPDIR:-/tmp}/gemma4_no_thought.XXXXXX")
libs=$(for a in common/libllama-common.a common/libllama-common-base.a src/libllama.a ggml/src/libggml.a ggml/src/libggml-cpu.a ggml/src/libggml-base.a vendor/hash/libvendor-hash.a; do echo "$B/$a"; done)
rc=0
g++ -std=c++17 -O1 -g -w -I"$L/common" -I"$L/include" -I"$L/ggml/include" -I"$L/vendor" "$HERE/gemma4_no_thought_test.cpp" \
        -Wl,--start-group $libs -Wl,--end-group -fopenmp -lm -lpthread -ldl -o "$OUT/t" || rc=2
if (( rc == 0 )); then
    printf '== %-28s ' google-gemma-4-31B-it.jinja; "$OUT/t" "$L/models/templates/google-gemma-4-31B-it.jinja" 2> "$OUT/err" || { rc=1; tail -3 "$OUT/err"; }
    printf '== %-28s ' ggml-org-gemma-4-E4B-it.jinja; "$OUT/t" "$HERE/templates/ggml-org-gemma-4-E4B-it.jinja" 2> "$OUT/err" || { rc=1; tail -3 "$OUT/err"; }
    if [ -n "${GEMMA4_GGUF:-}" ]; then
        printf '== %-28s ' "$(basename "$GEMMA4_GGUF")"; "$OUT/t" "$L/models/templates/google-gemma-4-31B-it.jinja" "$GEMMA4_GGUF" 2> "$OUT/err" || { rc=1; tail -3 "$OUT/err"; }
    fi
fi
rm -rf "${OUT:?}"
exit $rc
