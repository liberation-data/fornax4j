#!/usr/bin/env bash
# Tests native/fornax_poll.h (the song shims' cancel poll, which ticks the run's progress callback) on the CPU, with no
# engine: see poll_test.cpp. Built under AddressSanitizer.
#   native/test/poll.sh
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$(mktemp -d "${TMPDIR:-/tmp}/poll.XXXXXX")
trap 'rm -rf "${OUT:?}"' EXIT
${CXX:-c++} -std=c++17 -O1 -g -Wall -Wextra -Werror -fsanitize=address -fno-omit-frame-pointer -I"$HERE/.." \
    "$HERE/poll_test.cpp" -o "$OUT/t"
"$OUT/t"
