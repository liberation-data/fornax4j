#!/usr/bin/env bash
# Tests the fornax_acestep shim (fornax-acestep/native/fornax_acestep.cpp) on the CPU with no model: stubs for
# acestep.cpp's LM, DiT and VAE calls and for the flags its guard reads, with acestep.cpp's request parser
# (acestep_shim_test.cpp). Built under AddressSanitizer. Needs acestep.cpp's sources, patched: after native/build.sh
# fetches them. Nothing of ggml is built or linked.
#   native/test/acestep_shim.sh
# Env: SRC (the engines' sources, native/build.sh's).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; s=$SRC/acestep.cpp
grep -q "ops_count_audio_codes" "$s/src/pipeline-synth-ops.h" || { echo "acestep.cpp: not patched, not run"; exit 1; }
OUT=$(mktemp -d "${TMPDIR:-/tmp}/acestep_shim.XXXXXX")
trap 'rm -rf "${OUT:?}"' EXIT
${CC:-cc} -O1 -g -fsanitize=address -fno-omit-frame-pointer -c "$s/vendor/yyjson/yyjson.c" -o "$OUT/yyjson.o"
${CXX:-c++} -std=c++17 -O1 -g -Wall -Wextra -Werror -fsanitize=address -fno-omit-frame-pointer -DFORNAX_GPU_TEST_COUNTER \
    -I"$HERE/.." -I"$HERE/../../fornax-acestep/native" -isystem "$s/src" -isystem "$s" -isystem "$s/ggml/include" \
    -isystem "$s/vendor/yyjson" \
    "$HERE/acestep_shim_test.cpp" "$HERE/../../fornax-acestep/native/fornax_acestep.cpp" "$s/src/request.cpp" "$OUT/yyjson.o" \
    -o "$OUT/t"
"$OUT/t"
