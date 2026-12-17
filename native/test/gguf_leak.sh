#!/usr/bin/env bash
# Tests that llama.cpp's loader frees what the GGUF reader made for a model it then refuses, under AddressSanitizer, on the
# CPU, on made-up files, each from its path and from a FILE*: one with a key of the wrong type, refused after the read, and
# one whose tensor sizes can't be represented, refused by the read. Builds llama.cpp with ASan beside the CPU build
# (engines-src/llama.cpp/build-cpu-asan), from sources native/build.sh has patched. Needs gcc and libasan:
#   native/test/gguf_leak.sh [more files to refuse...]
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; s=$SRC/llama.cpp; b=$s/build-cpu-asan
OUT=$(mktemp -d "${TMPDIR:-/tmp}/gguf_leak.XXXXXX")
grep -q 'owned before anything below can throw' "$s/src/llama-model-loader.cpp" || { echo "llama.cpp not patched: not run"; exit 1; }
cmake -S "$s" -B "$b" -G Ninja -DCMAKE_BUILD_TYPE=RelWithDebInfo -DBUILD_SHARED_LIBS=OFF -DLLAMA_SANITIZE_ADDRESS=ON \
    -DGGML_SANITIZE_ADDRESS=ON -DGGML_OPENMP=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_TOOLS=OFF \
    -DLLAMA_BUILD_SERVER=OFF -DLLAMA_CURL=OFF > "$OUT/configure.log" 2>&1 || { tail -20 "$OUT/configure.log"; exit 2; }
cmake --build "$b" -j "${JOBS:-$(getconf _NPROCESSORS_ONLN)}" --target llama > "$OUT/build.log" 2>&1 || { tail -20 "$OUT/build.log"; exit 2; }
g++ -std=c++17 -g -fsanitize=address "$HERE/gguf_leak.cpp" -I"$s/include" -I"$s/ggml/include" \
    -Wl,--start-group $(find "$b" -name 'libllama.a' -o -name 'libggml*.a' | sort) -Wl,--end-group -lpthread -ldl -o "$OUT/t" || exit 2
# wrongkey: general.architecture a uint8, not text, and no tensors; dims: a tensor (8192, 0, 6701356245527298048)
python3 -I - "$OUT" <<'EOF' || exit 2
import struct, sys
def s(x): b = x.encode(); return struct.pack("<Q", len(b)) + b
open(sys.argv[1] + "/wrongkey.gguf", "wb").write(b"GGUF" + struct.pack("<IQQ", 3, 0, 1) + s("general.architecture")
                                               + struct.pack("<IB", 0, ord("o")))
open(sys.argv[1] + "/dims.gguf", "wb").write(b"GGUF" + struct.pack("<IQQ", 3, 1, 1) + s("general.architecture")
                                           + struct.pack("<I", 8) + s("llama") + s("b") + struct.pack("<I3qiQ", 3, 8192, 0,
                                           6701356245527298048, 0, 0))
EOF
ASAN_OPTIONS=detect_leaks=1 "$OUT/t" "$OUT/wrongkey.gguf" "$OUT/dims.gguf" "$@" 2> "$OUT/err"; rc=$?
grep -A8 "ERROR: " "$OUT/err" | head -30
[ $rc -lt 128 ] || echo "FAILED: the process ended by a signal ($rc)"
(( rc == 0 )) && echo "no leaks" || echo "FAILED ($rc)"
rm -rf "${OUT:?}"
exit $rc
