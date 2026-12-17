#!/usr/bin/env bash
# Tests patch 0030 (audio codes bounded, samples counted in int64_t) in ACE-Step's sources, under AddressSanitizer with
# undefined behaviour trapping, on the CPU: more audio codes than the longest song's are refused as they are read, a T past
# the silence latent however a count, duration or source would wrap it, a latent whose samples an int can't count by the
# decoders before any tile, and every tile's span is counted in int64_t. No model is loaded and nothing large is allocated.
# After native/build.sh cpu; needs gcc and libasan:  native/test/acestep_codes.sh
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; OUT=$(mktemp -d); bad=0
e=acestep.cpp; s=$SRC/$e/ggml/src; b=$SRC/$e/${BUILD:-build-cpu}; o=$OUT/$e; mkdir -p "$o"
grep -q "struct VAETileSpan" "$SRC/$e/src/vae.h" && grep -q "ACE_MAX_AUDIO_CODES" "$SRC/$e/src/pipeline-synth-ops.h" \
    || { echo "$e: not patched, not run"; rm -rf "${OUT:?}"; exit 1; }
v=$(find "$b" -name ggml-version.h | head -1); cpu=$(find "$b" -name 'libggml-cpu*.a' | head -1)
F="-O1 -g -w -D_GNU_SOURCE -fsanitize=address -I$s/../include -I$s ${v:+-I$(dirname "$v")} -DGGML_VERSION=\"0\" -DGGML_COMMIT=\"0\""
for c in ggml.c ggml-quants.c ggml-alloc.c; do gcc $F -c "$s/$c" -o "$o/$c.o" || bad=1; done
gcc $F -c "$SRC/$e/vendor/yyjson/yyjson.c" -o "$o/yyjson.c.o" || bad=1   # the request parser
for c in ggml.cpp ggml-backend.cpp ggml-backend-reg.cpp ggml-backend-dl.cpp ggml-backend-meta.cpp ggml-threading.cpp gguf.cpp ggml-opt.cpp ggml-ext.cpp; do
    [ ! -f "$s/$c" ] || g++ -std=c++17 $F -c "$s/$c" -o "$o/$c.o" || bad=1
done
# The rest of the engine's library, all but the ops, which the test compiles itself to reach their static functions
I="-I$SRC/$e/src -I$SRC/$e -I$SRC/$e/vendor/yyjson"
for c in request.cpp model-store.cpp pipeline-lm.cpp pipeline-synth.cpp pipeline-understand.cpp; do
    g++ -std=c++17 $F $I -c "$SRC/$e/src/$c" -o "$o/$c.o" || bad=1
done
g++ -std=c++17 $F -fsanitize=undefined -fsanitize-trap=undefined $I "$HERE/acestep_codes_test.cpp" "$o"/*.o \
        -Wl,--start-group "$cpu" -Wl,--end-group -fopenmp -lm -lpthread -ldl -o "$o/t" \
    && ASAN_OPTIONS=detect_leaks=1 "$o/t" 2> "$o/t.log" > "$o/t.out" && echo "$e acestep_codes_test: $(tail -1 "$o/t.out")" \
    || { echo "$e acestep_codes_test: FAILED"; grep -A12 "ERROR: \|runtime error" "$o/t.log" | head -20; tail -5 "$o/t.log"; cat "$o/t.out" 2>/dev/null; bad=1; }
rm -rf "${OUT:?}"
exit $bad
