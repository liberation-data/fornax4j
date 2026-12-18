# For novocab.sh, nobos.sh and zeroed_cells.sh: a made-up, tiny llama-architecture GGUF (one layer of 8, random weights) with a vocabulary,
# or with one that llama.cpp loads, or starts to, and then ends the process on:
#   --no-vocab[=none]  tokenizer.ggml.model "no_vocab" (or "none") and no tokens: aborts at the first token
#   --no-tokens        tokenizer "test" and an empty token list: divides by zero as it loads (only the header is written)
#   --bert-byte        tokenizer "bert" (WordPiece) with a byte token: aborts as it loads
#   --no-bos           tokenizer "llama" (adds a BOS) with one token, so no BOS (1): aborts at the first tokenizing
#   --no-bos-unadded   the same, told not to add a BOS: loads (for nobos.sh, where Chatterbox reads the BOS anyway)
#   --no-eos           tokenizer "llama", told to add an EOS, with two tokens, so no EOS (2): the same
#   --bert             tokenizer "bert" with 102 tokens, so a BOS (101) but no SEP (102): the same
#   --dup-token        tokenizer "llama" with two tokens of the same text up to a NUL ("a", "a\0x"): asserts as it loads
#   --rwkv-gap         tokenizer "rwkv" with a token "\nx" but none "\n": tokenizing a newline, as the load does, never ends
#   --rwkv             tokenizer "rwkv" with each byte that starts a token a token too: loads
#   --speech           tokenizer "llama" with a BOS and a token "<|speech_0|>", Chatterbox's first speech one: loads
#   --speech-mtl       the same with 257 tokens, so one is the multilingual start of text (255): loads
#   --tokens-int       tokenizer "llama" with tokens of numbers, not text: llama.cpp refuses it (and the check reads none)
#   --bert-str-types   tokenizer "bert" with token types of text, not numbers: the same
#   --inf-v            tokenizer "llama" with a BOS, and weights that give token "d" (7) an infinite V in an f16 cache
#                      but a finite K, and every other token a finite V (for zeroed_cells.sh)
#   --unknown-pre      tokenizer "gpt2" (BPE) with a pre-tokenizer no llama.cpp knows: llama.cpp refuses it, as an older one
#                      refuses a newer model's (Qwen4's "qwen4" before ggml-org/llama.cpp#33626)
#   --unknown-tokenizer  a tokenizer model no llama.cpp knows: the same
#   --unknown-arch     an architecture no llama.cpp knows, its vocabulary as the default's: the same
#   novocab_gguf.py <llama.cpp/gguf-py> <out> [one of the above]
import struct
import sys
sys.path.insert(0, sys.argv[1])
import numpy as np
import gguf
out, mode = sys.argv[2], (sys.argv[3] if len(sys.argv) > 3 else "")
E, F, C = 8, 16, 64
TOKENS = ["<unk>", "<s>", "</s>", "▁a", "a", "b", "c", "d"]


def hparams(w):
    w.add_context_length(C); w.add_embedding_length(E); w.add_block_count(1); w.add_feed_forward_length(F)
    w.add_head_count(1); w.add_head_count_kv(1); w.add_layer_norm_rms_eps(1e-5); w.add_rope_dimension_count(E)


if mode == "--no-tokens":
    # gguf-py writes no empty array, so by hand: GGUF v3, the hyperparameters and the vocabulary, no tensors (llama.cpp
    # reaches the vocabulary before them).
    def s(x): b = x.encode(); return struct.pack("<Q", len(b)) + b
    kvs = [("general.architecture", 8, s("llama")), ("llama.context_length", 4, struct.pack("<I", C)),
           ("llama.embedding_length", 4, struct.pack("<I", E)), ("llama.block_count", 4, struct.pack("<I", 1)),
           ("llama.feed_forward_length", 4, struct.pack("<I", F)), ("llama.attention.head_count", 4, struct.pack("<I", 1)),
           ("llama.attention.head_count_kv", 4, struct.pack("<I", 1)),
           ("llama.attention.layer_norm_rms_epsilon", 6, struct.pack("<f", 1e-5)),
           ("tokenizer.ggml.model", 8, s("test")), ("tokenizer.ggml.tokens", 9, struct.pack("<IQ", 8, 0))]
    with open(out, "wb") as f:
        f.write(b"GGUF" + struct.pack("<IQQ", 3, 0, len(kvs)))
        for k, t, v in kvs:
            f.write(s(k) + struct.pack("<I", t) + v)
    sys.exit(0)

RWKV = ["a", "b", "c", "d", "ab", "\\n"]  # as the GGUF holds them: escaped, so "\\n" is a newline
tokens = {"--no-bos": TOKENS[:1], "--no-bos-unadded": TOKENS[:1], "--no-eos": TOKENS[:2],
          "--bert": TOKENS + [f"t{i}" for i in range(94)], "--dup-token": TOKENS[:7] + ["a\0x"],
          "--rwkv-gap": RWKV[:5] + ["\\nx"], "--rwkv": RWKV, "--speech": TOKENS + ["<|speech_0|>"],
          "--speech-mtl": TOKENS + [f"t{i}" for i in range(248)] + ["<|speech_0|>"]}.get(mode, TOKENS)
V = len(tokens)
w = gguf.GGUFWriter(out, "fornax-unknown-arch" if mode == "--unknown-arch" else "llama")
hparams(w)
if mode.startswith("--no-vocab"):
    w.add_tokenizer_model(mode[len("--no-vocab="):] if mode.startswith("--no-vocab=") else "no_vocab")
    w.add_uint32("llama.vocab_size", V)
elif mode.startswith("--rwkv"):
    w.add_tokenizer_model("rwkv"); w.add_token_list(tokens)
elif mode == "--unknown-pre":
    w.add_tokenizer_model("gpt2"); w.add_tokenizer_pre("fornax-unknown-pre"); w.add_token_list(tokens)
    w.add_token_merges(["a b"])
elif mode == "--unknown-tokenizer":
    w.add_tokenizer_model("fornax-unknown-tokenizer"); w.add_token_list(tokens)
elif mode == "--tokens-int":
    w.add_tokenizer_model("llama"); w.add_array("tokenizer.ggml.tokens", list(range(V)))
elif mode in ("--bert", "--bert-byte", "--bert-str-types"):
    w.add_tokenizer_model("bert"); w.add_token_list(tokens); w.add_token_scores([0.0] * V)
    if mode == "--bert-str-types":
        w.add_array("tokenizer.ggml.token_type", ["6"] * V)
    else:
        w.add_token_types([2, 3, 3, 1, 6 if mode == "--bert-byte" else 1] + [1] * (V - 5))
else:
    w.add_tokenizer_model("llama"); w.add_token_list(tokens); w.add_token_scores([0.0] * V)
    w.add_token_types(([2, 3, 3, 1, 1, 1, 1, 1] + [3] * V)[:V])
    if mode == "--no-eos":
        w.add_add_eos_token(True)
    elif mode == "--no-bos-unadded":
        w.add_add_bos_token(False)
    elif mode != "--no-bos":
        w.add_bos_token_id(1); w.add_eos_token_id(2)
r = np.random.default_rng(0)
fixed = {}
if mode == "--inf-v":
    # token "d" alone has embedding dimension 0, normalized to sqrt(E); V's column for it (x 1e5) passes f16's 65504,
    # K's is zero
    embd = (r.standard_normal((V, E)) * 0.5).astype(np.float32); embd[:, 0] = 0; embd[7] = 0; embd[7, 0] = 1
    k = (r.standard_normal((E, E)) * 0.3).astype(np.float32); k[:, 0] = 0
    v = (r.standard_normal((E, E)) * 0.3).astype(np.float32); v[:, 0] = 1e5
    fixed = {"token_embd.weight": embd, "blk.0.attn_norm.weight": np.ones(E, np.float32), "blk.0.attn_k.weight": k,
             "blk.0.attn_v.weight": v}
def t(name, *shape): w.add_tensor(name, fixed.get(name, (r.standard_normal(shape) * 0.02).astype(np.float32)))
t("token_embd.weight", V, E); t("output_norm.weight", E); t("output.weight", V, E)
for n, sh in [("attn_norm", (E,)), ("attn_q", (E, E)), ("attn_k", (E, E)), ("attn_v", (E, E)), ("attn_output", (E, E)),
              ("ffn_norm", (E,)), ("ffn_gate", (F, E)), ("ffn_up", (F, E)), ("ffn_down", (E, F))]:
    t(f"blk.0.{n}.weight", *sh)
w.write_header_to_file(); w.write_kv_data_to_file(); w.write_tensors_to_file(); w.close()
