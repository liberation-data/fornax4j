# For nobos.sh: a made-up, tiny Chatterbox mmproj (each tensor mtmd requires, of one number but the tokenizer's projection,
# which mtmd checks is eight wide, and the speech table as wide as novocab_gguf.py's backbone), enough for mtmd to load it
# as Chatterbox; it can make no speech.
#   --mtl              with the multilingual position tables, of one position each
#   --mtl-no-speech    with only the text one, so the speech positions can't be read
#   --mtl-narrow       with a speech one narrower than the backbone, so it holds no whole position
#   nobos_mmproj.py <llama.cpp/gguf-py> <out> [one of the above]
import sys
sys.path.insert(0, sys.argv[1])
import numpy as np
import gguf
E = 8  # novocab_gguf.py's n_embd


def wb(*names): return [f"{n}.{s}" for n in names for s in ("weight", "bias")]


def stage(p):
    return wb(*[f"{p}.0.block{i}.block.{j}" for i in (1, 2) for j in (0, 2)], f"{p}.0.mlp.1", f"{p}.0.res_conv", f"{p}.2")


# What mtmd-model.cpp's Chatterbox loader requires (the repeated blocks and layers it looks for are left out).
TENSORS = (wb("a.gen.flow.input_embedding")[:1] + wb("a.gen.flow.spk_embed_affine_layer", "a.gen.fenc.embed.out.0",
           "a.gen.fenc.embed.out.1", "a.gen.fenc.pre_lookahead_layer.conv1", "a.gen.fenc.pre_lookahead_layer.conv2",
           "a.gen.fenc.up_layer.conv", "a.gen.fenc.up_embed.out.0", "a.gen.fenc.up_embed.out.1", "a.gen.fenc.after_norm",
           "a.gen.flow.encoder_proj", "a.gen.est.time_mlp.linear_1", "a.gen.est.time_mlp.linear_2")
           + stage("a.gen.est.down_blocks.0") + stage("a.gen.est.up_blocks.0")
           + wb("a.gen.est.final_block.block.0", "a.gen.est.final_block.block.2", "a.gen.est.final_proj",
                "a.gen.hift.conv_pre", "a.gen.hift.conv_post", "a.gen.hift.f0_predictor.classifier",
                "a.s3tok.encoder.conv1", "a.s3tok.encoder.conv2", "a.s3tok.quantizer._codebook.project_down"))
w = gguf.GGUFWriter(sys.argv[2], "clip")
w.add_bool("clip.has_gen_audio_encoder", True)
w.add_string("clip.projector_type", "chatterbox")
for k, v in [("embedding_length", E), ("attention.head_count", 1), ("feed_forward_length", E), ("block_count", 0),
             ("projection_dim", E)]:
    w.add_uint32(f"clip.gen.audio.{k}", v)
w.add_float32("clip.gen.audio.attention.layer_norm_epsilon", 1e-5)
w.add_tensor("a.gen.code.out_embd.weight", np.zeros((1, E), np.float32))  # its width is the backbone's, checked at load
mode = sys.argv[3] if len(sys.argv) > 3 else ""
if mode:
    w.add_tensor("a.gen.t3.text_pos_emb", np.zeros((1, E), np.float32))
if mode and mode != "--mtl-no-speech":
    w.add_tensor("a.gen.t3.speech_pos_emb", np.zeros((1, E // 2 if mode == "--mtl-narrow" else E), np.float32))
# the tokenizer's projection down to its eight channels: mtmd checks its shape (ggml-org/llama.cpp#33812)
DOWN = "a.s3tok.quantizer._codebook.project_down"
SHAPES = {f"{DOWN}.weight": (8, 1), f"{DOWN}.bias": (8,)}
for name in TENSORS:
    w.add_tensor(name, np.zeros(SHAPES.get(name, (1,)), np.float32))
w.write_header_to_file(); w.write_kv_data_to_file(); w.write_tensors_to_file(); w.close()
