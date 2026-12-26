#!/usr/bin/env bash
# Runs integration tests whose models fit this machine's GPU, and writes a short summary (#1335). Made for a fresh Linux
# machine with an NVIDIA GPU of about 16 GB, a rented T4 or L4 or a desktop card: it builds the CUDA natives (or
# Vulkan's), lists the tests that fit (-Pfornax.gpuMemory, by what the catalogue says the models each test declares
# with @Models need), downloads those models, runs the tests, and writes build/gpu16/summary.md.
#
#   scripts/gpu16-run.sh [basic|full] [cuda|vulkan]          e.g. FORNAX_GPU16_TESTS='*WhisperModelIT' scripts/gpu16-run.sh full
#
# basic (the default): the tests tagged basic, one or two of each engine's on small models (chat, embeddings, reranking,
# Whisper, Kokoro, a FLUX 3 Image Klein image, an upscaler, ACE-Step turbo, Demucs, Grounding DINO), about 16 GB of
# downloads: a quick check of a GPU.
# full: every integration test that fits, about 90 GB of downloads on 16 GB.
#
# Needs JDK 25 (java on the PATH), git, CMake, Ninja and a C++17 compiler; for CUDA the toolkit with cuBLAS at
# CUDA_PATH (default /usr/local/cuda, nvcc on the PATH), for Vulkan its headers, glslc and SPIRV-Headers (the GPU
# backends guide has the packages); python3, and the hf command to download models (pip install -U huggingface_hub);
# ffmpeg for the speech tests. Downloads go into the Hugging Face cache (HF_HOME).
#
# Env: FORNAX_GPU_MEMORY, the GPU's memory in GB (default: the first GPU's, as nvidia-smi says, else 16).
# Env: FORNAX_GPU16_TESTS, the Gradle test filter (default '*IT', every integration test).
# Env: FORNAX_GPU16_FETCH=0 downloads nothing: a test whose model isn't in the cache skips itself, as always.
# Env: CUDA_ARCH, the CUDA architecture to build for (default: the GPU's, from nvidia-smi: 75 on a T4, 89 on an L4);
# CMAKE_EXTRA, when set, is passed to native/build.sh instead.
# Out: build/gpu16/ holds summary.md, plan.tsv (each test's decision, and the files to fetch), natives.log, fetch.log,
# plan.log and test.log; the test reports are in each module's build/reports/tests/test/.
set -euo pipefail

usage='usage: scripts/gpu16-run.sh [basic|full] [cuda|vulkan]'
SET=basic
BACKEND=cuda
for arg in "$@"; do
    case $arg in
        basic|full) SET=$arg ;;
        cuda|vulkan) BACKEND=$arg ;;
        *) echo "$usage" >&2; exit 1 ;;
    esac
done
ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT=$ROOT/build/gpu16
TESTS=${FORNAX_GPU16_TESTS:-*IT}
cd "$ROOT"
mkdir -p "$OUT"

need=(java git cmake ninja c++ python3)
[ "$BACKEND" = cuda ] && need+=(nvcc)
[ "$BACKEND" = vulkan ] && need+=(glslc)
[ "${FORNAX_GPU16_FETCH:-1}" = 0 ] || need+=(hf)
for tool in "${need[@]}"; do command -v "$tool" > /dev/null || { echo "missing: $tool (see the top of $0)" >&2; exit 2; }; done
major=$(java -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1)
[ "${major:-0}" -ge 25 ] || { echo "java on the PATH is ${major:-unknown}: JDK 25 is needed" >&2; exit 2; }

# The GPU: its name, memory and CUDA architecture, from nvidia-smi where there is one
gpu=unknown; gb=${FORNAX_GPU_MEMORY:-}; arch=${CUDA_ARCH:-}
# (one that fails, with no driver loaded, says so on stdout or nothing: the defaults then, rather than 0 GB or an exit)
if command -v nvidia-smi > /dev/null &&
        smi=$(nvidia-smi --query-gpu=name,memory.total,driver_version,compute_cap --format=csv,noheader,nounits | head -1) &&
        IFS=, read -r name mib driver cap <<< "$smi" && [[ ${mib// /} =~ ^[0-9]+$ ]]; then
    gpu="$name (driver ${driver# }, compute ${cap# })"
    [ -n "$gb" ] || gb=$(awk -v m="$mib" 'BEGIN { printf "%.1f", m / 1024 }')
    [ -n "$arch" ] || arch=$(echo "$cap" | tr -d ' .')
fi
gb=${gb:-16}
[[ $gb =~ ^[0-9]+([.][0-9]+)?$ ]] || { echo "FORNAX_GPU_MEMORY is a number of GB: $gb" >&2; exit 1; }
echo "==> $gpu, $gb GB; $BACKEND; the $SET set of $TESTS"

# A machine shared through heavy-lock (the project's own) queues this as one GPU job; a rented one has none
lock=()
[ -x "$HOME/.local/bin/heavy-lock" ] && lock=("$HOME/.local/bin/heavy-lock" --gpu --mem $(( ${gb%.*} + 12 )) gpu16-run --)

gradle=(./gradlew --no-daemon --continue -Pfornax.backend="$BACKEND" -Pfornax.gpuMemory="$gb" cleanTest test --tests "$TESTS")
[ "$SET" = basic ] && gradle+=(-Pfornax.gpuTests=basic)
collect() { cat ./*/build/gpu-memory/test.tsv 2> /dev/null || true; }

echo "==> which tests of the $SET set fit (build/gpu16/plan.tsv): the natives and models aren't needed for this"
"${gradle[@]}" -Pfornax.gpuMemory.plan=true > "$OUT/plan.log" 2>&1 || { tail -40 "$OUT/plan.log"; echo "the plan failed: $OUT/plan.log" >&2; exit 4; }
collect > "$OUT/plan.tsv"
grep '^gpu-memory, ' "$OUT/plan.log" || true

echo "==> native/build.sh $BACKEND (build/gpu16/natives.log)"
extra=${CMAKE_EXTRA:-}
[ "$BACKEND" = cuda ] && [ -z "$extra" ] && [ -n "$arch" ] && extra="-DCMAKE_CUDA_ARCHITECTURES=$arch"
CMAKE_EXTRA="$extra" "${lock[@]}" native/build.sh "$BACKEND" > "$OUT/natives.log" 2>&1 ||
    { tail -40 "$OUT/natives.log"; echo "native build failed: $OUT/natives.log" >&2; exit 3; }

if [ "${FORNAX_GPU16_FETCH:-1}" != 0 ]; then
    echo "==> downloading the models the tests that fit declare (build/gpu16/fetch.log)"
    : > "$OUT/fetch.log"
    failed=0
    while IFS=$'\t' read -r _ repo file revision; do
        args=(download "$repo" "$file")
        [ "$revision" = - ] || args+=(--revision "$revision")
        hf "${args[@]}" < /dev/null >> "$OUT/fetch.log" 2>&1 || { echo "  not downloaded: $repo $file" | tee -a "$OUT/fetch.log"; failed=$((failed + 1)); }
    done < <(grep $'^fetch\t' "$OUT/plan.tsv" | sort -u)
    (( failed == 0 )) || echo "  $failed files not downloaded (gated, or gone): their tests skip themselves"
fi

echo "==> ./gradlew ${gradle[*]:3} (build/gpu16/test.log)"
status=0
"${lock[@]}" "${gradle[@]}" 2>&1 | tee "$OUT/test.log" > /dev/null || status=$?
collect > "$OUT/run.tsv"

# The summary: the machine, then each module's counts from the JUnit reports, the failures, and what didn't fit
python3 - "$OUT" "$gpu" "$gb" "$BACKEND" "$status" "$SET" <<'PY'
import glob, os, subprocess, sys, xml.etree.ElementTree as ET
out, gpu, gb, backend, status, which = sys.argv[1:]
def output(*a):
    """What a command prints, on stdout or else stderr, as lines (none when it can't run)."""
    try:
        r = subprocess.run(a, capture_output=True, text=True)
        return (r.stdout or r.stderr).strip().splitlines()
    except OSError:
        return []
def first(*a): return (output(*a) or ["?"])[0]
cuda = [l for l in output("nvcc", "--version") if "release" in l] if backend == "cuda" else []
lines = [f"# Fornax4j integration tests ({which}) on {gpu}, {gb} GB, {backend}", "",
         f"- commit {first('git', 'rev-parse', '--short', 'HEAD')}, {first('date', '-u', '+%Y-%m-%d %H:%M UTC')}",
         f"- {first('java', '-version')}"] + [f"- CUDA: {l.strip()}" for l in cuda] + [
         f"- Gradle exit status {status}", "", "| module | tests | passed | failed | skipped |", "|---|---|---|---|---|"]
failed, total = [], [0, 0, 0, 0]
for module in sorted(glob.glob("*/build/test-results/test")):
    t = f = s = 0
    for x in glob.glob(module + "/*.xml"):
        for case in ET.parse(x).getroot().iter("testcase"):
            t += 1
            if case.find("failure") is not None or case.find("error") is not None:
                f += 1; failed.append(f"{case.get('classname')}#{case.get('name')}")
            elif case.find("skipped") is not None: s += 1
    if t:
        lines.append(f"| {module.split('/')[0]} | {t} | {t - f - s} | {f} | {s} |")
        total = [a + b for a, b in zip(total, [t, t - f - s, f, s])]
lines.append(f"| all | {' | '.join(map(str, total))} |")
lines += ["", "## Failed", ""] + [f"- {n}" for n in failed or ["none"]]
skipped = [l.rstrip("\n").split("\t") for l in open(os.path.join(out, "run.tsv")) if l.startswith("skip\t")]
lines += ["", f"## Skipped: over the memory budget ({len(skipped)})", ""] + [f"- {s[1]}: needs {s[2]} GB, {s[3]}" for s in skipped]
lines += ["", "Other skipped tests skipped themselves: a model not downloaded, or a check not for this machine."]
open(os.path.join(out, "summary.md"), "w").write("\n".join(lines) + "\n")
print("\n".join(lines))
PY
echo "==> $OUT/summary.md"
exit "$status"
