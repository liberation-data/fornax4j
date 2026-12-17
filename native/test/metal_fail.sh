#!/usr/bin/env bash
# Tests llama.cpp patch 0019 (a failed Metal command buffer is seen) on a Mac, with ggml's own API and no model: see
# metal_fail.cpp. For each n, builds llama.cpp's ggml with Metal and -DGGML_METAL_TEST_FAIL_NTH=n (its nth command buffer
# counts as failed) in engines-src/llama.cpp/build-metal-failtest-<n>, and runs the test against it.
#   native/test/metal_fail.sh [n ...]     (default: 1 3 1000000000; past 64 is "nothing fails")
# After native/build.sh metal llama, which applies the patches. Env: JOBS, SRC (default engines-src).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
S=${SRC:-$HERE/../../engines-src}/llama.cpp
JOBS=${JOBS:-$(getconf _NPROCESSORS_ONLN)}
[ "$(uname -s)" = Darwin ] || { echo "SKIPPED: Metal is macOS only"; exit 0; }
grep -q ggml_metal_failures "$S/ggml/src/ggml-metal/ggml-metal-context.h" \
    || { echo "$S isn't patched with 0019: run native/build.sh metal llama first" >&2; exit 1; }
bad=0
for n in ${@:-1 3 1000000000}; do
    case $n in ''|*[!0-9]*) echo "n must be a number: $n" >&2; exit 1 ;; esac
    b=$S/build-metal-failtest-$n
    mkdir -p "$b"
    # ggml alone (its own CMake project), static, so the test links the Metal backend and its counter directly. The .m
    # files are built as C (ggml enables no OBJC language); the OBJC flags are there in case a later ggml does.
    cmake -S "$S" -B "$b" -G Ninja -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DGGML_METAL=ON \
        -DGGML_METAL_EMBED_LIBRARY=ON -DGGML_BUILD_TESTS=OFF -DGGML_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF \
        -DLLAMA_BUILD_TOOLS=OFF -DLLAMA_BUILD_SERVER=OFF -DLLAMA_BUILD_COMMON=OFF -DLLAMA_CURL=OFF -DLLAMA_OPENSSL=OFF \
        -DCMAKE_C_FLAGS="-DGGML_METAL_TEST_FAIL_NTH=$n" -DCMAKE_OBJC_FLAGS="-DGGML_METAL_TEST_FAIL_NTH=$n" \
        > "$b/configure.log" 2>&1 || { tail -30 "$b/configure.log"; exit 1; }
    cmake --build "$b" -j "$JOBS" --target ggml > "$b/build.log" 2>&1 || { tail -30 "$b/build.log"; exit 1; }
    # the hook must be in: a build without it would pass n past the end and fail the rest for the wrong reason
    grep -rq -- "-DGGML_METAL_TEST_FAIL_NTH=$n" "$b/CMakeCache.txt" || { echo "n=$n: the define isn't in the build" >&2; exit 1; }
    c++ -std=c++17 -O1 -g -DGGML_METAL_TEST_FAIL_NTH="$n" "$HERE/metal_fail.cpp" -I"$S/ggml/include" \
        $(find "$b" -name 'libggml*.a' | sort) \
        -framework Metal -framework Foundation -framework MetalKit -framework Accelerate -o "$b/metal_fail"
    if "$b/metal_fail" > "$b/metal_fail.out" 2> "$b/metal_fail.log"; then
        echo "n=$n: $(tail -1 "$b/metal_fail.out")"
    else
        echo "n=$n: FAILED"; cat "$b/metal_fail.out"; grep -iE "error|fail|status" "$b/metal_fail.log" | head -20; bad=1
    fi
done
exit $bad
