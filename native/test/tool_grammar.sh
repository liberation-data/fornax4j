#!/usr/bin/env bash
# Tests patches 0029 (tool calls kept to tool_choice and parallel_tool_calls) and 0030 (tools with a response format)
# in llama.cpp's chat code, with no model: the grammars Qwen3's template gets for a request's tools, with parallel calls
# off, with a call required, and with a response format beside them. On
# llama.cpp's own copy of the template (models/templates). After native/build.sh cpu llama:  native/test/tool_grammar.sh
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; L=$SRC/llama.cpp; B=$L/${BUILD:-build-cpu}
OUT=$(mktemp -d "${TMPDIR:-/tmp}/tool_grammar.XXXXXX")
grep -q "Fornax: a required call comes first" "$L/common/chat-auto-parser-generator.cpp" \
    && grep -q "Fornax: tools with a response format" "$L/common/chat-auto-parser-generator.cpp" || { echo "llama.cpp: not patched, not run"; rm -rf "${OUT:?}"; exit 1; }
libs=$(for a in common/libllama-common.a common/libllama-common-base.a src/libllama.a ggml/src/libggml.a ggml/src/libggml-cpu.a ggml/src/libggml-base.a vendor/hash/libvendor-hash.a; do echo "$B/$a"; done)
rc=0
g++ -std=c++17 -O1 -g -w -I"$L/common" -I"$L/include" -I"$L/ggml/include" -I"$L/vendor" "$HERE/tool_grammar_test.cpp" \
        -Wl,--start-group $libs -Wl,--end-group -fopenmp -lm -lpthread -ldl -o "$OUT/t" || rc=2
for tmpl in Qwen-Qwen3-0.6B.jinja; do
    (( rc == 2 )) && break
    printf '== %-24s ' "$tmpl"; "$OUT/t" "$L/models/templates/$tmpl" 2> "$OUT/err" || { rc=1; tail -3 "$OUT/err"; }
done
rm -rf "${OUT:?}"
exit $rc
