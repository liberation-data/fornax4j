#!/usr/bin/env bash
# Tests patch 0034 (gpt-oss tool calls whose recipient has no functions. namespace, #1046) in llama.cpp's chat code, with
# no model: a reply in that form, fed as the runtime feeds it, is the request's tool call; the namespaced form still is,
# and to=assistant and an undeclared name aren't. On llama.cpp's own copy of gpt-oss's template (models/templates).
# With GPT_OSS_GGUF set to gpt-oss's GGUF, again on its own template and tokens, its vocabulary alone loaded (no weights).
# After native/build.sh cpu llama:  [GPT_OSS_GGUF=<gpt-oss-20b .gguf>] native/test/gptoss_recipient.sh
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; L=$SRC/llama.cpp; B=$L/${BUILD:-build-cpu}
OUT=$(mktemp -d "${TMPDIR:-/tmp}/gptoss_recipient.XXXXXX")
grep -q "tool-call-in-channel-bare" "$L/common/parsers/gpt-oss.cpp" || { echo "llama.cpp: not patched, not run"; rm -rf "${OUT:?}"; exit 1; }
libs=$(for a in common/libllama-common.a common/libllama-common-base.a src/libllama.a ggml/src/libggml.a ggml/src/libggml-cpu.a ggml/src/libggml-base.a vendor/hash/libvendor-hash.a; do echo "$B/$a"; done)
rc=0
g++ -std=c++17 -O1 -g -w -I"$L/common" -I"$L/include" -I"$L/ggml/include" -I"$L/vendor" "$HERE/gptoss_recipient_test.cpp" \
        -Wl,--start-group $libs -Wl,--end-group -fopenmp -lm -lpthread -ldl -o "$OUT/t" || rc=2
if (( rc == 0 )); then
    printf '== %-28s ' openai-gpt-oss-120b.jinja; "$OUT/t" "$L/models/templates/openai-gpt-oss-120b.jinja" 2> "$OUT/err" || { rc=1; tail -3 "$OUT/err"; }
    if [ -n "${GPT_OSS_GGUF:-}" ]; then
        printf '== %-28s ' "$(basename "$GPT_OSS_GGUF")"; "$OUT/t" "$L/models/templates/openai-gpt-oss-120b.jinja" "$GPT_OSS_GGUF" 2> "$OUT/err" || { rc=1; tail -3 "$OUT/err"; }
    fi
fi
rm -rf "${OUT:?}"
exit $rc
