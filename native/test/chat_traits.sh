#!/usr/bin/env bash
# Tests that fornax_llama_chat_traits tells a chat template with a tool-call format from one without, and one that can
# be told to think, from the GGUF's header alone, and that it starts no backend: through the built llama library, on
# made-up files of a header and a template only. The templates are llama.cpp's own copies of the models' (models/templates)
# where it has one. After native/build.sh cpu llama.
#   native/test/chat_traits.sh
set -u
ulimit -c 1
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$HERE/../..; LIBS=${LIBS:-$ROOT/build/native/linux-x86_64-cpu}
SRC=${SRC:-$ROOT/engines-src}; T=$SRC/llama.cpp/models/templates; OUT=$(mktemp -d "${TMPDIR:-/tmp}/chat_traits.XXXXXX")
g++ -std=c++17 -O1 -g "$HERE/chat_traits.cpp" -ldl -o "$OUT/t" || exit 2
# A GGUF v3 of no tensors: a llama architecture, three tokens (BOS 1, EOS 2), and the templates given, by key.
#   chat_traits_gguf <out> [<key> <file of the template>]...
python3 -I - "$OUT" "$T" <<'PY' || exit 2
import struct, sys
out, t = sys.argv[1], sys.argv[2]
def s(x): b = x.encode(); return struct.pack("<Q", len(b)) + b
def kv_str(k, v): return s(k) + struct.pack("<I", 8) + s(v)
def kv_u32(k, v): return s(k) + struct.pack("<I", 4) + struct.pack("<I", v)
def gguf(name, templates):
    tokens = ["<unk>", "<s>", "</s>"]
    kvs = [kv_str("general.architecture", "llama"), kv_str("tokenizer.ggml.model", "llama"),
           s("tokenizer.ggml.tokens") + struct.pack("<IIQ", 9, 8, len(tokens)) + b"".join(s(x) for x in tokens),
           kv_u32("tokenizer.ggml.bos_token_id", 1), kv_u32("tokenizer.ggml.eos_token_id", 2)]
    kvs += [kv_str(k, v) for k, v in templates.items()]
    open(f"{out}/{name}.gguf", "wb").write(b"GGUF" + struct.pack("<IQQ", 3, 0, len(kvs)) + b"".join(kvs))
def read(f): return open(f"{t}/{f}").read()
CHATML = ("{% for message in messages %}{{'<|im_start|>' + message['role'] + '\n' + message['content'] + '<|im_end|>' + '\n'}}"
          "{% endfor %}{% if add_generation_prompt %}{{ '<|im_start|>assistant\n' }}{% endif %}")
LLAMA2 = ("{% if messages[0]['role'] == 'system' %}{% set loop_messages = messages[1:] %}{% set system_message = messages[0]['content'] %}"
          "{% else %}{% set loop_messages = messages %}{% set system_message = false %}{% endif %}"
          "{% for message in loop_messages %}{% if (message['role'] == 'user') != (loop.index0 % 2 == 0) %}"
          "{{ raise_exception('Conversation roles must alternate user/assistant/user/assistant/...') }}{% endif %}"
          "{% if loop.index0 == 0 and system_message != false %}{% set content = '<<SYS>>\\n' + system_message + '\\n<</SYS>>\\n\\n' + message['content'] %}"
          "{% else %}{% set content = message['content'] %}{% endif %}"
          "{% if message['role'] == 'user' %}{{ bos_token + '[INST] ' + content.strip() + ' [/INST]' }}"
          "{% elif message['role'] == 'assistant' %}{{ ' '  + content.strip() + ' ' + eos_token }}{% endif %}{% endfor %}")
gguf("qwen3", {"tokenizer.chat_template": read("Qwen-Qwen3-0.6B.jinja")})
gguf("llama2", {"tokenizer.chat_template": LLAMA2})
gguf("chatml", {"tokenizer.chat_template": CHATML})
gguf("none", {})
gguf("gpt-oss", {"tokenizer.chat_template": read("openai-gpt-oss-120b.jinja")})
gguf("tool-use", {"tokenizer.chat_template": CHATML,
                  "tokenizer.chat_template.tool_use": read("NousResearch-Hermes-2-Pro-Llama-3-8B-tool_use.jinja")})
gguf("tool-use-broken", {"tokenizer.chat_template": CHATML,
                         "tokenizer.chat_template.tool_use": "{% for message in messages %}{{ message['content'] }"})
gguf("broken", {"tokenizer.chat_template": "{% for message in messages %}{{ message['content'] }"})
open(f"{out}/not-a.gguf", "wb").write(b"this is no GGUF")
PY
rc=0
run() {  # run <file> <the bitmask wanted>
    printf '== %-10s ' "$1"; "$OUT/t" "$LIBS/libfornax_llama.so" "$OUT/$1.gguf" "$2" 2> "$OUT/err"; local r=$?
    [ $r -lt 128 ] || { echo "FAILED: the process ended by a signal ($r)"; tail -3 "$OUT/err"; r=1; }
    (( r == 0 )) || rc=$r
}
run qwen3 5          # Qwen3: tools (its <tool_call> format) and thinking
run llama2 2         # Llama-2: no tool format
run chatml 2         # ChatML: none either
run none 2           # no template at all: llama.cpp's ChatML
run gpt-oss 5        # GPT-OSS: a parser of its own (Harmony), tools and thinking
run tool-use 1       # a ChatML default with a tool_use variant (Hermes 2 Pro): tools go through the variant
run tool-use-broken 2   # a tool_use variant that doesn't parse: ignored, as llama.cpp does, so ChatML's (none)
run broken -1       # a template that doesn't parse
run not-a -1         # a file that isn't a GGUF
rm -rf "${OUT:?}"
exit $rc
