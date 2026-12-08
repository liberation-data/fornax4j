#!/usr/bin/env bash
# Tests patch 0029 (a replayed stream fits the context) in YuE2's sources, under AddressSanitizer with undefined behaviour
# trapping, on the CPU: a stream longer than the context is refused as it is parsed, a budget past it by the sampling check,
# a stream whose samples an int can't count by the decode before its buffer is sized and by the tiled decoder, and every
# tile's span is counted in int64_t. And patch 0030: a prompt with no room for its stage's budget is context-full, which
# the shim refuses as too long for the context. No model is loaded and nothing large is allocated.
# After native/build.sh cpu; needs gcc and libasan:  native/test/yue2_replay.sh
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; OUT=$(mktemp -d); bad=0
e=yue2.cpp; s=$SRC/$e/ggml/src; b=$SRC/$e/${BUILD:-build-cpu}; o=$OUT/$e; mkdir -p "$o"
grep -q "struct VAETileSpan" "$SRC/$e/src/vae.h" && grep -q "size_t max_frames" "$SRC/$e/src/pipeline.h" \
    && grep -q "throw lm_context_full" "$SRC/$e/src/generate.h" \
    || { echo "$e: not patched, not run"; rm -rf "${OUT:?}"; exit 1; }
v=$(find "$b" -name ggml-version.h | head -1); cpu=$(find "$b" -name 'libggml-cpu*.a' | head -1)
F="-O1 -g -w -D_GNU_SOURCE -fsanitize=address -I$s/../include -I$s ${v:+-I$(dirname "$v")} -DGGML_VERSION=\"0\" -DGGML_COMMIT=\"0\""
for c in ggml.c ggml-quants.c ggml-alloc.c; do gcc $F -c "$s/$c" -o "$o/$c.o" || bad=1; done
gcc $F -c "$SRC/$e/vendor/yyjson/yyjson.c" -o "$o/yyjson.c.o" || bad=1   # the request parser and the store's adapters
for c in ggml.cpp ggml-backend.cpp ggml-backend-reg.cpp ggml-backend-dl.cpp ggml-backend-meta.cpp ggml-threading.cpp gguf.cpp ggml-opt.cpp ggml-ext.cpp; do
    [ ! -f "$s/$c" ] || g++ -std=c++17 $F -c "$s/$c" -o "$o/$c.o" || bad=1
done
g++ -std=c++17 $F -fsanitize=undefined -fsanitize-trap=undefined -I"$SRC/$e/src" -I"$SRC/$e/vendor/yyjson" -I"$SRC/$e/vendor" "$HERE/yue2_replay_test.cpp" "$o"/*.o \
        -Wl,--start-group "$cpu" -Wl,--end-group -fopenmp -lm -lpthread -ldl -o "$o/t" \
    && ASAN_OPTIONS=detect_leaks=1 "$o/t" 2> "$o/t.log" > "$o/t.out" && echo "$e yue2_replay_test: $(tail -1 "$o/t.out")" \
    || { echo "$e yue2_replay_test: FAILED"; grep -A12 "ERROR: \|runtime error" "$o/t.log" | head -20; cat "$o/t.out" 2>/dev/null; bad=1; }
rm -rf "${OUT:?}"
exit $bad
