#!/usr/bin/env bash
# Tests patch 0010 (a graph context is freed once) in ACE-Step's and YuE2's VAE decoder and encoder, under AddressSanitizer, on the CPU:
# the next graph's malloc is made to fail, then the next call and free must not free the cached graph context again. No model is loaded.
# After native/build.sh cpu; needs gcc and libasan:  native/test/vae.sh [engine ...]
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; OUT=$(mktemp -d); bad=0
for e in ${@:-acestep.cpp yue2.cpp}; do
    s=$SRC/$e/ggml/src; b=$SRC/$e/${BUILD:-build-cpu}; o=$OUT/$e; mkdir -p "$o"
    grep -q "if what follows fails, the next call or free" "$SRC/$e/src/vae.h" || { echo "$e: not patched, not run"; bad=1; continue; }
    v=$(find "$b" -name ggml-version.h | head -1); cpu=$(find "$b" -name 'libggml-cpu*.a' | head -1)
    F="-O1 -g -w -D_GNU_SOURCE -fsanitize=address -I$s/../include -I$s ${v:+-I$(dirname "$v")} -DGGML_VERSION=\"0\" -DGGML_COMMIT=\"0\""
    for c in ggml.c ggml-quants.c ggml-alloc.c; do gcc $F -c "$s/$c" -o "$o/$c.o" || bad=1; done
    for c in ggml.cpp ggml-backend.cpp ggml-backend-reg.cpp ggml-backend-dl.cpp ggml-backend-meta.cpp ggml-threading.cpp gguf.cpp ggml-opt.cpp ggml-ext.cpp; do
        [ ! -f "$s/$c" ] || g++ -std=c++17 $F -c "$s/$c" -o "$o/$c.o" || bad=1
    done
    for x in "" -DONLY_ASAN; do   # with the state checked, and with it left to AddressSanitizer
        g++ -std=c++17 $F $x -I"$SRC/$e/src" "$HERE/vae_graph_test.cpp" "$o"/*.o -Wl,--start-group "$cpu" -Wl,--end-group -fopenmp -lm -lpthread -ldl -o "$o/t" \
            && ASAN_OPTIONS=detect_leaks=0 "$o/t" 2> "$o/t.log" > "$o/t.out" && echo "$e vae_graph_test $x: $(tail -1 "$o/t.out")" \
            || { echo "$e vae_graph_test $x: FAILED"; grep -A12 "ERROR: " "$o/t.log" | head -20; cat "$o/t.out" 2>/dev/null; bad=1; }
    done
done
rm -rf "${OUT:?}"
exit $bad
