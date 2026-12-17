#!/usr/bin/env bash
# Tests that a model file whose tensor sizes can't be represented is refused with an error, not a signal, as each engine
# opens it: through the built libraries' creates, on the CPU, on made-up files. A well-formed file gets past the GGUF
# reader, and the llama one loads. After native/build.sh cpu; needs numpy for the llama control. Fixed builds only: without
# the fix the process ends.
#   native/test/gguf_dims.sh [more files to refuse...]
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$HERE/../..; LIBS=${LIBS:-$ROOT/build/native/linux-x86_64-cpu}; OUT=$(mktemp -d "${TMPDIR:-/tmp}/gguf_dims.XXXXXX")
SHAPE='incorrect shape for a tensor'   # the GGUF reader's error for one
for e in llama.cpp whisper.cpp stable-diffusion.cpp acestep.cpp yue2.cpp stems.cpp; do
    grep -q "so a 0 doesn't hide it" "$ROOT/engines-src/$e/ggml/src/gguf.cpp" || { echo "$e not fixed: not run"; exit 1; }
done
g++ -std=c++17 -O1 -g "$HERE/gguf_dims.cpp" -ldl -o "$OUT/t" || exit 2
python3 -I "$ROOT/native/test/novocab_gguf.py" "$ROOT/engines-src/llama.cpp/gguf-py" "$OUT/vocab.gguf" || exit 2
# GGUF v3, a llama architecture, and these tensors (F32 unless said), the data aligned after them:
#   zero:  (8, 0) and (8192, 0, 6701356245527298048): the 0 made the product of the rest pass the reader's check
#   edge:  (2, 4611686018427387903) of I8: a product of exactly what the check allowed (the I8 size fits a size_t)
#   near:  (2, 3074457345618258602) of I8: the largest second dimension ggml_new_tensor takes after a 2, past the reader
#   good:  (8, 0) and (8, 1), with its data: the control, a tensor of no elements among it
python3 -I - "$OUT" <<'EOF' || exit 2
import struct, sys
def s(x): b = x.encode(); return struct.pack("<Q", len(b)) + b
def gguf(path, tensors, data=b""):  # tensors: (name, dims, ggml type)
    out = b"GGUF" + struct.pack("<IQQ", 3, len(tensors), 1) + s("general.architecture") + struct.pack("<I", 8) + s("llama")
    for name, dims, typ in tensors:
        out += s(name) + struct.pack("<I", len(dims)) + struct.pack(f"<{len(dims)}q", *dims) + struct.pack("<iQ", typ, 0)
    out += b"\0" * (-len(out) % 32) + data
    open(path, "wb").write(out)
gguf(sys.argv[1] + "/zero.gguf", [("a", (8, 0), 0), ("b", (8192, 0, 6701356245527298048), 0)])
gguf(sys.argv[1] + "/edge.gguf", [("a", (2, 4611686018427387903), 24)])
gguf(sys.argv[1] + "/near.gguf", [("a", (2, 3074457345618258602), 24)])
gguf(sys.argv[1] + "/good.gguf", [("z", (8, 0), 0), ("a", (8, 1), 0)], b"\0" * 32)
EOF
rc=0
run() {  # run <engine> <library> <file> <refuse|load|open>
    echo "== $1 $(basename "$3")"; "$OUT/t" "$1" "$LIBS/$2" "$3" "$4" 2> "$OUT/err"; local r=$?
    [ $r -lt 128 ] || { echo "FAILED: the process ended by a signal ($r)"; tail -3 "$OUT/err"; r=1; }
    # whisper.cpp reads its own format, not GGUF, so its reader is never reached
    if [ $r = 0 ] && [ "$1" != whisper ]; then
        if [ "$4" = refuse ]; then grep -q "$SHAPE" "$OUT/err" || { echo "FAILED: refused, but not by the GGUF reader"; tail -3 "$OUT/err"; r=1; }
        else ! grep -q "$SHAPE" "$OUT/err" || { echo "FAILED: the GGUF reader refused it"; r=1; }; fi
    fi
    (( r == 0 )) || rc=$r
}
for f in "$OUT/zero.gguf" "$OUT/edge.gguf" "$@"; do
    run llama libfornax_llama.so "$f" refuse
    run tts libfornax_tts.so "$f" refuse
    run sd libstable-diffusion.so "$f" refuse
    run acestep libfornax_acestep.so "$f" refuse
    run yue2 libfornax_yue2.so "$f" refuse
    run demucs libfornax_demucs.so "$f" refuse
    run whisper libfornax_whisper.so "$f" refuse
done
# The controls.
run llama libfornax_llama.so "$OUT/vocab.gguf" load
for e in "tts libfornax_tts.so" "sd libstable-diffusion.so" "acestep libfornax_acestep.so" "yue2 libfornax_yue2.so" \
         "demucs libfornax_demucs.so"; do
    run ${e% *} ${e#* } "$OUT/good.gguf" open
done
for e in "llama libfornax_llama.so" "tts libfornax_tts.so" "sd libstable-diffusion.so" "acestep libfornax_acestep.so" \
         "yue2 libfornax_yue2.so" "demucs libfornax_demucs.so"; do
    run ${e% *} ${e#* } "$OUT/near.gguf" open
done
rm -rf "${OUT:?}"
exit $rc
