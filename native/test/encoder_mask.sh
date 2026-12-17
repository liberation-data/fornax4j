#!/usr/bin/env bash
# Tests patch 0026 (encoder masks sized in size_t) in ACE-Step's text encoder, under AddressSanitizer, on the CPU: the
# causal mask at 46,341 tokens, the first length whose S * S passes INT_MAX, built whole and right. No model is loaded.
# It takes about 10 GB of memory for a minute or two.
# After native/build.sh cpu; needs gcc and libasan:  native/test/encoder_mask.sh [tokens]
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; OUT=$(mktemp -d); bad=0
e=acestep.cpp; s=$SRC/$e/ggml/src; b=$SRC/$e/${BUILD:-build-cpu}; o=$OUT/$e; mkdir -p "$o"
if ! grep -q "mask_data((size_t) S \* S)" "$SRC/$e/src/qwen3-enc.h"; then echo "$e: not patched, not run"; exit 1; fi
v=$(find "$b" -name ggml-version.h | head -1); cpu=$(find "$b" -name 'libggml-cpu*.a' | head -1)
F="-O1 -g -w -D_GNU_SOURCE -fsanitize=address -I$s/../include -I$s ${v:+-I$(dirname "$v")} -DGGML_VERSION=\"0\" -DGGML_COMMIT=\"0\""
for c in ggml.c ggml-quants.c ggml-alloc.c; do gcc $F -c "$s/$c" -o "$o/$c.o" || bad=1; done
for c in ggml.cpp ggml-backend.cpp ggml-backend-reg.cpp ggml-backend-dl.cpp ggml-backend-meta.cpp ggml-threading.cpp gguf.cpp ggml-opt.cpp ggml-ext.cpp; do
    [ ! -f "$s/$c" ] || g++ -std=c++17 $F -c "$s/$c" -o "$o/$c.o" || bad=1
done
g++ -std=c++17 $F -I"$SRC/$e/src" "$HERE/encoder_mask_test.cpp" "$o"/*.o -Wl,--start-group "$cpu" -Wl,--end-group -fopenmp -lm -lpthread -ldl -o "$o/t" \
    && ASAN_OPTIONS=detect_leaks=0:allocator_may_return_null=1 "$o/t" "$@" 2> "$o/t.log" > "$o/t.out" && echo "$e encoder_mask_test: $(tail -1 "$o/t.out")" \
    || { echo "$e encoder_mask_test: FAILED"; grep -A12 "ERROR: " "$o/t.log" | head -20; tail -5 "$o/t.log"; cat "$o/t.out" 2>/dev/null; bad=1; }
rm -rf "${OUT:?}"
exit $bad
