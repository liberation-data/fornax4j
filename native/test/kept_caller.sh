#!/usr/bin/env bash
# Tests that a chat's kept prompt start belongs to its caller (#1130), through the built llama library, on the CPU, on a
# made-up model that chats: kept for the same caller, read whole for another, on a serial handle and in slots. A few
# seconds. After native/build.sh cpu llama; needs numpy.
#   native/test/kept_caller.sh
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$HERE/../..; SRC=${SRC:-$ROOT/engines-src}
LIBS=${LIBS:-$ROOT/build/native/linux-x86_64-cpu}; OUT=$(mktemp -d "${TMPDIR:-/tmp}/kept_caller.XXXXXX")
rc=0
python3 -I "$HERE/log_gguf.py" "$SRC/llama.cpp/gguf-py" "$OUT/m.gguf" \
    $'{% for m in messages %}<|im_start|>{{ m.role }}\n{{ m.content }}<|im_end|>\n{% endfor %}<|im_start|>assistant\n' || rc=2
(( rc == 2 )) || g++ -std=c++17 -O1 -g "$HERE/kept_caller_test.cpp" -ldl -o "$OUT/t" || rc=2
(( rc == 2 )) || "$OUT/t" "$LIBS/libfornax_llama.so" "$OUT/m.gguf" 2> "$OUT/err" || { rc=$?; tail -5 "$OUT/err"; }
rm -rf "${OUT:?}"
exit $rc
