#!/usr/bin/env bash
# natives-smoke.sh with a stand-in java, which answers as the engines would and records how it was run: a CPU build and
# a Vulkan build that refuses with no GPU named, then loads and runs every layer on lavapipe, pass; a Vulkan build that
# loads with no GPU, a load or a generation that fails, no llvmpipe device, one load offloaded, or a load offloaded only
# in part, each fail, by name. Each run passes the natives directory, the model and the right gpuLayers, and loads and
# generates with lavapipe named (GGML_VK_VISIBLE_DEVICES=0) and the engines' log on.
set -euo pipefail
smoke=$(cd "$(dirname "$0")" && pwd)/natives-smoke.sh
fail() { echo "FAIL: $*"; exit 1; }
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT

# A repository's root, with the jars Gradle builds (and the ones the script must pass over)
root=$tmp/root
for m in fornax-core fornax-api fornax-gpu-arbiter fornax-llama; do
  mkdir -p "$root/$m/build/libs"
  touch "$root/$m/build/libs/$m-1.0-javadoc.jar" "$root/$m/build/libs/$m-1.0-sources.jar" "$root/$m/build/libs/$m-1.0.jar"
done

# The stand-in java: FAKE_REFUSE (yes: a Vulkan build refuses with no GPU named), FAKE_LOAD (ok|fail),
# FAKE_GEN (ok|fail|cpu|nollvmpipe|once|partial). Each run's arguments and variables go to $tmp/calls.
mkdir -p "$tmp/bin"
cat > "$tmp/bin/java" <<'EOF'
#!/usr/bin/env bash
echo "java $* | GGML_VK_VISIBLE_DEVICES=${GGML_VK_VISIBLE_DEVICES-unset} FORNAX_VERBOSE=${FORNAX_VERBOSE-unset}" >> "$CALLS"
case "$*" in
  *LoadEveryEngine.java*)
    if [ "${FAKE_REFUSE:-no}" = yes ] && [ -z "${GGML_VK_VISIBLE_DEVICES+x}" ]; then
      echo "Exception in thread main java.lang.UnsatisfiedLinkError: Fornax found no GPU for libfornax_llama.so, which is built for Vulkan." >&2
      exit 1
    fi
    [ "${FAKE_LOAD:-ok}" = ok ] || { echo "UnsatisfiedLinkError: libfornax_tts.so: cannot open shared object file" >&2; exit 1; }
    echo "loaded fornax_llama, found fornax_llama_last_error" ;;
  *GenerateOnce.java*)
    case ${FAKE_GEN:-ok} in
      fail) echo "FAILED: the model generated nothing" >&2; exit 1 ;;
      cpu) echo "load_tensors: offloaded 0/7 layers to GPU" ;;
      nollvmpipe) printf 'load_tensors: offloaded 7/7 layers to GPU\nload_tensors: offloaded 7/7 layers to GPU\n' ;;
      once) printf 'ggml_vulkan: 0 = llvmpipe (LLVM 19.1.1, 128 bits)\nload_tensors: offloaded 7/7 layers to GPU\n' ;;
      partial) printf 'ggml_vulkan: 0 = llvmpipe (LLVM 19.1.1, 128 bits)\nload_tensors: offloaded 7/7 layers to GPU\nload_tensors: offloaded 6/7 layers to GPU\n' ;;
      ok) printf 'ggml_vulkan: 0 = llvmpipe (LLVM 19.1.1, 128 bits)\nload_tensors: offloaded 7/7 layers to GPU\nin process: 24 tokens\n'
          printf 'ggml_vulkan: 0 = llvmpipe (LLVM 19.1.1, 128 bits)\nload_tensors: offloaded 7/7 layers to GPU\nisolated: 24 tokens\n' ;;
    esac ;;
  *) echo "unexpected java run: $*" >&2; exit 3 ;;
esac
EOF
chmod +x "$tmp/bin/java"
export CALLS=$tmp/calls PATH="$tmp/bin:$PATH"

run() {  # run <backend> [VAR=value...]: natives-smoke.sh from the root, its output in $out and status in $status
  local backend=$1; shift
  : > "$CALLS"; status=0
  out=$(cd "$root" && env GGML_VK_VISIBLE_DEVICES=7 "$@" "$smoke" "$backend" /natives/dir /models/m.gguf 2>&1) || status=$?
}
expect_fail() {  # expect_fail <error text> <backend> [VAR=value...]
  local want=$1; shift
  run "$@"
  [ "$status" = 1 ] || fail "$*: status $status, not 1: $out"
  grep -qF "::error::$want" <<< "$out" || fail "$*: no '::error::$want' in: $out"
}

run cpu FAKE_GEN=cpu
[ "$status" = 0 ] || fail "the CPU build failed: $out"
[ "$(wc -l < "$CALLS")" = 2 ] || fail "the CPU build: not one load and one generation: $(cat "$CALLS")"
grep -q "LoadEveryEngine.java | GGML_VK_VISIBLE_DEVICES=unset" "$CALLS" || fail "the CPU build loaded with a device named (the runner's leaked in): $(cat "$CALLS")"
grep -q -- "-Dfornax.library.path=/natives/dir -cp $root/fornax-core/build/libs/fornax-core-1.0.jar .*LoadEveryEngine.java" "$CALLS" \
  || fail "the load's natives or classpath: $(cat "$CALLS")"
grep -q -- "-cp $root/fornax-api/build/libs/fornax-api-1.0.jar:$root/fornax-gpu-arbiter/build/libs/fornax-gpu-arbiter-1.0.jar:$root/fornax-core/build/libs/fornax-core-1.0.jar:$root/fornax-llama/build/libs/fornax-llama-1.0.jar .*GenerateOnce.java /models/m.gguf 0 | .*FORNAX_VERBOSE=1" "$CALLS" \
  || fail "the CPU generation's classpath, model, gpuLayers 0 or log: $(cat "$CALLS")"

run vulkan FAKE_REFUSE=yes
[ "$status" = 0 ] || fail "the Vulkan build failed: $out"
grep -q 'refused with no GPU, as it should' <<< "$out" || fail "no refusal shown: $out"
[ "$(wc -l < "$CALLS")" = 3 ] || fail "the Vulkan build: not a refusal, a load and a generation: $(cat "$CALLS")"
[ "$(sed -n 1p "$CALLS" | grep -c 'LoadEveryEngine.java | GGML_VK_VISIBLE_DEVICES=unset')" = 1 ] || fail "the refusal ran with a device named: $(cat "$CALLS")"
[ "$(sed -n 2p "$CALLS" | grep -c 'LoadEveryEngine.java | GGML_VK_VISIBLE_DEVICES=0 ')" = 1 ] || fail "the load ran without lavapipe named: $(cat "$CALLS")"
[ "$(sed -n 3p "$CALLS" | grep -c 'GenerateOnce.java /models/m.gguf -1 | GGML_VK_VISIBLE_DEVICES=0 FORNAX_VERBOSE=1')" = 1 ] \
  || fail "the generation ran without every layer, lavapipe named or the log: $(cat "$CALLS")"

expect_fail "the Vulkan build loaded with no GPU (only lavapipe, a CPU) instead of refusing" vulkan FAKE_REFUSE=no
expect_fail "GenerateOnce failed" vulkan FAKE_REFUSE=yes FAKE_GEN=fail
expect_fail "GenerateOnce failed" cpu FAKE_GEN=fail
expect_fail "the Vulkan build did not run on lavapipe (no llvmpipe device in the log)" vulkan FAKE_REFUSE=yes FAKE_GEN=nollvmpipe
expect_fail "the Vulkan build did not offload every layer to lavapipe, in process and in the worker" vulkan FAKE_REFUSE=yes FAKE_GEN=once
expect_fail "the Vulkan build did not offload every layer to lavapipe, in process and in the worker" vulkan FAKE_REFUSE=yes FAKE_GEN=partial
# a load that fails fails the script, with java's own message
run cpu FAKE_LOAD=fail
[ "$status" != 0 ] && grep -q 'cannot open shared object file' <<< "$out" || fail "a failed load: status $status: $out"

# no jar built yet
rm "$root/fornax-llama/build/libs/fornax-llama-1.0.jar"
expect_fail "no fornax-llama jar in fornax-llama/build/libs: build it first" cpu
"$smoke" cpu /natives > /dev/null 2>&1 && fail "two arguments, status 0"

echo "natives-smoke-test.sh: all passed"
