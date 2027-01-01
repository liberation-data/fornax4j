#!/usr/bin/env bash
# Tests the reasoning budget fornax_llama.cpp's chat_sampling sets for thinking off (#1392): Gemma 4's chat format only,
# a budget of 0 with its thinking tags, its first end tag forced, and a generation prompt that forces nothing by itself;
# none with thinking on, nor for any other template (Qwen3, Qwen3.5, DeepSeek-R1's distills, gpt-oss, Ministral 3
# Reasoning, Llama 3.1), as in 0.4.11; with tools and a response format too. fornax_llama.cpp itself, built into the
# test, on the models' own templates where llama.cpp's copy differs (native/test/templates, read from each GGUF's
# tokenizer.chat_template: see its README), else llama.cpp's copies, and llama.cpp's vocab-only GGUFs, with no model. Its Qwen vocab is Qwen2's, without <think>: the test gets a copy with
# Qwen3's added tokens at their ids (151657 on).
# After native/build.sh cpu llama:  native/test/thinking_budget.sh
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$HERE/../..; SRC=${SRC:-$ROOT/engines-src}; L=$SRC/llama.cpp; B=$L/${BUILD:-build-cpu}
SHIM=${SHIM:-$ROOT/fornax-llama/native/fornax_llama.cpp}
OUT=$(mktemp -d "${TMPDIR:-/tmp}/thinking_budget.XXXXXX") || exit 2
trap 'rm -rf "${OUT:?}"' EXIT
libs=$(for a in tools/mtmd/libmtmd.a common/libllama-common.a common/libllama-common-base.a src/libllama.a \
                ggml/src/libggml.a ggml/src/libggml-cpu.a ggml/src/libggml-base.a; do echo "$B/$a"; done; find "$B/vendor" -name '*.a')
g++ -std=c++17 -O1 -g -w -DSHIM="\"$SHIM\"" -I"$ROOT/native" -I"$L/common" -I"$L/include" -I"$L/ggml/include" -I"$L/vendor" \
    -I"$L/tools/mtmd" "$HERE/thinking_budget_test.cpp" -Wl,--start-group $libs -Wl,--end-group -fopenmp -lm -lpthread -ldl \
    -o "$OUT/t" || exit 2
# Qwen3's vocab: llama.cpp's Qwen2 one, its [PAD...] tokens 151657 to 151668 renamed as Qwen3's added tokens (user-defined)
python3 -I - "$L/models/ggml-vocab-qwen35.gguf" "$OUT/qwen3.gguf" <<'PY' || exit 2
import struct, sys
src, out = sys.argv[1], sys.argv[2]
b = open(src, "rb").read()
NEW = dict(enumerate(["<tool_call>", "</tool_call>", "<|fim_prefix|>", "<|fim_middle|>", "<|fim_suffix|>", "<|fim_pad|>",
                      "<|repo_name|>", "<|file_sep|>", "<tool_response>", "</tool_response>", "<think>", "</think>"], 151657))
SIZE = {0: 1, 1: 1, 2: 2, 3: 2, 4: 4, 5: 4, 6: 4, 7: 1, 10: 8, 11: 8, 12: 8}
FMT = {4: "I", 5: "i"}
def s(x): e = x.encode(); return struct.pack("<Q", len(e)) + e
def rstr(p): n, = struct.unpack_from("<Q", b, p); return b[p + 8:p + 8 + n].decode(), p + 8 + n
_, n_tensors, n_kv = struct.unpack_from("<IQQ", b, 4)
assert b[:4] == b"GGUF" and n_tensors == 0
pos, kvs = 24, []
for _ in range(n_kv):
    start = pos
    key, pos = rstr(pos)
    t, = struct.unpack_from("<I", b, pos); pos += 4
    if t == 8:
        _, pos = rstr(pos)
    elif t == 9:
        et, n = struct.unpack_from("<IQ", b, pos); pos += 12
        if et == 8:
            vals = []
            for _ in range(n): v, pos = rstr(pos); vals.append(v)
            if key == "tokenizer.ggml.tokens":
                for i, v in NEW.items(): assert vals[i].startswith("[PAD"); vals[i] = v
                kvs.append(s(key) + struct.pack("<IIQ", 9, 8, n) + b"".join(s(v) for v in vals)); continue
        else:
            at = pos; pos += SIZE[et] * n
            if key == "tokenizer.ggml.token_type":
                types = list(struct.unpack_from("<%d%s" % (n, FMT[et]), b, at))
                for i in NEW: types[i] = 4
                kvs.append(s(key) + struct.pack("<IIQ", 9, et, n) + struct.pack("<%d%s" % (n, FMT[et]), *types)); continue
    else:
        pos += SIZE[t]
    kvs.append(b[start:pos])
open(out, "wb").write(b"GGUF" + struct.pack("<IQQ", 3, 0, len(kvs)) + b"".join(kvs))
PY
"$OUT/t" "$L/models" "$OUT/qwen3.gguf" "$HERE/templates"
