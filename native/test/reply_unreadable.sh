#!/usr/bin/env bash
# Tests that a chat whose reply the chat parser can't read fails with 18, the model's failure, not 7, the request's
# (#1059): fornax_llama.cpp's own reading of a reply, built into the test, on llama.cpp's copies of gpt-oss's and Qwen3's
# templates, with no model. A second or two after the build.
# After native/build.sh cpu llama:  native/test/reply_unreadable.sh
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$HERE/../..; SRC=${SRC:-$ROOT/engines-src}; L=$SRC/llama.cpp; B=$L/${BUILD:-build-cpu}
SHIM=${SHIM:-$ROOT/fornax-llama/native/fornax_llama.cpp}
OUT=$(mktemp -d "${TMPDIR:-/tmp}/reply_unreadable.XXXXXX") || exit 2
trap 'rm -rf "${OUT:?}"' EXIT
libs=$(for a in tools/mtmd/libmtmd.a common/libllama-common.a common/libllama-common-base.a src/libllama.a \
                ggml/src/libggml.a ggml/src/libggml-cpu.a ggml/src/libggml-base.a; do echo "$B/$a"; done; find "$B/vendor" -name '*.a')
g++ -std=c++17 -O1 -g -w -DSHIM="\"$SHIM\"" -I"$ROOT/native" -I"$L/common" -I"$L/include" -I"$L/ggml/include" -I"$L/vendor" \
    -I"$L/tools/mtmd" "$HERE/reply_unreadable_test.cpp" -Wl,--start-group $libs -Wl,--end-group -fopenmp -lm -lpthread -ldl \
    -o "$OUT/t" || exit 2
"$OUT/t" "$L/models/templates"
