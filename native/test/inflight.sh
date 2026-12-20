#!/usr/bin/env bash
# Tests the bound on Vulkan submissions in flight (stable-diffusion.cpp's patch 0034, fornax4j#1091) on the first Vulkan
# GPU: inflight_test.cpp runs a chain of 64 matmuls, 32 submissions (GGML_VK_MAX_NODES_PER_SUBMIT=1), with
#   1. no bound (GGML_VK_MAX_INFLIGHT=0): upstream's ggml-vulkan, the reference;
#   2. the default (GGML_VK_MAX_INFLIGHT unset): never more than 4 in flight, and 4 reached;
#   3. a bound of 1: never more than 1;
#   4. a bound of 64, so large that it holds nothing back: more than 4 in flight, or the chain doesn't queue up on this
#      GPU and 2 proves nothing (on a Radeon 8060S all 32 were in flight at once);
#   5. GGML_VK_MAX_INFLIGHT=x, which isn't a count: a warning, and the default kept;
# and then one long matmul that a 2 ms submit budget (0033) records in pieces, each submitted on its own, with no bound
# and with the default: the pieces too never more than 4 in flight. What is in flight is what the backend logs just
# after each submission (GGML_VK_SUBMIT_BUDGET_LOG): each of its last submissions whose fence isn't yet signalled. Each
# output must be byte-equal to the unbounded run's: the submissions are the same, only when they are submitted changes.
# Every submission is a few ms, far under amdgpu's 2 s job timeout, so it's safe by day.
# Builds against the static ggml of stable-diffusion.cpp built with native/build.sh vulkan sd:
#   native/test/inflight.sh
# Under heavy-lock on a shared machine: ~/.local/bin/heavy-lock --gpu --mem 8 vk-inflight -- native/test/inflight.sh
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$(cd "$HERE/../.." && pwd); SRC=${SRC:-$ROOT/engines-src}
S=$SRC/stable-diffusion.cpp; B=$S/build-vulkan
OUT=$(mktemp -d "${TMPDIR:-/tmp}/inflight.XXXXXX")
trap 'rm -rf "${OUT:?}"' EXIT
mapfile -t LIBS < <(find "$B" -name 'libggml*.a' | sort)
[ ${#LIBS[@]} -gt 0 ] || { echo "no ggml archives under $B: run native/build.sh vulkan sd first" >&2; exit 1; }
${CXX:-c++} -std=c++17 -O1 -g -Wall -Wextra -I"$S/ggml/include" "$HERE/inflight_test.cpp" \
    -Wl,--start-group "${LIBS[@]}" -Wl,--end-group -lvulkan -fopenmp -lpthread -ldl -o "$OUT/t"

run() {  # run <name> <case> <GGML_VK_MAX_INFLIGHT, or - for unset> [env...]
    local name=$1 c=$2 depth=$3; shift 3
    mkdir -p "$OUT/$name"
    if [ "$depth" = - ]; then
        env -u GGML_VK_MAX_INFLIGHT -u GGML_VK_SUBMIT_BUDGET_MS GGML_VK_SUBMIT_BUDGET_LOG=1 "$@" "$OUT/t" "$OUT/$name" "$c"
    else
        env -u GGML_VK_SUBMIT_BUDGET_MS GGML_VK_MAX_INFLIGHT="$depth" GGML_VK_SUBMIT_BUDGET_LOG=1 "$@" "$OUT/t" "$OUT/$name" "$c"
    fi | tee "$OUT/$name.txt"
}
CHAIN=(GGML_VK_MAX_NODES_PER_SUBMIT=1)
SPLIT=(GGML_VK_SUBMIT_BUDGET_MS=2)
run none chain 0 "${CHAIN[@]}"
run default chain - "${CHAIN[@]}"
run one chain 1 "${CHAIN[@]}"
run wide chain 64 "${CHAIN[@]}"
run bad chain x "${CHAIN[@]}"
run split-none split 0 "${SPLIT[@]}"
run split-default split - "${SPLIT[@]}"

fail=0
same() {  # same <run> <reference run> <case>
    if cmp -s "$OUT/$2/$3.bin" "$OUT/$1/$3.bin"; then echo "ok: $1: byte-equal to $2"
    else echo "FAILED: $1: differs from $2"; fail=1; fi
}
for r in default one wide bad; do same $r none chain; done
same split-default split-none split

# Each pass (cold, then warm on the same backend): its submissions bounded, and the most in flight against the bound.
python3 - "$OUT" <<'EOF' || fail=1
import sys, os
out = sys.argv[1]
def passes(name):
    rows = []
    for line in open(os.path.join(out, name + ".txt")):
        p = line.split()
        if len(p) > 2 and p[0] in ("cold", "case"):
            rows.append((p[0], {k: int(v) for k, v in (kv.split("=") for kv in p[2:])}))
    return rows
bad = 0
def check(name, ok, what):
    global bad
    print(("ok" if ok else "FAILED") + f": {name}: {what}")
    bad += not ok
for name, pass_ in (("none", passes("none")), ("split-none", passes("split-none"))):
    check(name, len(pass_) == 2 and all(s["bounded"] == 0 for _, s in pass_), "unbounded: no submission held back")
# Never over the bound, and the bound reached, so it held something back. The split case's cold pass may not split
# (its rates not yet learned): only its warm pass must, and reach the bound.
for name, bound in (("default", 4), ("bad", 4), ("one", 1), ("split-default", 4)):
    for p, s in passes(name):
        full = not (name == "split-default" and p == "cold")
        check(f"{name} ({p})", s["bound"] == bound and s["most"] <= bound
              and (not full or (s["bounded"] >= 2 * bound and s["most"] == bound and (name != "split-default" or s["pieces"] >= 1))),
              f"{s['bounded']} submissions, at most {s['most']} in flight (bound {s['bound']}, {bound} expected)"
              + (f", {s['pieces']} node(s) split by the budget" if name == "split-default" else ""))
for p, s in passes("wide"):
    check(f"wide ({p})", s["bound"] == 64 and s["most"] > 4,
          f"{s['most']} in flight with a bound of 64: the chain queues up past 4 when nothing holds it back")
warned = any("GGML_VK_MAX_INFLIGHT=x" in line for line in open(os.path.join(out, "bad.txt")))
check("bad", warned, "GGML_VK_MAX_INFLIGHT=x warned of, the default kept")
sys.exit(1 if bad else 0)
EOF
[ $fail = 0 ] && echo "inflight: all passed" || { echo "inflight: FAILED"; exit 1; }
