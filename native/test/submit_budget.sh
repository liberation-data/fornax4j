#!/usr/bin/env bash
# Tests the Vulkan submit budget (patch 0033, fornax4j#1014) on the first Vulkan GPU: submit_budget_test.cpp runs long
# mul_mat (f32, f16, q4_0, q8_0 with ragged tails, batched, one tile of rows), conv_2d (on the halo kernel, its filter
# copied, and of few positions, read in place), conv_3d, im2col_3d (two batch items), and im2col_3d into mul_mat as
# stable-diffusion.cpp decodes a video, four times:
#   1. no budget (GGML_VK_SUBMIT_BUDGET_MS unset): today's ggml-vulkan;
#   2. a budget so large that it splits nothing, only times each submission: each op must take longer than 3's budget,
#      and the times must teach it a matmul rate, though each is far under 5% of that budget;
#   3. a small budget (BUDGET_MS, default 5): each op must be split into pieces, and once its own pieces have taught the
#      rate (each case runs twice, cold then warm: the warm run) the median piece may take no longer than predicted plus
#      a margin (MARGIN, default 50%), and none over 4x the budget (why below);
#   4. 3 again with only 2 timing slots (GGML_VK_SUBMIT_BUDGET_SLOTS): submissions recorded while both wait to be read
#      must go untimed (a slot still in flight can't be reset), and the ops must still split.
# The outputs of 2, 3 and 4 must be byte-equal to 1's, and no submission in 2, 3 or 4 may be set against work it didn't hold
# (one counted as fully estimated that took under 1% of its predicted time) or hold work counted in another (one
# predicted at nothing that took 0.1 ms or more). Each unsplit op stays well under amdgpu's 2 s job timeout (tens of
# ms), so it's safe by day.
#   5. On llvmpipe (8 threads), whose 128 MB storage buffer range is under its largest allocation (RADV's isn't), a
#      matmul whose A is over that range, which ggml-vulkan records as several: with a budget each must split, byte-equal
#      to no budget, with neither check above failing. Skipped with no CPU Vulkan device. Builds against the static ggml of an engine already built with native/build.sh vulkan:
#   native/test/submit_budget.sh [llama|sd]   (default llama: llama.cpp's ggml; sd: stable-diffusion.cpp's)
# Under heavy-lock on a shared machine: ~/.local/bin/heavy-lock --gpu --mem 8 vk-budget -- native/test/submit_budget.sh
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$(cd "$HERE/../.." && pwd); SRC=${SRC:-$ROOT/engines-src}
case ${1:-llama} in
    llama) S=$SRC/llama.cpp; B=$S/build-vulkan ;;
    sd)    S=$SRC/stable-diffusion.cpp; B=$S/build-vulkan ;;
    *) echo "usage: $0 [llama|sd]" >&2; exit 2 ;;
esac
BUDGET=${BUDGET_MS:-5}; MARGIN=${MARGIN:-0.5}
OUT=$(mktemp -d "${TMPDIR:-/tmp}/submit_budget.XXXXXX")
trap 'rm -rf "${OUT:?}"' EXIT
mapfile -t LIBS < <(find "$B" -name 'libggml*.a' | sort)
[ ${#LIBS[@]} -gt 0 ] || { echo "no ggml archives under $B: run native/build.sh vulkan ${1:-llama} first" >&2; exit 1; }
INC=$S/ggml/include
${CXX:-c++} -std=c++17 -O1 -g -Wall -Wextra -I"$INC" "$HERE/submit_budget_test.cpp" \
    -Wl,--start-group "${LIBS[@]}" -Wl,--end-group -lvulkan -fopenmp -lpthread -ldl -o "$OUT/t"

mkdir -p "$OUT/none" "$OUT/timed" "$OUT/split" "$OUT/slots"
env -u GGML_VK_SUBMIT_BUDGET_MS -u GGML_VK_SUBMIT_BUDGET_LOG "$OUT/t" "$OUT/none" | tee "$OUT/none.txt"
GGML_VK_SUBMIT_BUDGET_MS=1000000 GGML_VK_SUBMIT_BUDGET_LOG=1 "$OUT/t" "$OUT/timed" | tee "$OUT/timed.txt"
GGML_VK_SUBMIT_BUDGET_MS=$BUDGET GGML_VK_SUBMIT_BUDGET_LOG=1 "$OUT/t" "$OUT/split" | tee "$OUT/split.txt"
GGML_VK_SUBMIT_BUDGET_SLOTS=2 GGML_VK_SUBMIT_BUDGET_MS=$BUDGET GGML_VK_SUBMIT_BUDGET_LOG=1 "$OUT/t" "$OUT/slots" | tee "$OUT/slots.txt"

fail=0
for f in "$OUT"/none/*.bin; do
    c=$(basename "$f" .bin)
    for run in timed split slots; do
        if cmp -s "$f" "$OUT/$run/$c.bin"; then echo "ok: $c: $run byte-equal to no budget"
        else echo "FAILED: $c: $run differs from no budget"; fail=1; fi
    done
done
# Each case: unsplit (timed) it ran longer than the budget, and split it ran in pieces of at most budget * (1 + margin).
python3 - "$OUT/timed.txt" "$OUT/split.txt" "$OUT/slots.txt" "$BUDGET" "$MARGIN" <<'EOF' || fail=1
import sys
def cases(p, pass_="case"):
    out = {}
    for line in open(p):
        if line.startswith(pass_ + " "):
            parts = line.split()
            out[parts[1]] = {k: float(v) for k, v in (kv.split("=") for kv in parts[2:])}
    return out
timed, split, slots = cases(sys.argv[1]), cases(sys.argv[2]), cases(sys.argv[3])
cold_timed, cold_split, cold_slots = cases(sys.argv[1], "cold"), cases(sys.argv[2], "cold"), cases(sys.argv[3], "cold")
budget, margin = float(sys.argv[4]), float(sys.argv[5])
bad = 0
for run, cs in (("timed", timed), ("split", split), ("slots", slots), ("timed cold", cold_timed), ("split cold", cold_split),
                ("slots cold", cold_slots)):
    for c, s in cs.items():
        if s["misattributed"] > 0:
            print(f"FAILED: {c}: {run}: {int(s['misattributed'])} submission(s) set against work recorded in another")
            bad += 1
        if s["unpredicted"] > 0:
            print(f"FAILED: {c}: {run}: {int(s['unpredicted'])} submission(s) holding work counted in another")
            bad += 1
learned = sum(t["learned"] for cs in (cold_timed, timed) for c, t in cs.items() if c.startswith("mul_mat"))
print(("ok" if learned > 0 else "FAILED") + f": timed: {int(learned)} matmul rate(s) learned from submissions far under the budget")
bad += learned == 0
# This GPU's speed isn't steady: one op unsplit took 19 to 70 ms across runs, and after the host's pause between passes
# (reading back and comparing the output) the GPU ran pieces up to 4x slower than the rate it had just shown (pieces
# sized from 2.0 ms ones took 9.9 ms). A 5 ms budget can't be held against that, and in use the target is half the
# budget and the budget a sixth of amdgpu's 2 s, for this. So each split op is judged on its warm run (sized by its own
# rate, not another op's: conv_2d's ran 2.4x conv_3d's per FLOP) by how well this run's rate predicted its pieces: the
# median piece within the margin of its predicted time; and no piece over 4x the budget (twice the worst seen), which
# a piece that wasn't split would exceed. Both runs must split.
for c, s in split.items():
    t, k = timed[c], cold_split[c]
    long_enough = t["max_ms"] > budget
    pieces_ok = all(r["splits"] >= 1 and r["submissions"] > t["submissions"] and r["not_split"] == 0 for r in (s, k))
    if c.endswith("_columns"):   # a matmul of one tile of rows must split by columns
        pieces_ok = pieces_ok and s["by_columns"] > 0
    within = 0 < s["ratio_median"] <= 1 + margin and s["max_ms"] <= 4 * budget
    print(("ok" if long_enough and pieces_ok and within else "FAILED") +
          f": {c}: unsplit {t['max_ms']:.2f} ms in {int(t['submissions'])} submission(s); split into {int(s['submissions'])} "
          f"submissions, longest {s['max_ms']:.2f} ms (budget {budget:g} ms), median {s['ratio_median']:.2f}x its "
          f"predicted time (margin {margin:.0%})")
    bad += not (long_enough and pieces_ok and within)
untimed = sum(s["untimed"] for cs in (cold_slots, slots) for s in cs.values())
split_all = all(s["splits"] >= 1 and s["not_split"] == 0 for cs in (cold_slots, slots) for s in cs.values())
print(("ok" if untimed > 0 and split_all else "FAILED") +
      f": slots: {int(untimed)} submission(s) untimed with both timing slots waiting to be read; every op still split")
bad += not (untimed > 0 and split_all)
sys.exit(1 if bad else 0)
EOF

if LP=$("$OUT/t" --cpu-device); then
    mkdir -p "$OUT/range-none" "$OUT/range"
    env -u GGML_VK_SUBMIT_BUDGET_MS -u GGML_VK_SUBMIT_BUDGET_LOG GGML_VK_VISIBLE_DEVICES=$LP LP_NUM_THREADS=8 \
        "$OUT/t" "$OUT/range-none" storage_range | tee "$OUT/range-none.txt"
    GGML_VK_VISIBLE_DEVICES=$LP LP_NUM_THREADS=8 GGML_VK_SUBMIT_BUDGET_MS=1 GGML_VK_SUBMIT_BUDGET_LOG=1 \
        "$OUT/t" "$OUT/range" storage_range | tee "$OUT/range.txt"
    c=mul_mat_storage_range
    if cmp -s "$OUT/range-none/$c.bin" "$OUT/range/$c.bin"; then echo "ok: $c: split byte-equal to no budget"
    else echo "FAILED: $c: split differs from no budget"; fail=1; fi
    # Each of its matmuls split (three "split into" lines), and every piece's work counted in its own submission.
    awk '$1 == "cold" || $1 == "case" { for (i = 3; i <= NF; i++) { split($i, kv, "="); v[kv[1]] = kv[2] }
            ok = v["splits"] >= 1 && v["not_split"] == 0 && v["pieces"] >= 6 && v["misattributed"] == 0 && v["unpredicted"] == 0
            print (ok ? "ok" : "FAILED") ": " $2 " (" $1 "): split into " v["submissions"] " submissions, " v["unpredicted"] \
                " holding work counted in another, " v["misattributed"] " set against work recorded in another"
            bad += !ok; n++ }
        END { exit (bad || n != 2) }' "$OUT/range.txt" || fail=1
else
    echo "skipped: mul_mat_storage_range: no CPU Vulkan device (llvmpipe) to run it on"
fi
[ $fail = 0 ] && echo "submit_budget: all passed" || { echo "submit_budget: FAILED"; exit 1; }
