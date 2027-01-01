// Small, stable C ABI over llama.cpp for Fornax (Java FFM). llama.cpp's own API passes param structs by
// value and is mid-migration (llama_batch -> llama_batch_ext), so Java binds to this instead.
#pragma once
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

typedef struct fornax_llama fornax_llama;

// Called for each generated piece of text: its n bytes, which may hold a NUL byte (#687). Return non-zero to stop
// generation.
typedef int (*fornax_llama_token_cb)(const char * piece, size_t n, void * user);

const char * fornax_llama_last_error(void);
// This thread's next fornax_llama_create* writes the fraction of the weights loaded, 0 to 1, to *fraction while it
// loads; another thread may read it. Null stops it. The float must outlive the create call.
void fornax_llama_set_load_progress(float * fraction);

// The int calls return 0, or an error code with fornax_llama_last_error saying why. Most codes are described with the
// calls that return them; one applies to every call that computes:
// 17: a computation in this call failed part-way (an exception left a compute, a copy or a wait, a compute failed, or a
//     Metal command buffer did: native/fornax_failed.h), whatever else went wrong. What it computed isn't used, and
//     every later call of the model fails with 17 too, at once, until it is loaded again. The Metal count is the
//     library's, so with two models in one process a failure in one may fail a call of the other made at the same time
//     (towards refusing). fornax_llama_batch_step fails every busy request with it.

// n_gpu_layers: -1 = all. n_ctx: 0 = model default. swa_full: 1 gives a sliding-window model (gpt-oss, Gemma 2 to 4) a
// window cache as large as the context (llama.cpp's swa_full), so that a chat keeps the start of its prompt the last one
// shared (fornax_llama_chat_json), as the library's default is; 0, the window's size, as llama-server's default: less
// memory, and every prompt read whole. Other models are the same either way.
fornax_llama * fornax_llama_create(const char * model_path, int n_gpu_layers, int n_ctx, int swa_full);

// Raw completion of an already-formatted prompt.
int fornax_llama_complete(fornax_llama * h, const char * prompt, int max_tokens, float temperature, float top_p,
                        float min_p, uint32_t seed, fornax_llama_token_cb cb, void * user, char ** out_text,
                        int * out_n_prompt, int * out_n_generated);

// OpenAI-style chat with tool calling, through llama.cpp's chat templates and parsers (as llama-server does).
// request_json: {"messages": [...], "tools": [...], "tool_choice": "auto|required|none", "parallel_tool_calls": bool,
//                "max_tokens": n, "temperature": t, "top_p": p, "min_p": p, "top_k": k, "seed": s,
//                "frequency_penalty": f, "presence_penalty": p, "logit_bias": {"token id": bias | false}, "enable_thinking": bool,
//                "json_schema": {...}, "chat_template_kwargs": {...}, "reasoning_effort": "low|medium|high",
//                "stream_reasoning": bool, "stream_tool_calls": bool, "thinks": bool}
// messages and tools use OpenAI's chat completions format. "thinks": false is for a model that never thinks: no
// reasoning is read from its reply, and a grammar has no thinking block before the answer.
// The penalties are OpenAI's, over the last 64 tokens generated (as llama-server's); a logit_bias key that isn't a
// token id of the model in plain digits, or a penalty or bias that isn't a number a float holds (a bias may be false,
// which bans the token), fails the call with 7, as does false on an end-of-generation token under a grammar (llama.cpp's
// refusal: the grammar could be left with nothing to sample). Under a grammar the grammar wins over a bias.
// "logprobs": true (OpenAI's) has the response list each token of the content with its log-probability and, with
// "top_logprobs": n (0 to 20), the n likeliest tokens' in its place: {"token", "logprob", "bytes", "top_logprobs":
// [{"token", "logprob", "bytes"}, ...]}, as OpenAI's logprobs.content. The probabilities are the model's own, a softmax
// over every token's logit, before the sampler's penalties, biases, temperature and truncation (as llama-server's
// n_probs). Only the content's tokens are listed: not the reasoning's, a tool call's, the template's markup or the end of
// generation. bytes are a token's own; token is its text, less the bytes of a character it doesn't finish, with U+FFFD for
// a byte that can't start one (as llama-server). The tokens' bytes, put together, are the content's, except where they
// aren't UTF-8: the content has U+FFFD for those (as the chat parser writes them), and leaves out a character the reply
// ends inside of, and so its tokens. A logprobs that isn't a boolean, or a top_logprobs that isn't a whole
// number from 0 to 20 or is above 0 without "logprobs": true, fails the call with 7; 0 without it asks for nothing.
// A reply the chat parser can't read in the model's chat format (a tool call in a form it doesn't know, say) fails the
// call with 18: the model's failure, not the request's (7), so the same request may succeed when sent again (#1059).
// *out_response_json: {"message": {"role", "content", "reasoning_content", "tool_calls": [...]},
//                      "finish_reason": "stop|length|tool_calls", "usage": {"prompt_tokens", "completion_tokens",
//                      "prompt_tokens_details": {"cached_tokens"}}, "timings": {...}, "logprobs": [...] (with
//                      "logprobs": true)}
// "timings" are llama-server's, measured here as its slots measure them (#1086): "cache_n" (the tokens kept),
// "prompt_n" (those read: fewer than the rest for a read stopped part-way), "prompt_ms" (from the start of the
// prompt's read to the first token sampled), its "prompt_per_token_ms" and "prompt_per_second", "predicted_n"
// (completion_tokens), "predicted_ms" (from the first token to the reply's last), and its "predicted_per_token_ms" and
// "predicted_per_second" over the tokens after the first. A batched handle's responses have them too, the read timed
// from the step its prompt's first chunk went into.
// A text-only prompt that begins as the handle's last chat prompt did keeps that start in the memory: cached_tokens
// of its tokens, in whole ubatches (n_ubatch, 512), are not decoded again, and the reply is the same to the last bit as
// a whole read's on a fresh memory (#1043). A prompt with media, any other call, and a model whose memory can't take
// tokens off its end (recurrent, hybrid) read the next prompt whole. A sliding-window model keeps a start only with a
// window cache as large as the context (swa_full, fornax_llama_create's), as it is by default.
// caller: who the chat is for, a number the host gives (0 for none, which is one caller as any other is). A kept start
// belongs to the caller whose chat left it: a chat for another caller keeps none of it and reads its prompt whole,
// cached_tokens 0 (#1130). The library only compares callers, so the host may give any stable number for each.
// cb (optional) receives each new piece of the message's content as it's parsed, and an empty piece for each token that
// adds no content (reasoning, a tool call), so that returning non-zero can stop those too. With "stream_reasoning": true
// it also receives each new piece of the reasoning, marked by a leading 0x01 byte. With "stream_tool_calls": true it
// also receives the tool calls as they're parsed, each piece a leading 0x02 byte then JSON: {"index", "name",
// "arguments"} for a call's first (once its name is whole), {"index", "arguments"} for more of its arguments; one
// call's pieces all come before the next call's. The response still has every call whole. With "logprobs": true, just
// before a piece of content it receives that piece's tokens, a leading 0x03 byte then a JSON array as the response's
// "logprobs" (content the parser gives only at the end has its tokens only in the response). With any of those three
// on, a piece of content that begins with a byte 0x00 to 0x04, which a byte-level token can generate and which would
// read as one of these marks, has a 0x04 byte put before it; other content pieces are unmarked, and with none of them
// on, the pieces are the content alone (#687). Free the response with fornax_llama_free.
int fornax_llama_chat_json(fornax_llama * h, const char * request_json, fornax_llama_token_cb cb, void * user,
                         char ** out_response_json, uint64_t caller);

// --- Images (vision language models, through llama.cpp's mtmd) ---
//
// Images go in as packed RGB, 3 bytes a pixel, row by row: rgb[i] holds widths[i] * heights[i] * 3 bytes.

// A vision (or audio) language model: the language model's GGUF plus its mmproj GGUF (the vision or audio encoder,
// or both, and the projector).
// A handle from fornax_llama_create_mm also does everything a fornax_llama_create handle does.
fornax_llama * fornax_llama_create_mm(const char * model_path, const char * mmproj_path, int n_gpu_layers, int n_ctx,
                                      int swa_full);

// 1 if the handle takes images (it was created with an mmproj that has a vision encoder), else 0.
int fornax_llama_supports_vision(fornax_llama * h);

// The marker fornax_llama_complete_images replaces with an image (llama.cpp's mtmd_default_marker()).
const char * fornax_llama_media_marker(void);

// fornax_llama_complete with images: the prompt holds fornax_llama_media_marker() once for each image, in order.
// out_n_prompt counts the image tokens too.
int fornax_llama_complete_images(fornax_llama * h, const char * prompt, const unsigned char ** rgb, const uint32_t * widths,
                               const uint32_t * heights, int n_images, int max_tokens, float temperature, float top_p,
                               float min_p, uint32_t seed, fornax_llama_token_cb cb, void * user, char ** out_text,
                               int * out_n_prompt, int * out_n_generated);

// fornax_llama_chat_json with images. In a message's content array, {"type": "image", "index": i} stands for the i-th
// RGB buffer given here, and an OpenAI {"type": "image_url", "image_url": {"url": "data:image/png;base64,..."}} part
// is decoded too (PNG, JPEG, BMP, GIF). "json_schema" constrains the reply to a JSON schema, and caller is its caller,
// as in fornax_llama_chat_json.
int fornax_llama_chat_json_images(fornax_llama * h, const char * request_json, const unsigned char ** rgb,
                                const uint32_t * widths, const uint32_t * heights, int n_images,
                                fornax_llama_token_cb cb, void * user, char ** out_response_json, uint64_t caller);

// --- Decide: each label's probability as a chat prompt's answer, scored in one pass rather than sampled (#769) ---
//
// request_json: {"requests": [{"messages": [...]}, ...], "labels": ["bug", "feature", ...]}. Each request is a chat
// request's messages (image parts as in fornax_llama_chat_json_images, which rgb/widths/heights give), rendered by the
// model's template with thinking off. Each label is scored as the model's answer to it: the log-probability of its
// tokens (tokenized alone, no special tokens parsed) and then the token a turn ends with (end-of-turn, else
// end-of-sequence), so that labels sharing a beginning ("bug", "bug report") stand apart. 2 to 64 distinct labels, each
// at most 64 tokens; 1 to 256 requests, run in order. "shared_messages": n (optional) says each request's first n
// messages are shared (an instruction): its prompt is evaluated in two pieces, those messages' tokens and the rest, and
// the first is kept from the request before when it is the same. A request scores exactly the same alone or in a
// batch: the cells an earlier request left are zeroed before a later one reads them (llama.cpp patch 0031, #875).
// Response JSON: {"decisions": [{"labels": [{"logprob"}, ...] in the labels' order, "prompt_tokens"}, ...] in the
// requests' order, "usage": {"prompt_tokens", "label_tokens"}, "ends_with_turn_end": whether the turn's end was
// scored}. cb (optional) is called with an empty piece between labels and between a long prompt's batches; returning
// non-zero stops the call with "cancelled" (rc 13). A bad request (labels, requests, a prompt and label past the
// context) fails with rc 2 and nothing computed for it. Not for a pooled or batched handle.
int fornax_llama_decide_json(fornax_llama * h, const char * request_json, const unsigned char ** rgb,
                             const uint32_t * widths, const uint32_t * heights, int n_images, fornax_llama_token_cb cb,
                             void * user, char ** out_response_json);

// --- Audio (speech recognition and audio language models, through llama.cpp's mtmd) ---
//
// Audio goes in as mono float PCM in [-1, 1] at the model's own sample rate (fornax_llama_audio_sample_rate): pcm[i]
// holds n_samples[i] floats. mtmd doesn't resample raw PCM, so audio at another rate must be resampled first.
// Fewer than two samples at that rate, in pcm or in a file, are refused (an assert in mtmd would abort on them).

// 1 if the handle takes audio (it was created with an mmproj that has an audio encoder), else 0.
int fornax_llama_supports_audio(fornax_llama * h);

// The sample rate the audio encoder takes, in Hz (16000 for Whisper-style encoders), or -1 when the handle takes no
// audio.
int fornax_llama_audio_sample_rate(fornax_llama * h);

// fornax_llama_chat_json_images with audio too. In a message's content array, {"type": "audio", "index": i} stands for
// the i-th PCM buffer given here, and an OpenAI {"type": "input_audio", "input_audio": {"data": "<base64>",
// "format": "wav"}} part is decoded (WAV, MP3, FLAC, told apart by their bytes) and resampled to the model's rate.
// Image parts work as in fornax_llama_chat_json_images. A model whose mmproj has no audio encoder refuses audio parts.
int fornax_llama_chat_json_media(fornax_llama * h, const char * request_json, const unsigned char ** rgb,
                               const uint32_t * widths, const uint32_t * heights, int n_images, const float ** pcm,
                               const uint32_t * n_samples, int n_audio, fornax_llama_token_cb cb, void * user,
                               char ** out_response_json, uint64_t caller);

// --- Embeddings and reranking (pooled output, as llama-embedding and llama-server's /embedding and /rerank) ---
//
// A pooled handle runs the model with llama.cpp's embeddings output and the pooling type its GGUF sets (mean, cls,
// last; rank for a reranker), and takes only the calls below: fornax_llama_chat_json and the rest fail on it. Several inputs
// go in one batch, each as its own sequence; one input may be up to n_ctx tokens. cb (optional) is called with an
// empty piece after each batch; returning non-zero stops the call, which then fails with "cancelled" (rc 13).

// rerank 0: an embedding model (its GGUF sets a pooling type other than rank). rerank 1: a reranker (rank pooling,
// with a classifier head). n_gpu_layers: -1 = all. n_ctx: 0 = model default.
fornax_llama * fornax_llama_create_pooled(const char * model_path, int n_gpu_layers, int n_ctx, int rerank);

// From any thread: on non-zero, stops the pooled call in progress (and any started after, until it is set to 0 again)
// with "cancelled" (rc 13). On the CPU backend it stops within a graph node of the batch being computed, rather than
// after the batch, as cb does; a GPU backend's batch runs to its end first. Only for a pooled handle.
void fornax_llama_cancel(fornax_llama * h, int on);

// The length of one embedding (floats).
int fornax_llama_n_embd(fornax_llama * h);

// Embeds n texts into out (n * fornax_llama_n_embd floats, row by row). normalize non-zero: each row L2-normalised.
// Texts are tokenized with the vocab's own BOS/EOS added, and not parsed for special tokens. out_tokens, if not NULL,
// gets each text's token count (n ints), as a usage report counts them.
int fornax_llama_embed(fornax_llama * h, const char ** texts, int n, int normalize, float * out, int * out_tokens,
                     fornax_llama_token_cb cb, void * user);

// Scores n documents against a query into out_scores (n floats, in the documents' order), as llama-server's /rerank:
// the GGUF's "rerank" prompt template with {query} and {document} filled in. For Qwen3-Reranker a score is the
// probability (0 to 1) that the document answers the query. out_tokens, if not NULL, gets each pair's token count (n
// ints: the query, the document and the template's own tokens, as the model reads them), as a usage report counts them.
// The query is tokenized once for every pair (with no template, or where the template can be cut after the query:
// Qwen3-Reranker's). There, one too long for the context with the template around it, whatever the document, fails
// (rc 2) with a message that starts "query has", before any document but the first (tokenized to check the cut) is
// tokenized; a pair too long fails (rc 2) naming its input, before any pair is scored.
int fornax_llama_rerank(fornax_llama * h, const char * query, const char ** docs, int n, float * out_scores,
                      int * out_tokens, fornax_llama_token_cb cb, void * user);

// ---- continuous batching: several requests decoded together, as llama-server's parallel slots are ----
//
// A batched handle holds n_slots sequences, each with n_ctx_slot tokens of context of its own. Requests are added to
// free slots and advance together, one fornax_llama_batch_step at a time: each step decodes one token for every
// running request plus chunks of new prompts, in one batch, then samples each request with its own sampler (and its
// own grammar, stops and seed). A handle is used from one thread at a time; the serial generation calls refuse it.
// A chat goes to the free slot whose last chat prompt shares the most of its start, and keeps it there, as
// fornax_llama_chat_json does: the same to the last bit as a whole read when its prompt is decoded alone in each step
// (with other requests in a step, a batch's sums differ from a serial call's anyway). A raw prompt is read whole. A
// slot's kept start is its caller's, as fornax_llama_chat_json's: a chat counts another caller's start as none, both to
// choose its slot and to keep (#1130).

// Called with each request's new text (seq: its slot): its n bytes, which may hold a NUL byte. Return non-zero to stop
// that request.
typedef int (*fornax_llama_piece_cb)(int seq, const char * piece, size_t n, void * user);
// Called once a request ends: rc 0 with its response JSON (as fornax_llama_chat_json's, or for a raw prompt
// {"text", "finish_reason", "usage", "timings"}), or the error code and message (18 for a reply the chat parser can't
// read, as fornax_llama_chat_json's). The slot is free again by then.
typedef void (*fornax_llama_done_cb)(int seq, int rc, const char * response, void * user);

// n_slots: 1 to llama_max_parallel_sequences(). n_ctx_slot: each slot's context (> 0). swa_full: as fornax_llama_create's.
fornax_llama * fornax_llama_create_batched(const char * model_path, int n_gpu_layers, int n_ctx_slot, int n_slots,
                                           int swa_full);
int fornax_llama_n_slots(fornax_llama * h);       // 0 for a handle that isn't batched
int fornax_llama_n_ctx_slot(fornax_llama * h);    // a slot's context (the whole context when not batched)

// Adds a request to a free slot (*out_seq). It starts with the next step. Fails (15) when every slot is busy, and as
// the serial call would for a bad request or a prompt longer than a slot's context; the other slots are unaffected.
int fornax_llama_batch_add_json(fornax_llama * h, const char * request_json, int * out_seq,
                                uint64_t caller);  // as fornax_llama_chat_json; no images
int fornax_llama_batch_add_raw(fornax_llama * h, const char * prompt, int max_tokens, float temperature, float top_p,
                               float min_p, uint32_t seed, int * out_seq);               // as fornax_llama_complete
// Ends a request at the next step, with what it has generated.
void fornax_llama_batch_cancel(fornax_llama * h, int seq);
// One step for every busy slot. Returns how many are still busy, or minus an error code when the decode failed
// (the requests in that batch have each had on_done with the error), -17 when a computation failed part-way in the step
// (every busy request has had on_done with 17), as in every step after that one, or -7 when the step threw for another
// reason (every busy request has had on_done with 7, and the model goes on).
int fornax_llama_batch_step(fornax_llama * h, fornax_llama_piece_cb on_piece, fornax_llama_done_cb on_done, void * user);

// An estimate of the KV cache n_ctx tokens of context take (F16 keys and values, every layer), from the GGUF's header
// alone: no weights are loaded. -1 when the file can't be read. n_seq: the sequences (slots) that share the context,
// each n_ctx / n_seq tokens. swa_full: as the create call's; without it, a sliding-window model's window layers count
// each sequence's window and a ubatch only, where its header or architecture says which layers they are.
int64_t fornax_llama_kv_bytes(const char * model_path, int n_ctx, int n_seq, int swa_full);

// What the GGUF's chat template can do, from its header alone (no weights, no backend), as a bitmask:
//   1: it has a tool-call format: a chat with tools, one of them required, gets the grammar a call is held to;
//   2: it has none, so llama.cpp would run a chat with tools as if it had none, dropping them;
//   4: it can be told to think or not (common_chat_templates_support_enable_thinking).
// The template is the one a loaded model's chat uses: tokenizer.chat_template, its .tool_use variant for tools, or
// ChatML when the file has neither. -1 when the header or the template can't be read or applied, with
// fornax_llama_last_error saying why.
int fornax_llama_chat_traits(const char * model_path);

// The devices ggml would run a model on, without loading one: every device in ggml's registry, in its order, as a JSON
// array in *out_json (free it with fornax_llama_free):
//   [{"name": "Vulkan0", "description": "AMD Radeon 8060S Graphics (RADV GFX1151)", "backend": "Vulkan",
//     "type": "igpu", "memory_total": n, "memory_free": n, "driver": {"name": "radv", "info": "Mesa 26.2.8"}}, ...]
// name, description, type and memory are ggml_backend_dev_get_props': type is "cpu", "gpu", "igpu" (an integrated GPU,
// using system memory), "accel" (BLAS, AMX: beside the CPU) or "meta"; memory in bytes. backend is the device's registry
// name (ggml_backend_reg_name: "Vulkan", "MTL", "ROCm", "CUDA", "CPU", "BLAS", ...). driver is there only where it can be told:
// in the Vulkan build, a Vulkan device's VkPhysicalDeviceDriverProperties, read from an instance of the shim's own and
// matched to ggml's device by its name and PCI bus id; absent, never guessed, when no physical device or more than one
// matches. Starts llama.cpp's backends, a GPU's runtime among them (fornax_llama_backend_started is 1 after it), but
// allocates no buffer on a device (a CUDA or HIP build does make each GPU's context, to read its free memory). 0, or 7
// with fornax_llama_last_error saying why.
int fornax_llama_devices(char ** out_json);

// 1 once a model has been loaded in this process, or the devices listed (fornax_llama_devices), which starts llama.cpp's
// backends (a GPU's among them); 0 until then. Reading a header (fornax_llama_kv_bytes, fornax_llama_chat_traits) doesn't.
int fornax_llama_backend_started(void);

// Whether a computation in this handle failed part-way, when the GPU may still be at work on its memory. From then on every
// call on it fails with 17, before anything else. destroy frees it still, unless that free fails part-way too.
int fornax_llama_failed(fornax_llama * h);

void fornax_llama_free(void * p);
// Frees the handle: 0. If it failed, earlier or in this (a wait of its own may fail, another model having lost the device),
// returns 17, and what it holds is kept until the process ends.
int fornax_llama_destroy(fornax_llama * h);

#ifdef __cplusplus
}
#endif
