#!/usr/bin/env bash
# Tests that a chat's response has llama-server's "timings" (#1086), measured in the engine, for a serial handle and a
# batched one's slots, through the built library, on the CPU, on a made-up model that chats. A second or two.
# After native/build.sh cpu llama; needs numpy:  native/test/timings.sh
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$HERE/../..; SRC=${SRC:-$ROOT/engines-src}
LIBS=${LIBS:-$ROOT/build/native/linux-$(uname -m)-cpu}
OUT=$(mktemp -d "${TMPDIR:-/tmp}/timings.XXXXXX") || exit 2
trap 'rm -rf "${OUT:?}"' EXIT
grep -q '"timings"' "$ROOT/fornax-llama/native/fornax_llama.cpp" || { echo "no timings: not run"; exit 1; }
python3 -I "$HERE/log_gguf.py" "$SRC/llama.cpp/gguf-py" "$OUT/m.gguf" \
    $'{% for m in messages %}<|im_start|>{{ m.role }}\n{{ m.content }}<|im_end|>\n{% endfor %}<|im_start|>assistant\n' \
    || { echo "m.gguf: not made (python3 with numpy, and $SRC/llama.cpp/gguf-py, are needed)"; exit 2; }
g++ -std=c++17 -O1 -g -Wall -Werror "$HERE/timings_test.cpp" -ldl -o "$OUT/t" || exit 2
"$OUT/t" "$LIBS/libfornax_llama.so" "$OUT/m.gguf"
