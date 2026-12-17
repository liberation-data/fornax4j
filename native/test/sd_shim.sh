#!/usr/bin/env bash
# Tests the fornax_sd shim (fornax-sd/native/fornax_sd.cpp, built into libstable-diffusion) on the CPU with no model:
# stubs for stable-diffusion.cpp's calls and for the flags its guard reads (sd_shim_test.cpp). Built under
# AddressSanitizer. Needs stable-diffusion.cpp's header: after native/build.sh fetches it.
#   native/test/sd_shim.sh
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}
OUT=$(mktemp -d "${TMPDIR:-/tmp}/sd_shim.XXXXXX")
trap 'rm -rf "${OUT:?}"' EXIT
${CXX:-c++} -std=c++17 -O1 -g -Wall -Wextra -Werror -fsanitize=address -fno-omit-frame-pointer -DFORNAX_GPU_TEST_COUNTER \
    -I"$HERE/.." -I"$HERE/../../fornax-sd/native" -I"$SRC/stable-diffusion.cpp/include" \
    "$HERE/sd_shim_test.cpp" "$HERE/../../fornax-sd/native/fornax_sd.cpp" -o "$OUT/t"
"$OUT/t"
