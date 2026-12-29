#!/usr/bin/env bash
# natives-smoke.sh <backend> <natives dir> <stories15M-q4_0.gguf>: loads a platform's engine libraries from Java and runs
# a model on them, on a runner with no GPU (linux-natives.yml). Run from the repository's root, after
# `./gradlew :fornax-core:jar :fornax-api:jar :fornax-gpu-arbiter:jar :fornax-llama:jar`, with java on PATH.
#
#   1. A Vulkan build first, with no GPU named: lavapipe is a CPU, not a GPU, so Fornax must refuse to run it on the CPU
#      unnoticed (#134). Naming lavapipe with GGML_VK_VISIBLE_DEVICES=0, as ggml needs anyway, then lets it load.
#   2. LoadEveryEngine.java: every engine's library loads through NativeLibrary, as an app's would, and exports
#      Fornax's C API.
#   3. GenerateOnce.java: ggml-org's tinyllamas stories15M generates text in process and in an isolated worker JVM, on
#      the CPU or, for the Vulkan build, every layer on lavapipe: the engines' log (FORNAX_VERBOSE=1) must name its
#      llvmpipe device, and show "offloaded N/N layers to GPU" for each of the two loads.
#
# The same checks as windows.yml's PowerShell steps "Load the DLLs from Java" and "Generate text with a model". Exit 0
# all passed, 1 a check failed (named in an ::error:: line), 2 a usage error.
set -euo pipefail
[ $# = 3 ] || { echo "usage: natives-smoke.sh <backend> <natives dir> <gguf>" >&2; exit 2; }
backend=$1 natives=$2 gguf=$3
here=$(cd "$(dirname "$0")" && pwd)
fail() { echo "::error::$*"; exit 1; }

jar() {  # jar <module>: sets $found to the absolute path of the module's jar in its build/libs, not its sources or
  # javadoc jar (no command substitution, whose subshell would swallow fail's line and exit)
  local j
  for j in "$1"/build/libs/"$1"-*.jar; do
    case $j in *-sources.jar|*-javadoc.jar) ;; *) [ -f "$j" ] && { found=$PWD/$j; return; } ;; esac
  done
  fail "no $1 jar in $1/build/libs: build it first"
}
run_java() {  # run_java <classpath> <script> <args...>
  local cp=$1; shift
  java --enable-native-access=ALL-UNNAMED "-Dfornax.library.path=$natives" -cp "$cp" "$@"
}
log=$(mktemp); trap 'rm -f "$log"' EXIT

jar fornax-core; core=$found
unset GGML_VK_VISIBLE_DEVICES
if [ "$backend" = vulkan ]; then
  status=0; run_java "$core" "$here/LoadEveryEngine.java" > "$log" 2>&1 || status=$?
  if [ "$status" = 0 ] || ! grep -q 'Fornax found no GPU for' "$log"; then
    cat "$log"; fail "the Vulkan build loaded with no GPU (only lavapipe, a CPU) instead of refusing"
  fi
  echo "refused with no GPU, as it should:"; grep -m1 'Fornax found no GPU' "$log"
  export GGML_VK_VISIBLE_DEVICES=0   # lavapipe, named: ggml uses it, and Fornax lets ggml decide
fi

run_java "$core" "$here/LoadEveryEngine.java"

cp=
for m in fornax-api fornax-gpu-arbiter fornax-core fornax-llama; do jar "$m"; cp=${cp:+$cp:}$found; done
layers=0; [ "$backend" = vulkan ] && layers=-1
export FORNAX_VERBOSE=1   # the engines' log, which names the Vulkan device
status=0; run_java "$cp" "$here/GenerateOnce.java" "$gguf" "$layers" > "$log" 2>&1 || status=$?
cat "$log"
[ "$status" = 0 ] || fail "GenerateOnce failed (exit $status)"
if [ "$backend" = vulkan ]; then
  # Without a Vulkan device ggml would run on the CPU, and this would prove nothing about the Vulkan build.
  grep -q llvmpipe "$log" || fail "the Vulkan build did not run on lavapipe (no llvmpipe device in the log)"
  # And ran the model there, in process and in the worker: llama.cpp logs "offloaded 7/7 layers to GPU" for each
  # (the device is listed whatever gpuLayers is).
  [ "$(grep -cE 'offloaded ([0-9]+)/\1 layers to GPU' "$log")" -ge 2 ] \
    || fail "the Vulkan build did not offload every layer to lavapipe, in process and in the worker"
fi
echo "natives-smoke.sh: $backend natives in $natives loaded and ran the model"
