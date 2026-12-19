#!/usr/bin/env bash
# Writes fornax-llama/src/test/resources/chat/<name>.txt, the reference a chat IT compares Fornax's greedy replies
# with: llama.cpp's own llama-server, built from the pinned llama.cpp (native/engines.properties), on the same GGUF and
# the same questions, through its chat template, at temperature 0 with the first 48 tokens asked for. One line per
# question: the question, a tab, the reasoning (empty for a model that doesn't reason), a tab, the answer, each with
# \n for a newline, \r for a carriage return and \t for a tab.
#
#   scripts/chat-reference.sh path/to/llama-server <name> path/to/model.gguf
#
# Build llama-server with the same backend as the shim, for example (HIP):
#   cmake -S engines-src/llama.cpp -B engines-src/llama.cpp/build-ref-hip -G Ninja -DCMAKE_BUILD_TYPE=Release \
#         -DGGML_HIP=ON -DGPU_TARGETS=gfx1151 -DLLAMA_CURL=OFF $CMAKE_EXTRA
#   cmake --build engines-src/llama.cpp/build-ref-hip --target llama-server
#
# A backend whose llama-server answers differently (greedy decoding may take another token at a near tie) gets its own
# reference: name it <name>.<backend>, such as deepseek-r1-8b.vulkan, recorded with llama-server built for that backend.
# ChatReference reads chat/<name>.<backend>.txt where there is one, else chat/<name>.txt.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
USAGE="usage: $0 path/to/llama-server <name> path/to/model.gguf"
BIN=${1:?$USAGE} NAME=${2:?$USAGE} MODEL=${3:?$USAGE}
OUT=$ROOT/fornax-llama/src/test/resources/chat/$NAME.txt
PORT=${PORT:-18431}

# The questions; ChatReference reads them back from the file.
QUESTIONS=(
    "What is the capital of France? Answer in one word."
    "Name the largest planet in the solar system."
)

mkdir -p "$(dirname "$OUT")"
LOG=$(mktemp)
# -c 4096 and one slot; the 48 tokens asked for are the same at any larger context
"$BIN" -m "$MODEL" -ngl 99 -c 4096 -np 1 --jinja --port "$PORT" --host 127.0.0.1 > "$LOG" 2>&1 &
pid=$!
trap 'kill $pid 2>/dev/null; wait $pid 2>/dev/null; rm -f "$LOG" "$OUT.tmp"' EXIT
healthy=
for _ in $(seq 600); do
    kill -0 $pid 2>/dev/null || break   # first: another server on the port mustn't answer for ours
    curl -sf "http://127.0.0.1:$PORT/health" > /dev/null && { healthy=1; break; }
    sleep 1
done
[ -n "$healthy" ] && kill -0 $pid 2>/dev/null || { echo "llama-server didn't become healthy" >&2; cat "$LOG" >&2; exit 1; }
python3 -I - "$PORT" "$OUT.tmp" "${QUESTIONS[@]}" <<'PY'
import json, sys, urllib.request
port, out, questions = sys.argv[1], sys.argv[2], sys.argv[3:]
esc = lambda s: s.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
with open(out, "w", encoding="utf-8") as f:
    for q in questions:
        body = json.dumps({"messages": [{"role": "user", "content": q}], "temperature": 0, "max_tokens": 48}).encode()
        req = urllib.request.Request(f"http://127.0.0.1:{port}/v1/chat/completions", body, {"Content-Type": "application/json"})
        m = json.load(urllib.request.urlopen(req, timeout=600))["choices"][0]["message"]
        f.write("\t".join([esc(q), esc(m.get("reasoning_content") or ""), esc(m.get("content") or "")]) + "\n")
PY
mv "$OUT.tmp" "$OUT"
echo "wrote $OUT"
