#!/usr/bin/env bash
# Tests patches 0014 (out of memory fails the call) and 0018 (a failed load frees what it made) in ACE-Step's and YuE2's sources,
# under AddressSanitizer, on the CPU: weights, a KV cache or a graph that can't be had throws engine_failed or fails the call,
# frees what it made, and the model takes the next call; a load whose weights don't fit, or whose file lacks a tensor, frees
# what it made, and the next load works. The allocation calls are hooked, the models are tiny ones the test makes. One process
# a test, leaks checked.
# After native/build.sh cpu; needs gcc and libasan:  native/test/exits.sh [engine ...]
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; OUT=$(mktemp -d); bad=0
for e in ${@:-acestep.cpp yue2.cpp}; do
    s=$SRC/$e/ggml/src; b=$SRC/$e/${BUILD:-build-cpu}; o=$OUT/$e; mkdir -p "$o"
    grep -q "the language model's graph doesn't fit in memory" "$SRC/$e/src/qwen3-lm.h" || { echo "$e: not patched, not run"; bad=1; continue; }
    v=$(find "$b" -name ggml-version.h | head -1); cpu=$(find "$b" -name 'libggml-cpu*.a' | head -1)
    F="-O1 -g -w -D_GNU_SOURCE -fsanitize=address -I$s/../include -I$s ${v:+-I$(dirname "$v")} -DGGML_VERSION=\"0\" -DGGML_COMMIT=\"0\""
    for c in ggml.c ggml-quants.c ggml-alloc.c; do gcc $F -c "$s/$c" -o "$o/$c.o" || bad=1; done
    gcc $F -c "$SRC/$e/vendor/yyjson/yyjson.c" -o "$o/yyjson.c.o" || bad=1   # the store's model files name adapters in JSON
    for c in ggml.cpp ggml-backend.cpp ggml-backend-reg.cpp ggml-backend-dl.cpp ggml-backend-meta.cpp ggml-threading.cpp gguf.cpp ggml-opt.cpp ggml-ext.cpp; do
        [ ! -f "$s/$c" ] || g++ -std=c++17 $F -c "$s/$c" -o "$o/$c.o" || bad=1
    done
    g++ -std=c++17 $F -I"$SRC/$e/src" -I"$SRC/$e/vendor/yyjson" "$HERE/exits_test.cpp" "$o"/*.o -Wl,--start-group "$cpu" -Wl,--end-group -fopenmp -lm -lpthread -ldl -o "$o/t" \
        || { echo "$e exits_test: doesn't build"; bad=1; continue; }
    for t in $("$o/t"); do
        mkdir -p "$o/$t"
        ASAN_OPTIONS=detect_leaks=1 "$o/t" "$t" "$o/$t" 2> "$o/$t.log" > "$o/$t.out" && echo "$e exits_test $t: $(tail -1 "$o/$t.out")" \
            || { echo "$e exits_test $t: FAILED"; grep -A12 "ERROR: \|GGML_ASSERT\|FATAL" "$o/$t.log" | head -20; cat "$o/$t.out" 2>/dev/null; bad=1; }
    done
done
rm -rf "${OUT:?}"
exit $bad
