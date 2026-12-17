#!/usr/bin/env bash
# Tests native/fornax_failed.h (each shim's breaker) on the CPU, with stubs for the Metal count and the thread flag: see
# failed_test.cpp. Built under AddressSanitizer.
#   native/test/failed.sh
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$(mktemp -d)
trap 'rm -rf "${OUT:?}"' EXIT
FLAGS=(-std=c++17 -O1 -g -Wall -Wextra -Werror -fsanitize=address -fno-omit-frame-pointer -DFORNAX_GPU_TEST_COUNTER -I"$HERE/..")
${CXX:-c++} "${FLAGS[@]}" "$HERE/failed_test.cpp" -o "$OUT/flag"
"$OUT/flag"
# gpu_failures is each library's own: a weak external definition (an inline function's) is coalesced across macOS dylibs
${CXX:-c++} -std=c++17 -O0 -DFORNAX_GPU_TEST_COUNTER -I"$HERE/.." -c "$HERE/failed_test.cpp" -o "$OUT/failed_test.o"
nm -C "$OUT/failed_test.o" | grep -F 'fornax_failed::' | grep -F 'gpu_failures()' | grep -q ' t ' \
    || { echo "FAILED: fornax_failed.h's gpu_failures has external linkage"; nm -C "$OUT/failed_test.o" | grep -F gpu_failures; exit 1; }
echo "ok: gpu_failures has internal linkage"
# and so are the scopes, which read the library's own ggml's flag, and the count of loads that failed part-way
if nm -C "$OUT/failed_test.o" | grep -F 'fornax_failed::' | grep -F 'scope' | grep -E ' [A-Zu] '; then
    echo "FAILED: fornax_failed.h's scope or load_scope has external linkage"; exit 1
fi
echo "ok: scope and load_scope have internal linkage"
