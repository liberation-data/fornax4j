#!/usr/bin/env bash
# Tests patch 0031 (freed KV cells are zeroed) in llama.cpp, on the CPU, on a made-up model whose token "d" has an
# infinite V: cells freed while holding it are read, masked, by the next decode, and without flash attention the CPU
# makes NaN of them unless they were zeroed. After seq_rm, a copy to another stream and a state restore, with flash
# attention off and on, unified and per-sequence caches; and a graph that zeroed cells isn't reused for one that zeroes
# none, but is for one that zeroes as many. Unpatched, the runs without flash attention fail. A second or two.
# After native/build.sh cpu llama; needs numpy:  native/test/zeroed_cells.sh
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); SRC=${SRC:-$HERE/../../engines-src}; L=$SRC/llama.cpp
B=${B:-$L/${BUILD:-build-cpu}}   # or B=<a CPU build tree of $L>
OUT=$(mktemp -d "${TMPDIR:-/tmp}/zeroed_cells.XXXXXX")
grep -q "Fornax (#875)" "$L/src/llama-kv-cache.cpp" \
    || { echo "llama.cpp: not patched, not run"; rm -rf "${OUT:?}"; exit 1; }
libs=$(for a in src/libllama.a ggml/src/libggml.a ggml/src/libggml-cpu.a ggml/src/libggml-base.a; do echo "$B/$a"; done)
rc=0
python3 -I "$HERE/novocab_gguf.py" "$L/gguf-py" "$OUT/m.gguf" --inf-v || rc=2
(( rc == 2 )) || g++ -std=c++17 -O1 -g -w -I"$L/include" -I"$L/ggml/include" "$HERE/zeroed_cells_test.cpp" \
        -Wl,--start-group $libs -Wl,--end-group -fopenmp -lm -lpthread -ldl -o "$OUT/t" || rc=2
(( rc == 2 )) || "$OUT/t" "$OUT/m.gguf" || rc=1
rm -rf "${OUT:?}"
exit $rc
