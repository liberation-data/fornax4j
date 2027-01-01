# For log.sh and timings.sh: a made-up, tiny llama-architecture GGUF (one layer of 8, random weights, a vocabulary of the 256 bytes and a
# few more) with the given chat template, which llama.cpp loads in a moment on the CPU and can chat with; or, with
# --acestep-dit, a made-up acestep DiT that acestep.cpp opens (its config and a silent latent, no weights); or, with
# --yue2-lm, a made-up yue2 LM that yue2.cpp opens (a tokenizer, no weights). Needs numpy.
#   log_gguf.py <llama.cpp/gguf-py> <out> <template> | --acestep-dit | --yue2-lm
import sys
sys.path.insert(0, sys.argv[1])
import numpy as np
import gguf
out, tmpl = sys.argv[2], sys.argv[3]
if tmpl == "--acestep-dit":
    w = gguf.GGUFWriter(out, "acestep-dit")
    for k, v in [("acestep-dit.block_count", 1), ("acestep-dit.embedding_length", 8), ("acestep-dit.feed_forward_length", 16),
                 ("acestep-dit.attention.head_count", 1), ("acestep-dit.attention.head_count_kv", 1),
                 ("acestep-dit.attention.key_length", 8), ("acestep.in_channels", 192),
                 ("acestep.audio_acoustic_hidden_dim", 64), ("acestep.patch_size", 2), ("acestep.sliding_window", 8)]:
        w.add_uint32(k, v)
    w.add_float32("acestep-dit.rope.freq_base", 10000.0); w.add_float32("acestep-dit.attention.layer_norm_rms_epsilon", 1e-6)
    w.add_tensor("silence_latent", np.zeros((15000, 64), dtype=np.float32))
    w.write_header_to_file(); w.write_kv_data_to_file(); w.write_tensors_to_file(); w.close()
    sys.exit(0)
if tmpl == "--yue2-lm":
    w = gguf.GGUFWriter(out, "qwen3")
    w.add_token_list(["a", "b", "ab"]); w.add_token_merges(["a b"])
    w.write_header_to_file(); w.write_kv_data_to_file(); w.write_tensors_to_file(); w.close()
    sys.exit(0)
w = gguf.GGUFWriter(out, "llama")
tokens = ["<unk>", "<s>", "</s>"] + ["<0x%02X>" % b for b in range(256)] + ["▁a", "a", "b", "c"]
E, F, V, C = 8, 16, len(tokens), 64
w.add_context_length(C); w.add_embedding_length(E); w.add_block_count(1); w.add_feed_forward_length(F)
w.add_head_count(1); w.add_head_count_kv(1); w.add_layer_norm_rms_eps(1e-5); w.add_rope_dimension_count(E)
w.add_tokenizer_model("llama")
w.add_token_list(tokens); w.add_token_scores([0.0] * V)
w.add_token_types([2, 3, 3] + [6] * 256 + [1, 1, 1, 1]); w.add_bos_token_id(1); w.add_eos_token_id(2); w.add_unk_token_id(0)
w.add_chat_template(tmpl)
r = np.random.default_rng(0)
def t(name, *shape): w.add_tensor(name, (r.standard_normal(shape) * 0.02).astype(np.float32))
t("token_embd.weight", V, E); t("output_norm.weight", E); t("output.weight", V, E)
for n, s in [("attn_norm", (E,)), ("attn_q", (E, E)), ("attn_k", (E, E)), ("attn_v", (E, E)), ("attn_output", (E, E)),
             ("ffn_norm", (E,)), ("ffn_gate", (F, E)), ("ffn_up", (F, E)), ("ffn_down", (E, F))]:
    t(f"blk.0.{n}.weight", *s)
w.write_header_to_file(); w.write_kv_data_to_file(); w.write_tensors_to_file(); w.close()
