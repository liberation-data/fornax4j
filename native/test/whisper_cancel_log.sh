#!/usr/bin/env bash
# Tests that a cancelled whisper transcription doesn't log whisper.cpp's stop as an error, and that one that really fails
# still logs its error, in one thread or beside a cancelled one in another (fornax4j#913): through the fornax_whisper shim
# built by native/build.sh cpu, and whisper's tiny.en model, on the CPU (whisper_cancel_log_test.cpp). Skipped when
# either is missing.
#   native/test/whisper_cancel_log.sh [ggml model]
# Env: LIBS (the built libraries' folder).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); LIBS=${LIBS:-$HERE/../../build/native/linux-$(uname -m)-cpu}
LIB=$LIBS/libfornax_whisper.so; [ -e "$LIB" ] || LIB=$LIBS/libfornax_whisper.dylib
MODEL=${1:-$(ls "${HF_HUB_CACHE:-${HF_HOME:-$HOME/.cache/huggingface}/hub}"/models--ggerganov--whisper.cpp/snapshots/*/ggml-tiny.en.bin 2>/dev/null | head -1)}
[ -e "$LIB" ] || { echo "skipped: no fornax_whisper shim in $LIBS (native/build.sh cpu whisper)"; exit 0; }
[ -n "$MODEL" ] && [ -e "$MODEL" ] || { echo "skipped: no ggml-tiny.en.bin in the Hugging Face cache"; exit 0; }
OUT=$(mktemp -d "${TMPDIR:-/tmp}/whisper_cancel_log.XXXXXX")
trap 'rm -rf "${OUT:?}"' EXIT
${CXX:-c++} -std=c++17 -O1 -g -Wall -Wextra -Werror -pthread -I"$HERE/../../fornax-whisper/native" \
    "$HERE/whisper_cancel_log_test.cpp" -o "$OUT/t" -ldl
env -u FORNAX_VERBOSE "$OUT/t" "$LIB" "$MODEL" "$OUT/stderr"
