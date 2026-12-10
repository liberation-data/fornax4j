#!/usr/bin/env bash
# Tests that the LTX template fits its keyframes smoothly (fornax4j#725, patch 0032). It runs the template's own
# fit_keyframe, read from the patched video_helpers.dgl, through sd_dgl_run on a one-pixel checkerboard halved in size.
# Lanczos with antialiasing averages it to grey, where nearest neighbour would keep black and white. It also checks
# that video_ltx.dgl fits both keyframes with it. Needs no model and no GPU. Run it after native/build.sh has built sd:
#   native/test/ltx_keyframe.sh [backend]   (default vulkan; or LIBS=<dir with libstable-diffusion>)
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$(cd "$HERE/../.." && pwd); SRC=${SRC:-$ROOT/engines-src}
OS=$(uname -s | tr A-Z a-z); [ "$OS" = darwin ] && OS=macos   # build.sh's <os>
LIB=${LIBS:-$ROOT/build/native/$OS-$(uname -m)-${1:-vulkan}}
TEMPLATES=$SRC/stable-diffusion.cpp/src/api/templates
for frame in first_frame last_frame; do
    grep -q "fit_keyframe($frame, width, height)" "$TEMPLATES/video_ltx.dgl" \
        || { echo "FAIL: video_ltx.dgl doesn't fit $frame with fit_keyframe" >&2; exit 1; }
done
OUT=$(mktemp -d "${TMPDIR:-/tmp}/ltx_keyframe.XXXXXX")
trap 'rm -rf "${OUT:?}"' EXIT
${CXX:-c++} -std=c++17 -O1 -g -Wall -Wextra -Werror -I"$SRC/stable-diffusion.cpp/include" \
    "$HERE/ltx_keyframe_test.cpp" -L"$LIB" -lstable-diffusion -Wl,-rpath,"$LIB" -o "$OUT/t"
"$OUT/t" "$TEMPLATES/video_helpers.dgl"
