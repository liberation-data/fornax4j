#include "fornax_llama.h"
#include "fornax_failed.h"
#include "llama.h"
#include "chat.h"
#include "common.h"
#include "json.h"
#include "mtmd.h"
#include "mtmd-helper.h"
#include "sampling.h"
#include "gguf.h"
#include "fornax_llama_load.h"
#include "fornax_llama_vocab.h"
#include "fornax_log.h"
#include "unicode.h"         // common_parse_utf8_codepoint: how the chat parser reads bytes
#include "ggml-backend.h"
#ifdef FORNAX_VULKAN
#include "ggml-vulkan.h"   // GGML_VK_NAME
#include <vulkan/vulkan.h>
#endif

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cfloat>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <memory>
#include <mutex>
#include <random>
#include <set>
#include <stdexcept>
#include <string>
#include <type_traits>
#include <vector>

namespace {
thread_local std::string g_err;
int fail(const std::string & e, int rc) { g_err = e; return rc; }

// A call whose computation failed part-way, and every later call of that model (fornax_failed.h).
const int DEAD = 17;

// A chat whose reply the chat parser can't read (#1059): the model's failure, not the request's, which 7 is. The same
// request may well succeed on its next sample, so a server answers it with a 5xx, never a 400.
const int REPLY_UNREADABLE = 18;

// What the chat parser threw for the model's reply (reading_reply), told apart from the request's own failures.
struct unreadable_reply : std::runtime_error {
    using std::runtime_error::runtime_error;
};

// The parser's reading of the reply so far (session.feed or session.finish): its failure as an unreadable_reply, which
// the call fails with REPLY_UNREADABLE. Out of memory stays as it is.
template <class F>
decltype(auto) reading_reply(F && parse) {
    try {
        return parse();
    } catch (const std::bad_alloc &) {
        throw;
    } catch (const std::exception & e) {
        throw unreadable_reply(std::string("the model's reply couldn't be read in its chat format (") + e.what()
                               + "); the request may succeed if sent again");
    }
}

// The code a call's exception fails it with: REPLY_UNREADABLE for a reply the parser couldn't read, else otherwise (a
// chat's 7, the request's; guarded's own failed). The one place that rule lives.
int chat_failure(const std::exception & e, int otherwise = 7) {
    return dynamic_cast<const unreadable_reply *>(&e) ? REPLY_UNREADABLE : otherwise;
}

char * dup(const std::string & s) {
    char * p = (char *) malloc(s.size() + 1);
    if (!p) throw std::bad_alloc();
    memcpy(p, s.c_str(), s.size() + 1);
    return p;
}

// Runs what a call does apart from computing (parsing, tokenizing, allocating): an exception there fails the call, where
// crossing the C boundary would end the process. failed is what the function returns for one, or for an int call
// chat_failure's REPLY_UNREADABLE for a reply the parser couldn't read. A call on a handle that may compute goes through
// on_handle, which runs this inside the model's breaker.
template <class R, class F>
R guarded(const char * what, R failed, F && body) noexcept {
    try {
        return body();
    } catch (const std::exception & e) {
        try { g_err = std::string(what) + ": " + e.what(); } catch (...) { g_err.clear(); }
        if constexpr (std::is_same_v<R, int>) return chat_failure(e, failed);
    }
    return failed;
}

struct sampler_deleter {
    void operator()(llama_sampler * s) const { llama_sampler_free(s); }
    void operator()(common_sampler * s) const { common_sampler_free(s); }
};
using sampler_ptr = std::unique_ptr<llama_sampler, sampler_deleter>;
using chat_sampler_ptr = std::unique_ptr<common_sampler, sampler_deleter>;
}  // namespace

namespace {
// Raw text in whole characters: a token can end part-way through a UTF-8 character (an emoji is often two to four
// tokens), and its bytes alone are no text. take() gives what a token completes, holding back the rest for the next one.
// Bytes that can't be UTF-8 at all become U+FFFD, so the text is always UTF-8; what is held when the generation ends was
// never completed, and is dropped.
struct whole_characters {
    std::string held;

    std::string take(const std::string & piece) {
        held += piece;
        std::string out;
        size_t i = 0;
        while (i < held.size()) {
            const unsigned char c = (unsigned char) held[i];
            const size_t n = c == 0 ? 0 : c < 0x80 ? 1 :  // a NUL is no text: a piece, a C string, would end at it
                              c >= 0xC2 && c < 0xE0 ? 2 : c >= 0xE0 && c < 0xF0 ? 3 : c >= 0xF0 && c < 0xF5 ? 4 : 0;
            size_t k = 1;
            for (; k < n && i + k < held.size(); k++) {
                const unsigned char d = (unsigned char) held[i + k];
                // the second byte rules out overlong forms, surrogates and code points past U+10FFFF
                const unsigned char lo = k > 1 ? 0x80 : c == 0xE0 ? 0xA0 : c == 0xF0 ? 0x90 : 0x80;
                const unsigned char hi = k > 1 ? 0xBF : c == 0xED ? 0x9F : c == 0xF4 ? 0x8F : 0xBF;
                if (d < lo || d > hi) break;
            }
            if (n > 0 && k == n) { out.append(held, i, n); i += n; continue; }
            if (n > 0 && i + k == held.size()) break;  // so far it is one: wait for the rest
            out += "\xEF\xBF\xBD";
            i += k;
        }
        held.erase(0, i);
        return out;
    }
};

// A generated token's log-probability and its likeliest alternatives', for a request with "logprobs" (#667).
struct token_logprob {
    std::string piece;                                   // the token's raw bytes
    float logprob = 0;
    std::vector<std::pair<std::string, float>> top;      // likeliest first
};

// A request's logprobs: each generated token's, placed in the reply's content as the chat parser puts text there.
// OpenAI's logprobs.content has the content's tokens alone, so a token stays pending until the parser's content has its
// bytes next (it may hold text back: the start of what may be a tool call), and is dropped when it can't be there:
// reasoning, a tool call, the template's markup.
struct chat_logprobs {
    int top = -1;                        // the alternatives asked for, 0 to 20; -1: no logprobs
    std::vector<token_logprob> pending;  // generated, not placed yet: oldest first
    size_t placed_bytes = 0;             // of the content, the bytes the placed tokens make
    std::vector<token_logprob> placed;   // in the content, in order
    size_t streamed = 0;                 // of placed, those handed on as LOGPROBS_MARK pieces
    size_t reasoning_seen = 0, calls_seen = 0;  // what the parser had last: when either grows, pending tokens were that
};
}  // namespace

// When a request's work went, as llama-server's server_slot times it (ggml_time_us, microseconds; 0 for not yet): its
// prompt's read began (t_start_process_prompt), its first token was sampled, which ends the read
// (t_prompt_processing), and its last token that is the reply's was (t_token_generation, from the first to it).
struct request_times {
    int64_t start = 0, first = 0, last = 0;
    void started() { if (start == 0) start = ggml_time_us(); }
    // a token sampled: the first ends the prompt's read; one that is the reply's (not its end) is its last so far
    void sampled(bool reply) {
        const int64_t now = ggml_time_us();
        if (first == 0) first = now;
        if (reply) last = now;
    }
};

// llama-server's "timings" (server_slot_stats::to_json), for a request whose prompt had `cache_n` tokens kept and
// `prompt_n` read, and that generated `predicted_n`: prompt_ms from its read's start to its first token (or to now, a
// read stopped before it), predicted_ms from its first token to its last; the rates over the tokens after the first,
// which comes from the prompt's last logits, as llama-server counts its generation's steps.
static common_json chat_timings(const request_times & t, int cache_n, int prompt_n, int predicted_n) {
    const int64_t start = t.start, first = t.first ? t.first : (start ? ggml_time_us() : 0);
    const double prompt_ms = start && first > start ? (first - start) / 1e3 : 0.0;
    const double predicted_ms = t.first && t.last > t.first ? (t.last - t.first) / 1e3 : 0.0;
    const int steps = predicted_n > 0 ? predicted_n - 1 : 0;
    return common_json{
        {"cache_n", (int64_t) cache_n},
        {"prompt_n", (int64_t) prompt_n},
        {"prompt_ms", prompt_ms},
        {"prompt_per_token_ms", prompt_n > 0 ? prompt_ms / prompt_n : 0.0},
        {"prompt_per_second", prompt_ms > 0 ? 1e3 / prompt_ms * prompt_n : 0.0},
        {"predicted_n", (int64_t) predicted_n},
        {"predicted_ms", predicted_ms},
        {"predicted_per_token_ms", steps > 0 ? predicted_ms / steps : 0.0},
        {"predicted_per_second", predicted_ms > 0 ? 1e3 / predicted_ms * steps : 0.0},
    };
}

// One sequence of a batched handle (fornax_llama_create_batched): a request from its prompt to its last token.
struct fornax_llama_slot {
    bool busy = false, cancelled = false;
    std::unique_ptr<common_chat_session> session;  // a chat request; null for a raw prompt
    chat_sampler_ptr chat_smpl;                     // with a session: its grammar, stops and seed
    sampler_ptr raw_smpl;                           // a raw prompt's
    std::vector<llama_token> prompt;
    size_t fed = 0;                                 // prompt tokens decoded so far, those kept from the last request's too
    size_t alone = 0;                               // of them, those decoded as a whole read does: see keep_prompt
    int cached = 0;                                 // prompt tokens kept from the slot's last request (#1043)
    uint64_t caller = 0;                            // whose request it is (fornax_llama_batch_add_json's caller)
    llama_token next = LLAMA_TOKEN_NULL;            // sampled, to decode in the next step
    int pos = 0, generated = 0, max_tokens = -1, i_batch = -1, n_adding = 0;
    std::string raw, sent_content, text;            // text: a raw prompt's output
    std::string sent_reasoning;                     // with stream_reasoning: the reasoning handed on so far
    bool stream_reasoning = false;
    std::vector<common_chat_tool_call> sent_calls;  // with stream_tool_calls: each call's name and arguments handed on
    bool stream_tool_calls = false;
    chat_logprobs logprobs;                         // with "logprobs": each content token's
    whole_characters whole;                         // a raw prompt's output, in whole characters
    request_times times;                            // when its prompt's read began, its first token and its last
};

struct fornax_llama {
    // Open once a call's computation failed part-way: the GPU may still be at work on this handle's memory, and its backend
    // holds what was half recorded. Nothing runs on it again (fornax_failed.h). Set on the thread that runs a call, read
    // from any.
    fornax_failed::breaker failed;
    common_chat_templates_ptr tmpls;
    llama_model *   model = nullptr;
    llama_context * ctx   = nullptr;
    const llama_vocab * vocab = nullptr;
    llama_batch_ext * batch = nullptr;
    mtmd_context *  mctx  = nullptr;  // only for a handle from fornax_llama_create_mm
    enum llama_pooling_type pooling = LLAMA_POOLING_TYPE_NONE;  // not NONE: a handle from fornax_llama_create_pooled
    int pooled_max = 0;  // a pooled handle's largest context: it starts smaller and grows to fit (run_pooled)
    // A pooled handle's fornax_llama_cancel: llama.cpp's abort callback reads it during a batch's compute, which on
    // CPU can take seconds (a whole call may be one batch); cb only gets a say between batches.
    std::atomic<bool> cancelled{false};
    std::vector<fornax_llama_slot> slots;  // not empty: a handle from fornax_llama_create_batched
    // For each sequence (one, or a batched handle's slots): the start of its last chat prompt that its memory holds as a
    // whole read of a prompt beginning with it would leave it (keep_prompt), for the next chat to keep (#1043).
    std::vector<std::vector<llama_token>> kept = std::vector<std::vector<llama_token>>(1);
    // For each sequence, the caller whose chat left its kept start (#1130): a start is kept only for the same caller.
    std::vector<uint64_t> kept_for = std::vector<uint64_t>(1);
    // A chat context's sliding-window cache is as large as the context (swa_full, full_window_cache), as it is unless the
    // load said otherwise: a sliding-window model keeps a prompt's start only then (keeps_prompts).
    bool swa_full = false;
};

namespace {
// As guarded_compute refuses: a lost device's LOST first, as the breaker's own message may say to load the model again.
int fail_dead(fornax_llama * h) { return fail(fornax_failed::dead_message(h->failed), DEAD); }

// guarded, for a call on a handle that may compute, inside the model's breaker (fornax_failed.h): refused at once on a
// model that failed, and failed with DEAD when its computation fails part-way, the model refusing every later call. The
// Metal count is read once body has read its result or waited for its last graph: llama_get_logits and
// llama_get_embeddings synchronize.
template <class F>
int on_handle(fornax_llama * h, const char * what, F && body) noexcept {
    return fornax_failed::guarded_compute(h->failed, DEAD, 7, fail, [&] { return guarded(what, 7, body); });
}

// guarded, for a call on a handle that computes nothing (a batch add, which takes a slot): refused on a model that failed,
// but not failed by a Metal count that moved while it ran, which another model's failure may have done and which would
// leave the slot running with no caller. A step, which computes, fails a model's requests.
template <class F>
int on_handle_no_compute(fornax_llama * h, const char * what, F && body) noexcept {
    if (h->failed.open()) return fail_dead(h);
    return guarded(what, 7, body);
}

// Frees what a handle holds, for a load that failed (in its scope: what a failed compute leaves is kept) or a close. A wait
// may throw here, another model having lost the device: what is left is kept then.
void release(fornax_llama * h) {
    if (h->ctx) try { llama_synchronize(h->ctx); } catch (...) {}
    if (fornax_failed::scope::threw()) return;
    // The slots' sequences aren't cleared, which may be work for the device: the context goes whole.
    h->slots.clear();
    h->tmpls.reset();
    if (h->batch) llama_batch_ext_free(h->batch);
    if (h->ctx) llama_free(h->ctx);
    if (h->mctx && !fornax_failed::scope::threw()) mtmd_free(h->mctx);
    if (h->model && !fornax_failed::scope::threw()) llama_model_free(h->model);
}

// A load that failed.
void discard(fornax_llama * h) {
    release(h);
    delete h;
}

// A token is sampled after synchronize() has waited: a grammar may throw there, which is the request's failure and no
// more. What throws in the compute or the wait is the model's (fornax_failed.h).
void synchronize(fornax_llama * h) { llama_synchronize(h->ctx); }

int process(fornax_llama * h) { return llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, h->batch); }

// A pooled handle (fornax_llama_create_pooled) has no logits to sample from.
int require_generative(fornax_llama * h) {
    if (!h->slots.empty()) return fail("this model was loaded with slots: its requests go through fornax_llama_batch_add", 16);
    if (h->pooling != LLAMA_POOLING_TYPE_NONE)
        return fail(h->pooling == LLAMA_POOLING_TYPE_RANK ? "this model was loaded as a reranker: it can only rerank"
                                                          : "this model was loaded for embeddings: it can only embed", 14);
    return 0;
}

sampler_ptr simple_sampler(float temperature, float top_p, float min_p, uint32_t seed) {
    sampler_ptr owned(llama_sampler_chain_init(llama_sampler_chain_default_params()));
    llama_sampler * smpl = owned.get();
    if (temperature <= 0) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        if (top_p > 0 && top_p < 1) llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
        if (min_p > 0) llama_sampler_chain_add(smpl, llama_sampler_init_min_p(min_p, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(seed));
    }
    return owned;
}

// Decodes `cur` at positions pos.., with logits for its last token, in as many batches as it takes: the batch holds
// n_batch tokens, and a token that didn't fit would leave no logits to sample, which aborts. Each batch goes to
// llama.cpp a ubatch (n_ubatch tokens) at a time, split where llama.cpp would split it itself (from the batch's start),
// so each ubatch is the same computation either way, and a stop doesn't wait for the rest of a batch (#1098).
// Before each ubatch but the first, cb gets an empty piece, and may stop the call there: DECODE_STOPPED, with *done
// (if given) the tokens decoded before the stop, all of them whole ubatches.
const int DECODE_STOPPED = 1 << 20;  // no code of llama_process's
int decode(fornax_llama * h, const llama_token * cur, int n_cur, int pos, fornax_llama_token_cb cb, void * user,
           int * done = nullptr) {
    if (n_cur <= 0) return -1;  // nothing to decode: the logits a caller samples next would be an earlier call's, or none
    const int n_batch = (int) llama_n_batch(h->ctx), n_ubatch = std::min((int) llama_n_ubatch(h->ctx), n_batch);
    for (int batch = 0; batch < n_cur; batch += n_batch) {
        const int batch_end = std::min(n_cur, batch + n_batch);
        for (int from = batch; from < batch_end; from += n_ubatch) {
            // waits for the ubatches before, so the call that stops is the one a failure of theirs fails (on_handle)
            if (from > 0 && cb && cb("", 0, user) != 0) {
                llama_synchronize(h->ctx);
                if (done) *done = from;
                return DECODE_STOPPED;
            }
            const int n = std::min(batch_end - from, n_ubatch);
            llama_batch_ext_clear(h->batch);
            for (int i = 0; i < n; i++) {
                int idx = llama_batch_ext_add_token(h->batch, 0, cur[from + i]);
                if (idx < 0) return idx;
                llama_pos p = pos + from + i;
                llama_batch_ext_set_pos(h->batch, idx, &p);
            }
            if (from + n == n_cur) llama_batch_ext_set_output_logits(h->batch, n - 1, true);
            if (int r = process(h); r != 0) return r;
            // waits for the ubatch, so that the stop asked next is seen with no more work queued behind it: llama.cpp
            // computes a ubatch asynchronously, and the next would otherwise be queued while this one runs
            if (cb && from + n < n_cur) llama_synchronize(h->ctx);
        }
    }
    return 0;
}

// ---- a chat prompt's start kept from the request before (#1043) ----
//
// A chat whose prompt begins as its sequence's last one did keeps that start in the memory and decodes only the rest,
// with the same result to the last bit as a whole read on a fresh memory. A whole read decodes the prompt from position
// 0 in batches of n_batch, which llama.cpp splits into ubatches of n_ubatch: a ubatch starts at a multiple of n_ubatch
// (n_batch is one, or the prompt fits one batch), and each is the same computation, its shape and the cells before it
// alike, however the prompt goes on after it. Kept, a start is whole ubatches, and the rest is decoded from a multiple
// of n_ubatch, so it meets the same ubatches as a whole read would. A ubatch of another length runs other kernels
// (other GPU tiles, other sums), whose last bits differ: a part ubatch is never kept, nor what generation decoded a
// token at a time, nor the prompt's last ubatch, whose graph gave the logits. Freed cells read as a fresh memory's
// (native/patches/llama.cpp/0031), and the rest's cells follow the kept ones as a whole read's do (seq_rm leaves the
// cache's head at the first one it frees).

// Whether this handle's memory can keep a prompt's start, as above. A recurrent or hybrid memory holds a sequence's
// last state only, and can't take tokens off its end. An encoder's model reads its prompt whole, and a diffusion
// model's isn't decoded in order. A sliding-window model keeps one only with a full-size window cache
// (full_window_cache): one of the window's size reuses the cells of positions its window has passed, so that what it
// holds, and in which cells, would depend on what came before, and a start kept would have lost the positions the rest
// attends to.
bool keeps_prompts(const fornax_llama * h) {
    const uint32_t n_batch = llama_n_batch(h->ctx), n_ubatch = llama_n_ubatch(h->ctx);
    return !llama_model_is_recurrent(h->model) && !llama_model_is_hybrid(h->model) && !llama_model_is_diffusion(h->model)
           && !llama_model_has_encoder(h->model) && (h->swa_full || llama_model_n_swa(h->model) == 0)
           && (n_batch % n_ubatch == 0 || n_batch >= llama_n_ctx(h->ctx));
}

// A chat context's sliding-window cache, for a model with one (gpt-oss, Gemma 2 to 4): with swa_full (the default), as
// large as the context, so that its cells hold every position in order, as the other layers' do, and a prompt's start
// can be kept (keeps_prompts); its layers still attend to their window only. Without, the window's size (plus a ubatch),
// as llama-server's default: less memory, and every prompt read whole. fornax_llama_kv_bytes counts either.
void full_window_cache(fornax_llama * h, llama_context_params & cp, int swa_full) {
    cp.swa_full = h->swa_full = swa_full != 0;
}

// How many of prompt's first tokens sequence seq keeps from its last chat: the start the two share, in whole ubatches,
// short of the prompt's last token (decoded, it gives the logits). A kept start belongs to the caller whose chat left
// it (#1130): another caller's chat keeps none of it, however much the two share.
int kept_tokens(const fornax_llama * h, int seq, const std::vector<llama_token> & prompt, uint64_t caller) {
    if (!keeps_prompts(h) || prompt.empty() || h->kept_for[seq] != caller) return 0;
    const auto & k = h->kept[seq];
    size_t n = 0;
    while (n < k.size() && n + 1 < prompt.size() && k[n] == prompt[n]) n++;
    const size_t u = llama_n_ubatch(h->ctx);
    return (int) (n / u * u);
}

// Sequence seq's memory with prompt's first `cached` tokens kept (kept_tokens, for this caller) and the rest taken off,
// or emptied for none; returns the tokens kept. Until keep_prompt, it keeps no more than those, and what it keeps from
// then on is this caller's.
int keep_start(fornax_llama * h, int seq, const std::vector<llama_token> & prompt, int cached, uint64_t caller) {
    llama_memory_t mem = llama_get_memory(h->ctx);
    h->kept[seq].clear();
    h->kept_for[seq] = caller;
    if (cached > 0 && llama_memory_seq_rm(mem, seq, cached, -1)) {
        h->kept[seq].assign(prompt.begin(), prompt.begin() + cached);
        return cached;
    }
    // A serial handle's one sequence: cleared as every whole read was before (#1043), the same cells for it
    if (h->slots.empty()) llama_memory_clear(mem, true);
    else llama_memory_seq_rm(mem, seq, -1, -1);
    return 0;
}

// Records that sequence seq's memory holds prompt's first `alone` tokens as a whole read decodes them: what the next
// chat may keep of them (kept_tokens), whole ubatches short of the last one.
void keep_prompt(fornax_llama * h, int seq, const std::vector<llama_token> & prompt, size_t alone) {
    if (!keeps_prompts(h) || prompt.empty()) return;
    const size_t u = llama_n_ubatch(h->ctx), n = std::min(alone, prompt.size() - 1) / u * u;
    h->kept[seq].assign(prompt.begin(), prompt.begin() + (ptrdiff_t) n);
}

// The memory was used otherwise (media, decide, a raw prompt, a failure): no sequence keeps a chat prompt's start.
void forget_prompts(fornax_llama * h) {
    for (auto & k : h->kept) k.clear();
}

// Samples and decodes until end of turn, max_tokens or a full context, starting from logits already computed for
// the prompt (which ends at position pos and fills `cells` of the context). Positions and cells differ after an
// M-RoPE image (Qwen-VL: ~40 positions for ~1200 tokens), and it's the cells that run out.
int generate(fornax_llama * h, llama_sampler * smpl, int pos, int cells, int max_tokens, fornax_llama_token_cb cb,
             void * user, std::string & out, int & generated) {
    const int n_ctx = (int) llama_n_ctx(h->ctx);
    whole_characters text;
    while (max_tokens <= 0 || generated < max_tokens) {
        synchronize(h);
        llama_token tok = llama_sampler_sample(smpl, h->ctx, -1);
        if (llama_vocab_is_eog(h->vocab, tok)) break;
        std::string piece = text.take(common_token_to_piece(h->vocab, tok, true));  // a token of any length
        out += piece;
        generated++;
        if (cb && cb(piece.data(), piece.size(), user) != 0) break;
        if (cells + 1 > n_ctx) break;  // context full: return what we have
        if (int r = decode(h, &tok, 1, pos, nullptr, nullptr); r != 0) return fail("llama_process failed: " + std::to_string(r), 3);
        pos++;
        cells++;
    }
    llama_synchronize(h->ctx);  // the last decode, when max_tokens ended the loop: its failure is this call's
    return 0;
}

// Packed RGB buffers (3 bytes a pixel) as mtmd bitmaps, in order.
std::vector<mtmd::bitmap_ptr> rgb_bitmaps(const unsigned char ** rgb, const uint32_t * widths, const uint32_t * heights, int n) {
    std::vector<mtmd::bitmap_ptr> out;
    for (int i = 0; i < n; i++) {
        if (!rgb[i] || widths[i] == 0 || heights[i] == 0) throw std::invalid_argument("image " + std::to_string(i) + " is empty");
        out.emplace_back(mtmd_bitmap_init(widths[i], heights[i], rgb[i]));
    }
    return out;
}

std::vector<mtmd_bitmap *> raw(const std::vector<mtmd::bitmap_ptr> & v) {
    std::vector<mtmd_bitmap *> out;
    for (const auto & b : v) out.push_back(b.get());
    return out;
}

std::string base64_decode(const std::string & in) {
    static const std::string chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    int val = 0, bits = -8;
    for (unsigned char c : in) {
        if (c == '=') break;
        if (isspace(c)) continue;
        size_t d = chars.find(c == '-' ? '+' : c == '_' ? '/' : (char) c);
        if (d == std::string::npos) throw std::invalid_argument("invalid base64 in a media part");
        val = ((val << 6) | (int) d) & 0xFFFFFF;
        bits += 6;
        if (bits >= 0) { out.push_back((char) ((val >> bits) & 0xFF)); bits -= 8; }
    }
    return out;
}

// The marker for media inside a chat: no user text will contain it, so only Fornax's own media parts become media.
const std::string & private_marker() {
    static const std::string m = [] {
        std::random_device rd;
        char buf[64];
        snprintf(buf, sizeof buf, "<__fornax_media_%08x%08x__>", rd(), rd());
        return std::string(buf);
    }();
    return m;
}

// mtmd_tokenize asserts that a clip holds more than one sample (mtmd.cpp, GGML_ASSERT(buf.size() > sizeof(float))), which
// aborts the process, so one sample is refused here (#205). Counted at the model's rate: a few at 44.1 kHz become one.
const size_t MIN_AUDIO_SAMPLES = 2;

// A shorter clip gets silence up to this. Each audio encoder has a minimum of its own, and some assert it instead of
// failing (mtmd's conformer needs more than one mel frame), which aborts the process; a tenth of a second is past all
// of them (the longest hops are 20 ms, and Higgs Audio needs three frames).
size_t padded_audio_samples(const fornax_llama * h) {
    const int rate = mtmd_get_audio_sample_rate(h->mctx);
    return rate > 0 ? (size_t) rate / 10 : 0;
}

// Samples an encoder can take: numbers, and none so large that its power isn't one. mtmd's encoders check neither. 2^32 is
// past any integer sample taken for a float, and, by arithmetic rather than by test, safe: the largest step is a power
// spectrum of 2048 samples scaled by 2^15 (ZONOS3's), (2^32 * 2^15 * 2^11)^2 = 2^116 over 2^10 bins, under a float's 2^128.
const float LARGEST_SAMPLE = 4294967296.f;
const char * const NOT_SOUND = " has samples that aren't numbers, or are far too large: they should be from -1 to 1";

bool sound(const float * pcm, size_t n) {
    return std::all_of(pcm, pcm + n, [](float f) { return std::isfinite(f) && std::fabs(f) <= LARGEST_SAMPLE; });
}

// A clip of n samples (at least MIN_AUDIO_SAMPLES) as an mtmd audio bitmap, with silence after it if it's very short.
mtmd_bitmap * audio_bitmap(const fornax_llama * h, const float * pcm, size_t n) {
    const size_t least = h->mctx ? padded_audio_samples(h) : 0;
    if (n >= least) return mtmd_bitmap_init_from_audio(n, pcm);
    std::vector<float> padded(least, 0.0f);
    std::copy(pcm, pcm + n, padded.begin());
    return mtmd_bitmap_init_from_audio(padded.size(), padded.data());
}

// Mono float PCM buffers, at the model's sample rate, as mtmd audio bitmaps, in order.
std::vector<mtmd::bitmap_ptr> pcm_bitmaps(fornax_llama * h, const float ** pcm, const uint32_t * n_samples, int n) {
    std::vector<mtmd::bitmap_ptr> out;
    for (int i = 0; i < n; i++) {
        if (!pcm[i] || n_samples[i] == 0) throw std::invalid_argument("audio " + std::to_string(i) + " is empty");
        if (n_samples[i] < MIN_AUDIO_SAMPLES)
            throw std::invalid_argument("audio " + std::to_string(i) + " is too short: one sample at the model's rate");
        if (!sound(pcm[i], n_samples[i]))
            throw std::invalid_argument("audio " + std::to_string(i) + NOT_SOUND);
        out.emplace_back(audio_bitmap(h, pcm[i], n_samples[i]));
    }
    return out;
}

// Images and audio found in a request. `owned` keeps the ones decoded here alive; `all` is every one, in prompt order.
struct request_media {
    std::vector<mtmd::bitmap_ptr> owned;
    std::vector<mtmd_bitmap *> all;
};

// What mtmd may do with a media file: decode it itself. Left to itself, it hands whatever it can't decode to ffprobe and
// ffmpeg, and a playlist or a manifest has those open the files and URLs it names. Fornax builds mtmd without them
// (MTMD_VIDEO=OFF, which alone covers WebP); in a build that has them, a decoder that refuses everything is asked instead.
mtmd_helper_init_opt no_video() {
    static const mtmd_helper_video_decoder refuses = [] {
        mtmd_helper_video_decoder d = {};
        d.open = [](void *, const char *, const unsigned char *, size_t, mtmd_helper_video_stream_info *) -> void * { return nullptr; };
        d.read_frame = [](void *, unsigned char *, uint32_t, uint32_t) { return false; };
        d.close = [](void *) {};
        return d;
    }();
    mtmd_helper_init_opt opt = mtmd_helper_init_opt_default();
    opt.video_params.decoder = &refuses;
    return opt;
}

// A media file decoded by mtmd (images: PNG, JPEG, ...; audio: WAV, MP3, FLAC), refused if it isn't the kind the
// part said it was: an image_url that holds audio would otherwise reach the model as audio, and the reverse.
mtmd_bitmap * decode_media(fornax_llama * h, const std::string & bytes, bool audio, const char * part) {
    auto w = mtmd_helper_bitmap_init_from_buf(h->mctx, (const unsigned char *) bytes.data(), bytes.size(), false,
                                              no_video());
    if (w.video_ctx) {  // a video's bitmap reads its frames from video_ctx as it's tokenized: freed together, unused
        if (w.bitmap) mtmd_bitmap_free(w.bitmap);
        mtmd_helper_video_free(w.video_ctx);
        throw std::invalid_argument(std::string("an ") + part + " part holds a video, which isn't supported");
    }
    if (!w.bitmap)
        throw std::invalid_argument(std::string("could not decode an ") + part + (audio
            ? " audio file: it must be WAV, MP3 or FLAC, so convert it to one first"
            : " image: it must be PNG, JPEG, GIF or BMP, so convert it to one first (WebP, HEIC and AVIF aren't read)"));
    if (mtmd_bitmap_is_audio(w.bitmap) != audio) {
        mtmd_bitmap_free(w.bitmap);
        throw std::invalid_argument(std::string("an ") + part + " part holds " + (audio ? "an image" : "audio"));
    }
    if (audio && mtmd_bitmap_get_n_bytes(w.bitmap) < MIN_AUDIO_SAMPLES * sizeof(float)) {
        mtmd_bitmap_free(w.bitmap);
        throw std::invalid_argument(std::string("an ") + part + " part's audio is too short: under two samples at the model's rate");
    }
    if (audio && !sound((const float *) mtmd_bitmap_get_data(w.bitmap), mtmd_bitmap_get_n_bytes(w.bitmap) / sizeof(float))) {
        mtmd_bitmap_free(w.bitmap);
        throw std::invalid_argument(std::string("an ") + part + " part's audio" + NOT_SOUND);
    }
    if (audio && mtmd_bitmap_get_n_bytes(w.bitmap) < padded_audio_samples(h) * sizeof(float)) {
        mtmd::bitmap_ptr clip(w.bitmap);
        return audio_bitmap(h, (const float *) mtmd_bitmap_get_data(w.bitmap), mtmd_bitmap_get_n_bytes(w.bitmap) / sizeof(float));
    }
    return w.bitmap;
}

// Replaces the image and audio parts of the request's messages with media markers, collecting the media in order:
// {"type": "image", "index": i} is images[i]; {"type": "image_url", ...} is a base64 data: URI (PNG, JPEG, ...);
// {"type": "audio", "index": i} is audio[i]; {"type": "input_audio", "input_audio": {"data": base64, "format": ...}}
// is an encoded audio file (WAV, MP3, FLAC: mtmd tells them apart by their bytes, so format isn't needed).
void take_media(fornax_llama * h, common_json & messages, const std::vector<mtmd_bitmap *> & images,
                const std::vector<mtmd_bitmap *> & audio, request_media & out) {
    if (!messages.is_array()) return;
    for (auto & m : messages) {
        if (!m.is_object() || !m.contains("content") || !m.at("content").is_array()) continue;
        for (auto & p : m.at("content")) {
            std::string type = p.is_object() ? p.value("type", "") : "";
            const bool is_image = type == "image" || type == "image_url";
            const bool is_audio = type == "audio" || type == "input_audio";
            if (!is_image && !is_audio) continue;
            if (is_image && (!h->mctx || !mtmd_support_vision(h->mctx)))
                throw std::invalid_argument(h->mctx ? "this model takes no images (its mmproj has no vision encoder)"
                                                    : "this model takes no images (load it with its mmproj)");
            if (is_audio && (!h->mctx || !mtmd_support_audio(h->mctx)))
                throw std::invalid_argument(h->mctx ? "this model takes no audio (its mmproj has no audio encoder)"
                                                    : "this model takes no audio (load it with its mmproj)");
            if (type == "image" || type == "audio") {
                const auto & given = type == "image" ? images : audio;
                int64_t i = p.at("index").get<int64_t>();
                if (i < 0 || i >= (int64_t) given.size())
                    throw std::invalid_argument(type + " index " + std::to_string(i) + " out of range (" +
                                                std::to_string(given.size()) + " given)");
                out.all.push_back(given[i]);
            } else if (type == "image_url") {
                std::string url = p.at("image_url").at("url").get<std::string>();
                size_t comma = url.find(',');
                if (url.rfind("data:", 0) != 0 || comma == std::string::npos || comma < 6 ||
                    url.compare(comma - 6, 6, "base64") != 0)
                    throw std::invalid_argument("image_url must be a base64 data: URI");
                out.owned.emplace_back(decode_media(h, base64_decode(url.substr(comma + 1)), false, "image_url"));
                out.all.push_back(out.owned.back().get());
            } else {
                std::string data = p.at("input_audio").at("data").get<std::string>();
                out.owned.emplace_back(decode_media(h, base64_decode(data), true, "input_audio"));
                out.all.push_back(out.owned.back().get());
            }
            p = common_json{{"type", "media_marker"}, {"text", private_marker()}};
        }
    }
}

// A rendered chat prompt with media markers, tokenized with the images and audio in their places. Template text may
// carry special tokens; user-supplied text must not be parsed for them.
int tokenize_chat(fornax_llama * h, const common_chat_prompt & prompt, const std::vector<mtmd_bitmap *> & bmps,
                  mtmd::input_chunks_ptr & chunks) {
    const std::string & marker = private_marker();
    struct seg { std::string text; bool special; int media; };  // media: the one that follows the text, or -1
    std::vector<seg> segs;
    int next = 0;
    for (const auto & part : prompt.parts) {
        size_t start = 0, at;
        while ((at = part.text.find(marker, start)) != std::string::npos) {
            segs.push_back({part.text.substr(start, at - start), !part.is_input(), next++});
            start = at + marker.size();
        }
        segs.push_back({part.text.substr(start), !part.is_input(), -1});
    }
    if (next != (int) bmps.size())
        return fail("the chat template placed " + std::to_string(next) + " of " + std::to_string(bmps.size()) + " media", 9);
    std::vector<mtmd_input_text> texts(segs.size());
    std::vector<mtmd_input_part> parts;
    for (size_t i = 0; i < segs.size(); i++) {
        texts[i] = {segs[i].text.data(), segs[i].text.size(), false, segs[i].special};
        if (!segs[i].text.empty()) parts.push_back({&texts[i], nullptr});
        if (segs[i].media >= 0) parts.push_back({nullptr, bmps[segs[i].media]});
    }
    std::vector<const mtmd_input_part *> ptrs;
    for (const auto & p : parts) ptrs.push_back(&p);
    chunks.reset(mtmd_input_chunks_init());
    if (int r = mtmd_tokenize_from_parts(h->mctx, chunks.get(), ptrs.data(), ptrs.size(), true); r != 0)
        return fail("tokenizing the prompt with media failed: " + std::to_string(r), 10);
    return 0;
}

// Runs a prompt with media through the model from position 0 (images and audio through their encoders, then
// everything through the language model), leaving the logits of its last token. *out_pos is the position after it, and
// *out_n_prompt the number of tokens (context cells) it took.
int eval_chunks(fornax_llama * h, const mtmd_input_chunks * chunks, int * out_pos, int * out_n_prompt) {
    if (mtmd_input_chunks_size(chunks) == 0) return fail("empty prompt", 1);  // it would leave nothing to sample from
    // only a text chunk leaves logits: sampling after an image would read another call's, or abort
    if (mtmd_input_chunk_get_type(mtmd_input_chunks_get(chunks, mtmd_input_chunks_size(chunks) - 1)) != MTMD_INPUT_CHUNK_TYPE_TEXT)
        return fail("the prompt ends with an image or audio: this model needs text after it", 1);
    const int n_ctx = (int) llama_n_ctx(h->ctx);
    const int n = (int) mtmd_helper_get_n_tokens(chunks);
    if (n >= n_ctx) return fail("prompt (" + std::to_string(n) + " tokens) exceeds context " + std::to_string(n_ctx), 2);
    forget_prompts(h);  // read whole, and nothing of it kept: an image's tokens aren't a text prompt's
    llama_memory_clear(llama_get_memory(h->ctx), true);
    llama_pos new_pos = 0;
    if (int r = (mtmd_helper_eval_chunks(h->mctx, h->ctx, chunks, 0, 0, (int) llama_n_batch(h->ctx), true, &new_pos)); r != 0)
        return fail("evaluating the prompt and media failed: " + std::to_string(r), 8);
    *out_pos = (int) new_pos;
    *out_n_prompt = n;
    return 0;
}

// Whether an OpenAI-style chat request asks for thinking: its own boolean enable_thinking, then chat_template_kwargs' one,
// else on. The one reading for the prompt (chat_inputs) and the sampler (chat_sampling), so the two never disagree.
bool chat_thinking(const common_json & req) {
    if (req.contains("enable_thinking")) return req.value("enable_thinking", true);
    if (req.contains("chat_template_kwargs") && req.at("chat_template_kwargs").is_object()) {
        const common_json & kwargs = req.at("chat_template_kwargs");
        if (kwargs.contains("enable_thinking") && kwargs.at("enable_thinking").is_boolean()) return kwargs.at("enable_thinking").get<bool>();
    }
    return true;
}

// The template inputs of an OpenAI-style chat request: messages, tools, tool choice, thinking, a JSON schema, and
// variables for the template: chat_template_kwargs as llama-server takes them, and reasoning_effort (gpt-oss's
// low, medium or high), which is one of them.
common_chat_templates_inputs chat_inputs(const common_json & req) {
    common_chat_templates_inputs in;
    in.messages = common_chat_msgs_parse_oaicompat(req.at("messages"));
    if (req.contains("tools") && !req.at("tools").is_null()) in.tools = common_chat_tools_parse_oaicompat(req.at("tools"));
    if (req.contains("tool_choice") && req.at("tool_choice").is_string()) {
        // auto, none or required; llama.cpp's parser takes an object (a named tool) too, which a request doesn't send here
        const std::string choice = req.at("tool_choice").get<std::string>();
        if (choice != "auto" && choice != "none" && choice != "required") throw std::invalid_argument("Invalid tool_choice: " + choice);
        in.tool_choice = common_chat_tool_choice_parse_oaicompat(choice, in.tools);
    }
    in.parallel_tool_calls = req.value("parallel_tool_calls", true);
    in.enable_thinking     = chat_thinking(req);
    if (req.contains("chat_template_kwargs") && req.at("chat_template_kwargs").is_object()) {
        for (const auto & [k, v] : req.at("chat_template_kwargs").items()) in.chat_template_kwargs[k] = v.dump();
        // the template reads kwargs over in.enable_thinking: drop it, so the prompt and the parser agree on one value
        in.chat_template_kwargs.erase("enable_thinking");
    }
    if (req.contains("reasoning_effort") && req.at("reasoning_effort").is_string())
        in.chat_template_kwargs["reasoning_effort"] = req.at("reasoning_effort").dump();
    in.reasoning_format    = COMMON_REASONING_FORMAT_DEEPSEEK;  // thinking goes to reasoning_content
    // A model that never thinks has no reasoning to read, and a request's grammar (a schema, tools) needs no thinking
    // block before its answer: its text runs free, and a model blocked from the token it wants opens the block
    // instead and never closes it (#618)
    if (!req.value("thinks", true)) in.reasoning_format = COMMON_REASONING_FORMAT_NONE;
    if (req.contains("json_schema") && !req.at("json_schema").is_null()) in.json_schema = req.at("json_schema").dump();
    return in;
}

// An integer of the request's, or dflt. Read whole: a number past 32 bits is held at the nearest, where converting it to
// an int would wrap it round to another number.
int request_int(const common_json & req, const char * key, int dflt) {
    if (!req.contains(key) || req.at(key).is_null()) return dflt;
    return (int) std::clamp(req.at(key).get<int64_t>(), (int64_t) INT32_MIN, (int64_t) INT32_MAX);
}

// A request's number as a float, which it must fit: a double past a float's range (1e300) made one is undefined
// behaviour.
float request_float(const common_json & v, const std::string & what) {
    const double d = v.is_number() ? v.get<double>() : NAN;
    if (!(std::fabs(d) <= FLT_MAX)) throw std::invalid_argument(what + " must be a number");
    return (float) d;
}

// A request's "logit_bias", OpenAI's: an object from token ids (as strings) to a number added to that token's logit, or
// false to ban it, as llama-server takes it. Network input, so an id that isn't a whole number in the model's vocabulary
// is refused (an exception: rc 7, a 400), where llama-server drops it: a reply made without a bias the caller asked for
// would pass for one made with it (#393). A key of text, which llama-server tokenizes, is refused too: OpenAI's keys
// are token ids.
std::vector<llama_logit_bias> chat_logit_bias(const common_json & req, const llama_vocab * vocab) {
    std::vector<llama_logit_bias> out;
    if (!req.contains("logit_bias") || req.at("logit_bias").is_null()) return out;
    const common_json & bias = req.at("logit_bias");
    if (!bias.is_object()) throw std::invalid_argument("logit_bias must be an object from token ids to biases");
    const int64_t n_vocab = llama_vocab_n_tokens(vocab);
    for (const auto & [key, value] : bias.items()) {
        // digits alone, without a leading 0: " 7", "+7" and "007" would each be 7, and two keys for one token add up
        const bool digits = !key.empty() && key.size() <= 10 && (key == "0" || key[0] != '0')
                            && std::all_of(key.begin(), key.end(), [](unsigned char c) { return std::isdigit(c); });
        const long long id = digits ? std::stoll(key) : -1;
        if (id < 0 || id >= n_vocab)
            throw std::invalid_argument("logit_bias: " + key + " isn't a token id of this model (0 to "
                                        + std::to_string(n_vocab - 1) + ")");
        const float b = value.is_boolean() && !value.get<bool>() ? -INFINITY  // llama-server's ban
                        : request_float(value, "logit_bias: token " + key + "'s bias");
        out.push_back({(llama_token) id, b});
    }
    return out;
}

// Whether the session's generation prompt opens a thought it doesn't close: its last thinking start tag has no end tag
// after it. Such a template thinks whatever enable_thinking says, as DeepSeek-R1's distills' do (<think> after the
// assistant's turn, and no switch); one that can turn thinking off writes no start tag (Gemma 4 E4B, gpt-oss, Ministral 3
// Reasoning) or closes its block (Qwen3, Gemma 4 31B).
bool opens_thought(const common_chat_session & session) {
    const std::string & prompt = session.generation_prompt();
    const size_t at = prompt.rfind(session.thinking_start_tag());
    if (at == std::string::npos) return false;
    for (const auto & tag : session.thinking_end_tags())
        if (!tag.empty() && prompt.find(tag, at + session.thinking_start_tag().size()) != std::string::npos) return false;
    return true;
}

// A request's sampling options, with the session's grammar (tools, a JSON schema) and its triggers. OpenAI's
// frequency_penalty and presence_penalty count the tokens generated so far over llama.cpp's default window, the last 64
// (penalty_last_n), as llama-server's chat completions do; apply_sampling sets only the grammar and its triggers.
common_params_sampling chat_sampling(const common_json & req, const common_chat_session & session,
                                     const llama_vocab * vocab) {
    common_params_sampling sp;
    sp.temp  = (float) req.value("temperature", 0.7);
    sp.top_p = (float) req.value("top_p", 0.95);
    sp.min_p = (float) req.value("min_p", 0.05);
    sp.top_k = request_int(req, "top_k", 40);
    int64_t seed = req.value("seed", (int64_t) -1);
    sp.seed = seed < 0 ? LLAMA_DEFAULT_SEED : (uint32_t) seed;
    auto number = [&](const char * key) { return req.contains(key) && !req.at(key).is_null() ? request_float(req.at(key), key) : 0.0f; };
    sp.penalty_freq    = number("frequency_penalty");
    sp.penalty_present = number("presence_penalty");
    sp.logit_bias      = chat_logit_bias(req, vocab);
    session.apply_sampling(sp);
    // Thinking off: a thought the model opens anyway is closed at once, as llama-server's --reasoning-budget 0 does. A
    // template's switch may only ever turn thinking on: Gemma 4's, off, writes no <|think|> and leaves the thought
    // channel unclosed, and its grammar allows a whole thought before a schema's answer, which E4B then opens by itself
    // (#1392). The prompt's own closed block (Qwen3's empty <think></think>) is read as the generation prompt is. A
    // template whose prompt opens the thought itself has a model that always thinks (DeepSeek-R1's distills): a budget
    // of 0 would close that thought before a word of it and leave its end tag in the answer, so it gets none.
    if (!chat_thinking(req) && !session.thinking_start_tag().empty() && !session.thinking_end_tags().empty()
            && !opens_thought(session)) {
        sp.reasoning_budget_tokens = 0;
        sp.reasoning_budget_start  = common_tokenize(vocab, session.thinking_start_tag(), false, true);
        sp.reasoning_budget_end.clear();
        for (const auto & tag : session.thinking_end_tags())
            if (!tag.empty()) sp.reasoning_budget_end.push_back(common_tokenize(vocab, tag, false, true));
        if (!sp.reasoning_budget_end.empty()) sp.reasoning_budget_forced = sp.reasoning_budget_end.front();
    }
    return sp;
}

// The most alternatives a token's logprobs list: OpenAI's top_logprobs goes to 20.
const int MAX_TOP_LOGPROBS = 20;

// A request's "logprobs" and "top_logprobs", OpenAI's: the alternatives to list for each token, 0 to 20, or -1 for no
// logprobs. Network input: anything else is refused (an exception: rc 7), a top_logprobs above 0 without "logprobs":
// true among it, as OpenAI refuses it; 0 without it asks for nothing, and passes (as fornax-server, #393).
int chat_logprobs_top(const common_json & req) {
    auto given = [&](const char * key) { return req.contains(key) && !req.at(key).is_null(); };
    const bool on = given("logprobs") && req.at("logprobs").is_boolean() && req.at("logprobs").get<bool>();
    if (given("logprobs") && !req.at("logprobs").is_boolean()) throw std::invalid_argument("logprobs must be true or false");
    if (!given("top_logprobs")) return on ? 0 : -1;
    const common_json & top = req.at("top_logprobs");
    const int64_t n = top.is_number_integer() ? top.get<int64_t>() : -1;  // an unsigned past int64's range reads negative
    if (n < 0 || n > MAX_TOP_LOGPROBS)
        throw std::invalid_argument("top_logprobs must be a whole number from 0 to " + std::to_string(MAX_TOP_LOGPROBS));
    if (on) return (int) n;
    if (n == 0) return -1;
    throw std::invalid_argument("top_logprobs needs logprobs: true");
}

// A log-probability as JSON takes it: a NaN or an infinity would be written as null, where a client reads a number. As
// llama-server, the lowest float stands for a probability of 0.
float finite_logprob(double lp) { return std::isfinite(lp) ? (float) std::min(lp, 0.0) : -FLT_MAX; }

// The log of the softmax's denominator over a vocabulary's logits, shifted by the largest so no exp overflows: a token's
// log-probability is its logit less this.
double log_sum_exp(const float * logits, int n_vocab) {
    float max = -INFINITY;
    for (int i = 0; i < n_vocab; i++) max = std::max(max, logits[i]);
    double sum = 0;
    for (int i = 0; i < n_vocab; i++) sum += std::exp((double) logits[i] - max);
    return max + std::log(sum);
}

// The token's log-probability and the top likeliest tokens', over the softmax of every token's logit as the model gave
// them (the output at idx, -1 for the last): the model's own probabilities, before the sampler's penalties, biases,
// temperature and truncation, as OpenAI's logprobs and llama-server's (its n_probs, without post_sampling_probs) are. One
// pass for the softmax's sum and one for the top, which stays sorted (likeliest first; a tie goes to the lower id).
token_logprob token_logprobs(fornax_llama * h, int idx, llama_token tok, int top) {
    const float * logits = llama_get_logits_ith(h->ctx, idx);
    const int n_vocab = llama_vocab_n_tokens(h->vocab);
    token_logprob out;
    out.piece = common_token_to_piece(h->vocab, tok, true);
    if (!logits || n_vocab <= 0) { out.logprob = -FLT_MAX; return out; }
    const double lse = log_sum_exp(logits, n_vocab);
    out.logprob = tok >= 0 && tok < n_vocab ? finite_logprob(logits[tok] - lse) : -FLT_MAX;
    std::vector<llama_token> best;  // at most top, likeliest first
    best.reserve(top + 1);
    for (int i = 0; i < n_vocab && top > 0; i++) {
        if ((int) best.size() == top && !(logits[i] > logits[best.back()])) continue;
        auto at = std::upper_bound(best.begin(), best.end(), i, [&](int a, llama_token b) { return logits[a] > logits[b]; });
        best.insert(at, i);
        if ((int) best.size() > top) best.pop_back();
    }
    for (llama_token id : best) out.top.emplace_back(common_token_to_piece(h->vocab, id, true), finite_logprob(logits[id] - lse));
    return out;
}

// A token as OpenAI's logprobs list one: {"token", "logprob", "bytes"}. bytes are the token's own; token is its text,
// which must be UTF-8 where a token may hold part of a character: as llama-server, the bytes of a character the token
// doesn't finish are left out, and a byte that can't start one (the rest of a character an earlier token began) is
// U+FFFD. The text of a reply's tokens can then differ from its content; their bytes, put together, don't, but where
// bytes aren't UTF-8: the content has U+FFFD for those (place_logprobs).
common_json logprob_json(const std::string & piece, float logprob) {
    whole_characters text;
    common_json bytes = common_json::array();
    for (unsigned char c : piece) bytes.push_back((int) c);
    return common_json{{"token", text.take(piece)}, {"logprob", logprob}, {"bytes", bytes}};
}

// Tokens as logprobs.content lists them: each with its top_logprobs.
common_json logprobs_json(std::vector<token_logprob>::const_iterator from, std::vector<token_logprob>::const_iterator to) {
    common_json out = common_json::array();
    for (auto t = from; t != to; ++t) {
        common_json e = logprob_json(t->piece, t->logprob);
        common_json top = common_json::array();
        for (const auto & [piece, lp] : t->top) top.push_back(logprob_json(piece, lp));
        e["top_logprobs"] = top;
        out.push_back(e);
    }
    return out;
}

// The text llama.cpp's chat parser makes of bytes, as common_peg's until parser reads them (common_parse_utf8_codepoint):
// each whole character as it is, and each step that isn't one (a byte that can't start a character, or one's start cut
// short by the byte after it) as U+FFFD. It reads from the start until it has taken end bytes or more; a character the
// bytes end inside of stops it: the parser waits for the rest of it while the reply streams, and leaves it out of the
// reply's last content. Returns how many of the bytes the text took.
size_t parser_text(const std::string & bytes, size_t end, std::string & text) {
    size_t pos = 0;
    while (pos < end) {
        const utf8_parse_result r = common_parse_utf8_codepoint(bytes, pos);
        if (r.status == utf8_parse_result::INCOMPLETE) break;
        if (r.status == utf8_parse_result::SUCCESS) text.append(bytes, pos, r.bytes_consumed);
        else text += "\xEF\xBF\xBD";
        pos += std::max<size_t>(r.bytes_consumed, 1);
    }
    return pos;
}

// Places the pending tokens whose bytes come next in the content, oldest first (chat_logprobs), comparing the text the
// parser makes of their bytes (parser_text), so that one whose bytes aren't UTF-8 (U+FFFD in the content), and those
// after it, still find their place (#688). A token waits until the parser has taken all its bytes, which the bytes after
// it decide, and tokens a character spans are placed together. One the content has begun to differ from, or that has no
// bytes, isn't in it, and is dropped; one the content may still reach (its start is all the content has after the placed
// ones yet) waits for more. Content that ends before the placed tokens (the last parse may trim its end) places no more.
void place_logprobs(chat_logprobs & lp, const std::string & content) {
    size_t i = 0;
    while (i < lp.pending.size() && lp.placed_bytes <= content.size()) {
        if (lp.pending[i].piece.empty()) { i++; continue; }
        std::string bytes;
        for (size_t k = i; k < lp.pending.size(); k++) bytes += lp.pending[k].piece;
        // the tokens from i to j: the fewest whose bytes the parser takes all of, no more, as text
        std::string text;
        size_t j = i, end = 0, used = 0;
        for (; j < lp.pending.size(); j++) {
            end += lp.pending[j].piece.size();
            text.clear();
            used = parser_text(bytes, end, text);
            if (used <= end) break;
        }
        if (j == lp.pending.size() || used < end) break;  // a character not finished yet
        const size_t have = content.size() - lp.placed_bytes;
        if (have < text.size()) {
            if (content.compare(lp.placed_bytes, have, text, 0, have) == 0) break;  // may come yet
        } else if (content.compare(lp.placed_bytes, text.size(), text) == 0) {
            lp.placed_bytes += text.size();
            for (; i <= j; i++) lp.placed.push_back(std::move(lp.pending[i]));
            continue;
        }
        i++;  // the content differs from token i on: it isn't in it
    }
    lp.pending.erase(lp.pending.begin(), lp.pending.begin() + (ptrdiff_t) i);
}

// A text-only prompt's tokens. Template text may carry special tokens; user-supplied text must not be parsed for them.
std::vector<llama_token> chat_tokens(const llama_vocab * vocab, const common_chat_session & session) {
    std::vector<llama_token> prompt;
    bool first = true;
    for (const auto & part : session.prompt().parts) {
        auto t = common_tokenize(vocab, part.text, first, !part.is_input());
        prompt.insert(prompt.end(), t.begin(), t.end());
        first = false;
    }
    return prompt;
}

// Marks a streamed piece of reasoning (with "stream_reasoning": true) apart from the reply's content: a control
// byte, which content that begins with it has CONTENT_MARK before (#687).
const char REASONING_MARK = '\x01';

// Marks a streamed piece of a tool call (with "stream_tool_calls": true): a control byte (see CONTENT_MARK), then
// {"index", "name", "arguments"} for a call's first piece and {"index", "arguments"} for the rest (#392).
const char TOOL_CALL_MARK = '\x02';

// The tool calls parsed so far, beyond those handed on (sent), to emit as TOOL_CALL_MARK pieces; true when emit asks to
// stop. A call goes once its name is whole (its arguments have begun), then its arguments as they grow; a call's
// pieces all come before the next call's first, which hands on the rest of the one before, so that no call's pieces
// come between another's (clients such as LangChain4j refuse that). Arguments that don't extend what was sent, which
// llama.cpp's parser doesn't make (its own server refuses them), wait for a parse that does.
template <class Emit>
bool emit_tool_calls(const std::vector<common_chat_tool_call> & calls, std::vector<common_chat_tool_call> & sent,
                     Emit emit) {
    for (size_t i = sent.empty() ? 0 : sent.size() - 1; i < calls.size(); i++) {
        const common_chat_tool_call & c = calls[i];
        common_json piece = common_json::object();
        piece["index"] = (int64_t) i;
        if (i == sent.size()) {
            if (c.name.empty() || c.arguments.empty()) break;  // its name may not be whole yet
            piece["name"] = c.name;
            piece["arguments"] = c.arguments;
            sent.push_back(c);
        } else {
            std::string & had = sent[i].arguments;
            if (c.arguments.size() <= had.size() || c.arguments.compare(0, had.size(), had) != 0) continue;
            piece["arguments"] = c.arguments.substr(had.size());
            had = c.arguments;
        }
        std::string marked = TOOL_CALL_MARK + piece.dump();
        if (emit(marked) != 0) return true;
    }
    return false;
}

// The bytes of the tool calls parsed so far: when they grow, the tokens since were a tool call's.
size_t call_bytes(const std::vector<common_chat_tool_call> & calls) {
    size_t n = 0;
    for (const auto & c : calls) n += c.name.size() + c.arguments.size() + 1;
    return n;
}

// Marks a streamed piece of logprobs (with "logprobs": true): a control byte (see CONTENT_MARK), then a JSON array of
// the tokens, as logprobs.content lists them, that the content piece after it brings (#667).
const char LOGPROBS_MARK = '\x03';

// Marks a streamed piece of content where pieces are marked (stream_reasoning, stream_tool_calls or logprobs) and the
// content itself begins with one of these marks' bytes, or this one's, which would read as a mark (#687); other
// content pieces go unmarked.
const char CONTENT_MARK = '\x04';

// Takes the message the parser has after a token, with that token's logprobs (lp, which the request asked for): the
// pending tokens are dropped when the reasoning or the tool calls grew, as they were those, and the rest placed in the
// content (place_logprobs).
void track_logprobs(chat_logprobs & lp, const common_chat_msg & m, token_logprob && t) {
    lp.pending.push_back(std::move(t));
    const size_t calls = call_bytes(m.tool_calls);
    if (m.reasoning_content.size() > lp.reasoning_seen || calls > lp.calls_seen) lp.pending.clear();
    lp.reasoning_seen = m.reasoning_content.size();
    lp.calls_seen = calls;
    place_logprobs(lp, m.content);
}

// Feeds a generated token to the session and hands new message content (or "", when there is none: reasoning, a
// tool call) to emit, which returns non-zero to stop; with sent_reasoning, new reasoning too, after REASONING_MARK,
// and with sent_calls, the tool calls' pieces (emit_tool_calls). With lp (a request with logprobs), t is the token's
// logprobs, and the tokens the new content brings go just before it, after LOGPROBS_MARK.
// True when the generation should stop: emit asked to, or the text ends with one of the template's extra stops.
template <class Emit>
bool chat_feed(const llama_vocab * vocab, common_chat_session & session, llama_token tok, std::string & raw,
               std::string & sent_content, std::string * sent_reasoning, std::vector<common_chat_tool_call> * sent_calls,
               chat_logprobs * lp, token_logprob && t, Emit emit) {
    std::string piece = common_token_to_piece(vocab, tok, true);
    raw += piece;
    common_chat_input chunk;
    chunk.append(piece, tok);
    const common_chat_msg & m = reading_reply([&]() -> const common_chat_msg & { return session.feed(chunk); });
    if (lp) {
        track_logprobs(*lp, m, std::move(t));
        if (lp->streamed < lp->placed.size()) {
            std::string marked = LOGPROBS_MARK + logprobs_json(lp->placed.begin() + (ptrdiff_t) lp->streamed, lp->placed.end()).dump();
            lp->streamed = lp->placed.size();
            if (emit(marked) != 0) return true;
        }
    }
    // with stream_reasoning, the reasoning goes too, each piece marked by a leading REASONING_MARK byte
    if (sent_reasoning && m.reasoning_content.size() > sent_reasoning->size()
            && m.reasoning_content.compare(0, sent_reasoning->size(), *sent_reasoning) == 0) {
        std::string delta = REASONING_MARK + m.reasoning_content.substr(sent_reasoning->size());
        *sent_reasoning = m.reasoning_content;
        if (emit(delta) != 0) return true;
    }
    if (m.content.size() > sent_content.size() && m.content.compare(0, sent_content.size(), sent_content) == 0) {
        std::string delta = m.content.substr(sent_content.size());
        sent_content = m.content;
        // where pieces are marked, a piece of content that begins with a mark's byte is marked as content (#687)
        const bool marked = sent_reasoning || sent_calls || lp;
        if (marked && (unsigned char) delta[0] <= (unsigned char) CONTENT_MARK) delta.insert(delta.begin(), CONTENT_MARK);
        if (emit(delta) != 0) return true;
    } else if (emit(std::string()) != 0) {
        return true;
    }
    if (sent_calls && emit_tool_calls(m.tool_calls, *sent_calls, emit)) return true;
    for (const auto & s : session.additional_stops())
        if (!s.empty() && raw.size() >= s.size() && raw.compare(raw.size() - s.size(), s.size(), s) == 0) return true;
    return false;
}

// The response JSON: the parsed message (content, reasoning, tool calls), why it ended, and the token counts: of the
// prompt's, `cached` were kept from the request before (#1043); and with them llama-server's "timings" (#1086): `read`
// of the prompt's tokens were read after those kept (fewer than the rest for a read stopped part-way), or all of them
// for a prompt with media, which keeps none.
// With lp (a request with logprobs), "logprobs": the content's tokens, as logprobs.content lists them; the content the
// parser gives only at the end places the tokens still pending, and what it hasn't placed then never was content.
std::string chat_response(common_chat_session & session, std::string finish, int n_prompt, int cached, int read,
                          int generated, chat_logprobs * lp, const request_times & times) {
    common_chat_msg msg = reading_reply([&] { return session.finish(); });
    if (lp) place_logprobs(*lp, msg.content);
    msg.role = "assistant";
    for (size_t i = 0; i < msg.tool_calls.size(); i++)
        if (msg.tool_calls[i].id.empty()) msg.tool_calls[i].id = "call_" + std::to_string(i);
    if (!msg.tool_calls.empty() && finish == "stop") finish = "tool_calls";
    common_json res = common_json::object();
    res["message"] = msg.to_json_oaicompat();
    res["finish_reason"] = finish;
    common_json usage = common_json::object();
    usage["prompt_tokens"] = (int64_t) n_prompt;
    usage["completion_tokens"] = (int64_t) generated;
    usage["prompt_tokens_details"] = common_json{{"cached_tokens", (int64_t) cached}};  // as OpenAI counts them
    res["usage"] = usage;
    res["timings"] = chat_timings(times, cached, read, generated);
    if (lp) res["logprobs"] = logprobs_json(lp->placed.begin(), lp->placed.end());
    return res.dump();
}

// fornax_llama_chat_json, with the images and audio that {"type": "image" | "audio", "index": i} parts refer to.
int chat_json_impl(fornax_llama * h, const char * request_json, const std::vector<mtmd_bitmap *> & images,
                   const std::vector<mtmd_bitmap *> & audio, fornax_llama_token_cb cb, void * user,
                   char ** out_response_json, uint64_t caller) {
    *out_response_json = nullptr;
    if (int rc = require_generative(h); rc != 0) return rc;
    chat_sampler_ptr smpl;
    return on_handle(h, "chat", [&]() -> int {
        common_json req = common_json::parse(request_json);
        request_media media;
        if (req.contains("messages")) take_media(h, req.at("messages"), images, audio, media);
        const bool with_media = !media.all.empty();

        common_chat_session session(h->tmpls.get(), h->vocab, chat_inputs(req));

        std::vector<llama_token> prompt;
        mtmd::input_chunks_ptr chunks;
        int n_prompt = 0;
        const int n_ctx = (int) llama_n_ctx(h->ctx);
        if (with_media) {
            if (int rc = tokenize_chat(h, session.prompt(), media.all, chunks); rc != 0) return rc;
            n_prompt = (int) mtmd_helper_get_n_tokens(chunks.get());
        } else {
            prompt = chat_tokens(h->vocab, session);
            n_prompt = (int) prompt.size();
            if (n_prompt == 0) return fail("the chat template made an empty prompt", 2);  // nothing to sample from
        }
        if (n_prompt >= n_ctx)
            return fail("prompt (" + std::to_string(n_prompt) + " tokens) exceeds context " + std::to_string(n_ctx), 2);

        common_params_sampling sp = chat_sampling(req, session, h->vocab);
        chat_logprobs logprobs;
        logprobs.top = chat_logprobs_top(req);
        chat_logprobs * lp = logprobs.top >= 0 ? &logprobs : nullptr;
        smpl.reset(common_sampler_init(h->model, sp));
        if (!smpl) return fail("failed to initialise the sampler (bad grammar?)", 6);

        const int max_tokens = request_int(req, "max_tokens", -1);
        std::string finish = "stop", raw, sent_content, sent_reasoning;
        std::string * reasoning = req.value("stream_reasoning", false) ? &sent_reasoning : nullptr;
        std::vector<common_chat_tool_call> sent_calls;
        auto * calls = req.value("stream_tool_calls", false) ? &sent_calls : nullptr;
        int pos = 0, generated = 0, cells = 0;  // cells: of the context used (more than pos after an M-RoPE image)
        std::vector<llama_token> cur;  // the prompt's tokens to decode: none when it went in with its media
        int cached = 0;                // its first tokens, kept from the chat before
        int read = n_prompt;           // of the rest, those read: fewer for a read stopped part-way
        request_times times;
        times.started();               // its prompt's read begins: its media's, or what isn't kept of its tokens
        if (with_media) {
            if (int rc = eval_chunks(h, chunks.get(), &pos, &cells); rc != 0) return rc;
        } else {
            cached = keep_start(h, 0, prompt, kept_tokens(h, 0, prompt, caller), caller);
            cur.assign(prompt.begin() + cached, prompt.end());
            pos = cells = cached;
            read = n_prompt - cached;
        }
        bool prompt_in = with_media;
        while (true) {
            if (max_tokens > 0 && generated >= max_tokens) { finish = "length"; break; }
            if (!cur.empty()) {
                if (cells + (int) cur.size() > n_ctx) { finish = "length"; break; }
                int done = 0;
                int r = decode(h, cur.data(), (int) cur.size(), pos, cb, user, &done);
                if (r == DECODE_STOPPED) {
                    // stopped while it read the prompt: the ubatches read are a whole read's, for the next to keep
                    if (!prompt_in) {
                        keep_prompt(h, 0, prompt, (size_t) (cached + done));
                        read = done;
                    }
                    break;
                }
                if (r != 0) return fail("llama_process failed: " + std::to_string(r), 3);
                pos += (int) cur.size();
                cells += (int) cur.size();
                if (!prompt_in) keep_prompt(h, 0, prompt, prompt.size());
                prompt_in = true;
            }
            synchronize(h);
            llama_token tok = common_sampler_sample(smpl.get(), h->ctx, -1);
            common_sampler_accept(smpl.get(), tok, true);
            const bool eog = llama_vocab_is_eog(h->vocab, tok);
            times.sampled(!eog);
            if (eog) break;
            generated++;
            // an empty piece (no new content: reasoning, a tool call) still lets the caller stop
            token_logprob t = lp ? token_logprobs(h, -1, tok, lp->top) : token_logprob();
            if (chat_feed(h->vocab, session, tok, raw, sent_content, reasoning, calls, lp, std::move(t),
                          [&](const std::string & p) { return cb ? cb(p.data(), p.size(), user) : 0; })) break;
            cur.assign(1, tok);
        }

        *out_response_json = dup(chat_response(session, finish, n_prompt, cached, read, generated, lp, times));
        return 0;
    });
}

// ---- decide (#769): each label's probability as the answer to a chat prompt, scored rather than sampled ----

// The most of each a decide request takes, checked before anything is computed: labels and their tokens bound the
// decodes a request costs (one per label), and requests the batch.
const int DECIDE_MAX_LABELS = 64, DECIDE_MAX_LABEL_TOKENS = 64, DECIDE_MAX_REQUESTS = 256;

// The logits at the output idx (-1: the last), and their log_sum_exp.
std::pair<const float *, double> scored_logits(fornax_llama * h, int idx) {
    const float * logits = llama_get_logits_ith(h->ctx, idx);
    const int n_vocab = llama_vocab_n_tokens(h->vocab);
    if (!logits || n_vocab <= 0) throw std::runtime_error("the model left no logits to score");
    return {logits, log_sum_exp(logits, n_vocab)};
}

// Every token's log-probability at the output idx (-1: the last), as token_logprobs takes them: the model's own softmax.
std::vector<double> log_softmax(fornax_llama * h, int idx) {
    const auto [logits, lse] = scored_logits(h, idx);
    std::vector<double> out(llama_vocab_n_tokens(h->vocab));
    for (size_t i = 0; i < out.size(); i++) out[i] = (double) logits[i] - lse;
    return out;
}

// tok's log-probability at the output idx: one entry of log_softmax, without the vocabulary-sized copy.
double token_logprob_at(fornax_llama * h, int idx, llama_token tok) {
    const auto [logits, lse] = scored_logits(h, idx);
    return (double) logits[tok] - lse;
}

// Decodes toks at positions pos.. in one batch with logits for every one of them (a label: at most
// DECIDE_MAX_LABEL_TOKENS, which fits a batch).
int decode_all(fornax_llama * h, const std::vector<llama_token> & toks, int pos) {
    llama_batch_ext_clear(h->batch);
    for (size_t i = 0; i < toks.size(); i++) {
        int idx = llama_batch_ext_add_token(h->batch, 0, toks[i]);
        if (idx < 0) return idx;
        llama_pos p = pos + (int) i;
        llama_batch_ext_set_pos(h->batch, idx, &p);
        llama_batch_ext_set_output_logits(h->batch, idx, true);
    }
    return process(h);
}

// The token a turn ends with, which follows a whole answer: end-of-turn, else end-of-sequence; LLAMA_TOKEN_NULL for a
// vocab with neither, whose labels are then scored without it.
llama_token turn_end(const llama_vocab * vocab) {
    llama_token t = llama_vocab_eot(vocab);
    return t != LLAMA_TOKEN_NULL ? t : llama_vocab_eos(vocab);
}

// A decide request's labels, each tokenized as the model would write it after the template's generation prompt: alone,
// with no BOS and no special tokens parsed (a label is the caller's text).
std::vector<std::vector<llama_token>> decide_labels(const llama_vocab * vocab, const common_json & labels) {
    if (!labels.is_array() || labels.size() < 2 || labels.size() > (size_t) DECIDE_MAX_LABELS)
        throw std::invalid_argument("labels must be 2 to " + std::to_string(DECIDE_MAX_LABELS) + " strings");
    std::vector<std::vector<llama_token>> out;
    std::set<std::string> seen;
    for (const auto & l : labels) {
        if (!l.is_string() || l.get<std::string>().empty()) throw std::invalid_argument("a label must be a non-empty string");
        const std::string text = l.get<std::string>();
        if (!seen.insert(text).second) throw std::invalid_argument("label \"" + text + "\" is given twice");
        auto t = common_tokenize(vocab, text, false, false);
        if (t.empty()) throw std::invalid_argument("label \"" + text + "\" makes no tokens");
        if (t.size() > (size_t) DECIDE_MAX_LABEL_TOKENS)
            throw std::invalid_argument("label \"" + text + "\" has " + std::to_string(t.size()) + " tokens, more than "
                                        + std::to_string(DECIDE_MAX_LABEL_TOKENS));
        out.push_back(std::move(t));
    }
    return out;
}

// Where a request's shared part ends, in its prompt's tokens: the tokens its first `shared` messages render to, with an
// empty user turn after them, have in common with the whole prompt (a template's render of the shared messages alone
// may close them differently, so the common part, not the render's length). Decided by the request alone, so that its
// prompt is evaluated in the same two pieces whatever comes before it in a batch: a GPU computes a piece of other length
// with other kernels, whose results differ in the last bits, which a reused prefix would otherwise show.
size_t shared_tokens(fornax_llama * h, const common_json & r, size_t shared, const std::vector<llama_token> & prompt) {
    const common_json & messages = r.at("messages");
    if (shared == 0 || !messages.is_array() || shared >= messages.size()) return 0;
    common_json head = r;
    common_json first = common_json::array();
    for (size_t i = 0; i < shared; i++) first.push_back(messages.at(i));
    first.push_back(common_json{{"role", "user"}, {"content", ""}});
    head["messages"] = first;
    std::vector<llama_token> t;
    // a template may refuse the shared messages with an empty user turn after them (roles that must alternate, where
    // the shared ones end with the user's): the whole prompt in one piece then, as with nothing shared
    try { t = chat_tokens(h->vocab, common_chat_session(h->tmpls.get(), h->vocab, chat_inputs(head))); }
    catch (const std::exception &) { return 0; }
    size_t n = 0;
    while (n < t.size() && n < prompt.size() && t[n] == prompt[n]) n++;
    return std::min(n, prompt.size() - 1);   // the last token is always decoded: its logits are the scores
}

// fornax_llama_decide_json: each request's prompt evaluated in two pieces, its shared part ("shared_messages") and the
// rest, the shared part kept from the request before where it is the same (a batch against one instruction reuses it);
// then each label decoded after it and taken off again. A memory that can't take tokens off its end (a recurrent
// model's) has the prompt evaluated again instead.
int decide_impl(fornax_llama * h, const char * request_json, const std::vector<mtmd_bitmap *> & images,
                fornax_llama_token_cb cb, void * user, char ** out_response_json) {
    common_json req = common_json::parse(request_json);
    std::vector<std::vector<llama_token>> labels;
    try { labels = decide_labels(h->vocab, req.contains("labels") ? req.at("labels") : common_json()); }
    catch (const std::invalid_argument & e) { return fail(e.what(), 2); }
    if (!req.contains("requests") || !req.at("requests").is_array() || req.at("requests").empty()
        || req.at("requests").size() > (size_t) DECIDE_MAX_REQUESTS)
        return fail("requests must be 1 to " + std::to_string(DECIDE_MAX_REQUESTS) + " chat requests", 2);
    const llama_token end = turn_end(h->vocab);
    const int n_ctx = (int) llama_n_ctx(h->ctx);
    int64_t shared = 0;
    if (req.contains("shared_messages")) {
        const common_json & n = req.at("shared_messages");
        if (!n.is_number_integer() || n.get<int64_t>() < 0) return fail("shared_messages must be a whole number, 0 or more", 2);
        shared = n.get<int64_t>();
    }
    size_t longest = 0;
    for (const auto & l : labels) longest = std::max(longest, l.size());
    llama_memory_t mem = llama_get_memory(h->ctx);
    forget_prompts(h);  // its pieces and labels aren't a chat's whole read
    llama_memory_clear(mem, true);
    // The shared piece the memory holds first, evaluated as a piece of its own (empty: nothing to reuse, as after
    // media or a request with nothing shared).
    std::vector<llama_token> held;
    common_json decisions = common_json::array();
    int64_t prompt_tokens = 0, label_tokens = 0;

    for (auto & r : req.at("requests")) {
        if (!r.is_object() || !r.contains("messages") || !r.at("messages").is_array() || r.at("messages").empty())
            return fail("each request must be a chat request with messages", 2);
        request_media media;
        try { take_media(h, r.at("messages"), images, {}, media); }
        catch (const std::invalid_argument & e) { return fail(e.what(), 2); }
        r["enable_thinking"] = false;  // the label is the answer: no thinking before it
        r["thinks"] = false;
        common_chat_session session(h->tmpls.get(), h->vocab, chat_inputs(r));
        int pos = 0, cells = 0;
        std::vector<llama_token> prompt;
        mtmd::input_chunks_ptr chunks;
        size_t split = 0;  // the prompt's shared part: evaluated apart, and kept when the next request shares it
        // Evaluates this request's prompt, its shared part kept when the memory holds it already, and leaves its last
        // token's logits.
        auto evaluate = [&](bool reuse) -> int {
            if (!media.all.empty()) {
                held.clear();
                return eval_chunks(h, chunks.get(), &pos, &cells);
            }
            // A sliding-window cache reuses the cells of positions its window has passed, so the prefix kept must
            // still hold those the rest's first token attends to (positions after split - n_swa). Asked before the
            // rest is taken off: after a request that ran past the window, its cache holds nothing before split, and
            // taking the rest off empties it, which reads as no first position (-1) rather than a missing prefix.
            const int n_swa = llama_model_n_swa(h->model);
            const llama_pos first = llama_memory_seq_pos_min(mem, 0);
            // The kept part must have been evaluated as this request's own first piece: the same tokens, split at the
            // same place (an input that starts with a newline may merge it into the template's, ending the shared part
            // a token earlier), or it would hold another piece length's sums. A recurrent or hybrid memory is never
            // kept: it holds its last position only, so first is past 0.
            bool kept = reuse && split > 0 && held.size() == split && std::equal(held.begin(), held.end(), prompt.begin())
                        && first >= 0 && first <= (n_swa > 0 ? std::max(0, (int) split - n_swa + 1) : 0)
                        && llama_memory_seq_rm(mem, 0, (llama_pos) split, -1);
            held.clear();
            if (!kept) {
                llama_memory_clear(mem, true);
                if (split > 0) {
                    int d = decode(h, prompt.data(), (int) split, 0, cb, user);
                    if (d == DECODE_STOPPED) return fail("cancelled", 13);
                    if (d != 0) return fail("llama_process failed: " + std::to_string(d), 3);
                }
            }
            int d = decode(h, prompt.data() + split, (int) (prompt.size() - split), (int) split, cb, user);
            if (d == DECODE_STOPPED) return fail("cancelled", 13);
            if (d != 0) return fail("llama_process failed: " + std::to_string(d), 3);
            held.assign(prompt.begin(), prompt.begin() + (ptrdiff_t) split);
            pos = cells = (int) prompt.size();
            return 0;
        };
        if (!media.all.empty()) {
            if (int rc = tokenize_chat(h, session.prompt(), media.all, chunks); rc != 0) return rc;
            cells = (int) mtmd_helper_get_n_tokens(chunks.get());
        } else {
            prompt = chat_tokens(h->vocab, session);
            if (prompt.empty()) return fail("the chat template made an empty prompt", 2);
            cells = (int) prompt.size();
            split = shared_tokens(h, r, (size_t) shared, prompt);
        }
        if (cells + (int) longest > n_ctx)
            return fail("prompt (" + std::to_string(cells) + " tokens) and the longest label (" + std::to_string(longest)
                        + ") exceed context " + std::to_string(n_ctx), 2);
        if (int rc = evaluate(true); rc != 0) return rc;
        prompt_tokens += cells;
        synchronize(h);
        const std::vector<double> first = log_softmax(h, -1);

        common_json scores = common_json::array();
        for (size_t li = 0; li < labels.size(); li++) {
            if (cb && cb("", 0, user) != 0) return fail("cancelled", 13);
            const auto & toks = labels[li];
            double lp = first[toks[0]];
            const bool more = toks.size() > 1 || end != LLAMA_TOKEN_NULL;
            if (more) {
                if (int d = decode_all(h, toks, pos); d != 0) return fail("llama_process failed: " + std::to_string(d), 3);
                synchronize(h);
                label_tokens += (int64_t) toks.size();
                for (size_t i = 1; i < toks.size(); i++) lp += token_logprob_at(h, (int) i - 1, toks[i]);
                if (end != LLAMA_TOKEN_NULL) lp += token_logprob_at(h, (int) toks.size() - 1, end);
                // the label off again: the prompt is as it was for the next one
                if (!llama_memory_seq_rm(mem, 0, (llama_pos) pos, -1)) {
                    if (int rc = evaluate(false); rc != 0) return rc;
                    synchronize(h);
                }
            }
            scores.push_back(common_json{{"logprob", std::isfinite(lp) ? lp : -1e300}});
        }
        decisions.push_back(common_json{{"labels", scores}, {"prompt_tokens", cells}});
    }
    common_json res{{"decisions", decisions},
                    {"usage", {{"prompt_tokens", prompt_tokens}, {"label_tokens", label_tokens}}},
                    {"ends_with_turn_end", end != LLAMA_TOKEN_NULL}};
    *out_response_json = dup(res.dump());
    return 0;
}

// Whether load_model or fornax_llama_devices has started llama.cpp's backends: nothing before them reaches ggml's device
// registry, which is where a GPU backend starts (fornax_llama_backend_started). Reading a header (kv_bytes, chat_traits)
// never sets it.
std::atomic<bool> g_backend_started{false};

// llama.cpp's and mtmd's log: quiet by default (only errors), all of it with FORNAX_VERBOSE; made printable either way.
void log_line(ggml_log_level level, const char * text, void *) {
    fornax_load::note(level >= GGML_LOG_LEVEL_ERROR, text);   // why a load fails (fornax_llama_load.h)
    if (level >= GGML_LOG_LEVEL_ERROR || fornax_log::verbose()) fornax_log::print(text);
}

// Process-wide setup, once: the log, then llama.cpp's backends, which starts ggml's device registry (a GPU's runtime).
// Once whichever thread comes first, a load or a listing of the devices (a server's /health, beside a load).
void start_backends() {
    static std::once_flag once;
    std::call_once(once, [] {
        llama_log_set(log_line, nullptr);
        llama_backend_init();
        g_backend_started = true;
    });
}

// Where this thread's next load reports how far it has got (fornax_llama_set_load_progress), or null.
thread_local float * t_load_progress = nullptr;

// Process-wide setup (once), then the model's weights. The caller creates the context. A model whose vocabulary would
// end the process (fornax_llama_vocab.h) is refused: before llama.cpp loads it, when its header says so, or after.
fornax_llama * load_model(const char * model_path, int n_gpu_layers) {
    float * progress = t_load_progress;
    t_load_progress = nullptr;   // for this load only: a pointer left behind would outlive its float
    start_backends();
    if (std::string why = fornax_vocab::header_refusal(model_path); !why.empty()) { g_err = why; return nullptr; }
    auto * h = new fornax_llama();
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = n_gpu_layers < 0 ? 999 : n_gpu_layers;
    if (progress) {
        // the fraction for whoever asked (a model listing); no loading dots either way
        mp.progress_callback = [](float f, void * p) { *static_cast<volatile float *>(p) = f; return true; };
        mp.progress_callback_user_data = progress;
    } else if (!getenv("FORNAX_VERBOSE")) {
        mp.progress_callback = [](float, void *) { return true; };  // no loading dots
    }
    fornax_load::scope noting;   // llama.cpp's reason, for a model it can't load (fornax_llama_load.h)
    h->model = llama_model_load_from_file(model_path, mp);
    if (!h->model) { g_err = fornax_load::refusal(noting.errors(), model_path); delete h; return nullptr; }
    h->vocab = llama_model_get_vocab(h->model);
    if (std::string why = fornax_vocab::loaded_refusal(h->vocab, model_path); !why.empty()) {
        g_err = why;
        llama_model_free(h->model);
        delete h;
        return nullptr;
    }
    return h;
}

// The context a pooled handle starts with (or its largest, if smaller): enough for a query or a few short texts.
constexpr int POOLED_START = 512;

// A pooled handle's context of n tokens: as llama-embedding's, one unified KV cache over as many sequences as llama.cpp
// allows, and the whole batch in one ubatch (pooling needs every token of a sequence at once), so one input can be up
// to n tokens.
//
// In whole steps of 256: llama.cpp rounds the context itself up to one, and reserves its graph for a batch rounded up to a
// multiple of n_seq_max (256 here), so a batch that isn't one leaves mean pooling two sizes that don't match, which
// aborts. pooled_max is still what an input may be.
llama_context * pooled_context(fornax_llama * h, uint32_t n) {
    n = (n + 255) / 256 * 256;
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx        = n;
    cp.embeddings   = true;
    cp.pooling_type = LLAMA_POOLING_TYPE_UNSPECIFIED;  // the model's own (GGUF <arch>.pooling_type)
    cp.kv_unified   = true;
    cp.n_batch = cp.n_ubatch = cp.n_ctx;
    // no more sequences than outputs: llama.cpp sizes its output buffer for n_seq_max and asserts it fits n_batch
    cp.n_seq_max    = std::min((uint32_t) llama_max_parallel_sequences(), cp.n_batch);
    // Only the CPU backend asks it, between graph nodes; a GPU backend's batch runs to its end.
    cp.abort_callback      = [](void * u) { return static_cast<fornax_llama *>(u)->cancelled.load(std::memory_order_relaxed); };
    cp.abort_callback_data = h;
    return llama_init_from_model(h->model, cp);
}

// An input's token count checked against what a pooled handle takes: some tokens, and no more than its largest context.
int check_pooled_input(fornax_llama * h, size_t i, size_t n_tokens) {
    if (n_tokens == 0) return fail("input " + std::to_string(i) + " has no tokens", 15);
    if (n_tokens > (size_t) h->pooled_max)
        return fail("input " + std::to_string(i) + " has " + std::to_string(n_tokens) +
                    " tokens, more than the context of " + std::to_string(h->pooled_max) + " (raise the context size or split it)", 2);
    return 0;
}

// Runs inputs through a pooled (embeddings or rerank) context, each as its own sequence, packing as many into one
// batch as fit (n_batch tokens, n_seq_max sequences), as llama-embedding does. sizes[i] is input i's token count, and
// tokens(i) gives its tokens when its batch is filled, so a caller can make each input's tokens then rather than hold
// all of them at once (fornax_llama_rerank's pairs). Calls out(i, pooled) for input i, with the n_embd_out floats (or
// n_cls_out scores) llama.cpp pooled for it. Between batches, an empty piece to cb lets the caller stop.
int run_pooled(fornax_llama * h, const std::vector<size_t> & sizes,
               const std::function<const std::vector<llama_token> &(size_t)> & tokens,
               const std::function<void(int, const float *)> & out, fornax_llama_token_cb cb, void * user) {
    // Grow the context to fit the call: its longest input, and as much of the whole call as the largest context
    // holds, so a call of many short texts still goes through in few batches. Rebuilding a context (not the weights)
    // takes well under 0.1 s (#109); it never shrinks, as the model has shown it gets inputs this size. The inputs are
    // checked first, so one that can't fit fails without growing the context for nothing.
    size_t longest = 0, total = 0;
    for (size_t i = 0; i < sizes.size(); i++) {
        if (int rc = check_pooled_input(h, i, sizes[i]); rc != 0) return rc;
        longest = std::max(longest, sizes[i]);
        total += sizes[i];
    }
    const size_t want = std::max(longest, std::min(total, (size_t) h->pooled_max));
    if (want > llama_n_batch(h->ctx)) {  // want is at most pooled_max, so n stays under 2^32
        uint32_t n = llama_n_batch(h->ctx);
        while (n < want) n *= 2;
        n = std::min(n, (uint32_t) h->pooled_max);
        llama_context * bigger = pooled_context(h, n);
        if (!bigger) return fail("failed to grow the context to " + std::to_string(n) + " tokens", 5);
        llama_batch_ext_free(h->batch);
        h->batch = nullptr;
        llama_free(h->ctx);
        h->ctx = bigger;
        h->batch = llama_batch_ext_init(h->ctx);
    }
    const size_t n_batch = llama_n_batch(h->ctx);
    const size_t n_seq_max = llama_n_seq_max(h->ctx);
    size_t next = 0;
    while (next < sizes.size()) {
        const size_t first = next;
        size_t n_tokens = 0;
        llama_batch_ext_clear(h->batch);
        while (next < sizes.size() && next - first < n_seq_max && n_tokens + sizes[next] <= n_batch) {
            const llama_seq_id seq = (llama_seq_id) (next - first);
            const auto & toks = tokens(next);
            if (toks.size() != sizes[next]) return fail("input " + std::to_string(next) + " changed its token count", 16);
            for (size_t j = 0; j < toks.size(); j++) {
                int idx = llama_batch_ext_add_token(h->batch, seq, toks[j]);
                if (idx < 0) return fail("llama_batch_ext_add_token failed: " + std::to_string(idx), 3);
                llama_pos p = (llama_pos) j;
                llama_batch_ext_set_pos(h->batch, idx, &p);
                llama_batch_ext_set_output_embd(h->batch, idx, true);
            }
            n_tokens += toks.size();
            next++;
        }
        llama_memory_clear(llama_get_memory(h->ctx), true);  // each batch stands alone
        if (int r = process(h); r != 0)
            return h->cancelled.load() ? fail("cancelled", 13) : fail("llama_process failed: " + std::to_string(r), 3);
        synchronize(h);
        for (size_t i = first; i < next; i++) {
            const float * v = llama_get_embeddings_seq(h->ctx, (llama_seq_id) (i - first));
            if (!v) return fail("no pooled output for input " + std::to_string(i), 16);
            out((int) i, v);
        }
        if (h->cancelled.load() || (cb && cb("", 0, user) != 0)) return fail("cancelled", 13);
    }
    return 0;
}

// The (query, document) pairs fornax_llama_rerank scores, each tokenized as llama-server's /rerank tokenizes it
// (format_prompt_rerank): the GGUF's "rerank" template with {query} and {document} filled in, tokenized whole with
// special tokens parsed; with no template, [BOS] query [EOS] [SEP] doc [EOS] by what the vocab adds.
//
// The query is tokenized once, not once a document: head holds the tokens every pair starts with (the query's among
// them), and a pair is head followed by its document's part, made only when it is needed. So a long query with many
// documents costs its own tokens once, plus one document's at a time, and a query too long for the context is refused
// before any document but the first (which checks the cut, below) is tokenized.
//
// With a template, a pair's tokens are head ++ tokens(rest) only where the template text is cut at a point the
// tokenizer never merges across. A byte-level BPE vocab (Qwen3-Reranker's) splits its text into pieces by a pattern
// that looks no further than the next character, so a cut before a character of the template that isn't whitespace
// (just after one of its newlines, say) depends only on the text up to there, which is the template and the query,
// the same for every document. Each cut tried is checked on this query, with an empty document and the first one,
// against the pair tokenized whole; where none holds (another vocab, a template of another shape), each pair is
// tokenized whole, as before: the same tokens either way.
struct rerank_pairs {
    enum kind { PLAIN, SPLIT, WHOLE };
    kind how = WHOLE;
    const llama_vocab * vocab = nullptr;
    std::string tmpl;                  // WHOLE: the template, filled in for each pair
    const char * query = nullptr;      // WHOLE
    std::vector<llama_token> head;     // PLAIN, SPLIT: the tokens every pair starts with
    std::string rest_pre, rest_post;   // SPLIT: the template's text from the cut to {document}, and after it
    llama_token eos = LLAMA_TOKEN_NULL;  // PLAIN: the token after the query and after the document
    bool add_eos = false;                // PLAIN: whether the vocab adds it
    std::vector<llama_token> doc_part;   // the last document's part (or WHOLE: its pair)

    rerank_pairs(const llama_vocab * v, const char * tmpl_or_null, const char * q, const char * first_doc) : vocab(v), query(q) {
        if (!tmpl_or_null) {
            how = PLAIN;
            llama_token e = llama_vocab_eos(vocab);
            if (e == LLAMA_TOKEN_NULL) e = llama_vocab_sep(vocab);
            if (llama_vocab_get_add_bos(vocab)) head.push_back(llama_vocab_bos(vocab));
            auto qt = common_tokenize(vocab, q, false, false);
            head.insert(head.end(), qt.begin(), qt.end());
            eos = e;
            add_eos = llama_vocab_get_add_eos(vocab);
            if (add_eos) head.push_back(eos);
            if (llama_vocab_get_add_sep(vocab)) head.push_back(llama_vocab_sep(vocab));
            return;
        }
        tmpl = tmpl_or_null;
        if (llama_vocab_type(vocab) != LLAMA_VOCAB_TYPE_BPE) return;
        // Where the placeholders are, found as fill() finds them; a cut needs one of each, the query first.
        std::vector<size_t> qs, ds;
        for (size_t p = 0; p < tmpl.size();) {
            if (tmpl.compare(p, 7, "{query}") == 0) { qs.push_back(p); p += 7; }
            else if (tmpl.compare(p, 10, "{document}") == 0) { ds.push_back(p); p += 10; }
            else p++;
        }
        if (qs.size() != 1 || ds.size() != 1 || qs[0] > ds[0]) return;
        const std::string before = tmpl.substr(0, qs[0]), mid = tmpl.substr(qs[0] + 7, ds[0] - qs[0] - 7),
                          after = tmpl.substr(ds[0] + 10);
        const std::string upto = before + q;
        std::vector<size_t> cuts;  // just after each newline of mid, then its start; each before a non-space
        for (size_t k = 1; k < mid.size(); k++) if (mid[k - 1] == '\n') cuts.push_back(k);
        cuts.push_back(0);
        int tried = 0;
        for (size_t k : cuts) {
            if (k >= mid.size() || isspace((unsigned char) mid[k])) continue;
            if (++tried > 4) break;
            auto h0 = common_tokenize(vocab, upto + mid.substr(0, k), false, true);
            bool holds = true;
            for (const char * probe : {"", first_doc}) {
                if (!probe) continue;
                auto whole = common_tokenize(vocab, upto + mid + probe + after, false, true);
                auto rest = common_tokenize(vocab, mid.substr(k) + probe + after, false, true);
                if (whole.size() != h0.size() + rest.size() || !std::equal(h0.begin(), h0.end(), whole.begin()) ||
                    !std::equal(rest.begin(), rest.end(), whole.begin() + h0.size())) { holds = false; break; }
            }
            if (!holds) continue;
            how = SPLIT;
            head = std::move(h0);
            rest_pre = mid.substr(k);
            rest_post = after;
            return;
        }
    }

    // The template with {query} and {document} filled in, as llama-server fills it.
    std::string fill(const char * doc) const {
        std::string prompt;
        for (size_t p = 0; p < tmpl.size();) {
            if (tmpl.compare(p, 7, "{query}") == 0) { prompt += query; p += 7; }
            else if (tmpl.compare(p, 10, "{document}") == 0) { prompt += doc; p += 10; }
            else prompt += tmpl[p++];
        }
        return prompt;
    }

    // The tokens every pair has at least (the query's side), to check before any document: 0 when each pair is
    // tokenized whole, and there is no such part.
    size_t least() const { return how == WHOLE ? 0 : head.size() + (how == PLAIN && add_eos ? 1 : 0); }

    // Tokenizes doc's part of its pair into doc_part; the pair's token count.
    size_t count(const char * doc) {
        switch (how) {
            case PLAIN:
                doc_part = common_tokenize(vocab, doc, false, false);
                if (add_eos) doc_part.push_back(eos);
                return head.size() + doc_part.size();
            case SPLIT:
                doc_part = common_tokenize(vocab, rest_pre + doc + rest_post, false, true);
                return head.size() + doc_part.size();
            case WHOLE:
            default:
                doc_part = common_tokenize(vocab, fill(doc), false, true);
                return doc_part.size();
        }
    }

    // The pair's tokens, in pair (head and doc's part, made now).
    const std::vector<llama_token> & tokens(const char * doc, std::vector<llama_token> & pair) {
        count(doc);
        if (how == WHOLE) return doc_part;
        pair.assign(head.begin(), head.end());
        pair.insert(pair.end(), doc_part.begin(), doc_part.end());
        return pair;
    }
};


// ---- continuous batching ----

// Frees a slot's sampler, ready for the next request, and its cells in the context; with keep, a chat's prompt stays in
// them, for the slot's next chat to keep its start (#1043).
void release_slot(fornax_llama * h, int seq, bool keep = false) {
    fornax_llama_slot & s = h->slots[seq];
    if (keep && s.session) {
        keep_prompt(h, seq, s.prompt, s.alone);
    } else {
        h->kept[seq].clear();
        llama_memory_seq_rm(llama_get_memory(h->ctx), seq, -1, -1);
    }
    s = fornax_llama_slot();
}

// Ends a slot's request with its response (a chat response, or for a raw prompt {"text", "finish_reason", "usage",
// "timings"}): its prompt's tokens read are those fed, fewer than its prompt's rest for one ended part-way through.
void finish_slot(fornax_llama * h, int seq, const std::string & finish, fornax_llama_done_cb done, void * user) {
    fornax_llama_slot & s = h->slots[seq];
    std::string res;
    int rc = 0;
    try {
        if (s.session) {
            res = chat_response(*s.session, finish, (int) s.prompt.size(), s.cached, (int) s.fed - s.cached,
                                s.generated, s.logprobs.top >= 0 ? &s.logprobs : nullptr, s.times);
        } else {
            common_json r = common_json::object();
            r["text"] = s.text;
            r["finish_reason"] = finish;
            r["usage"] = {{"prompt_tokens", (int64_t) s.prompt.size()}, {"completion_tokens", (int64_t) s.generated}};
            r["timings"] = chat_timings(s.times, s.cached, (int) s.fed - s.cached, s.generated);
            res = r.dump();
        }
    } catch (const std::exception & e) {
        rc = fail(std::string("chat: ") + e.what(), chat_failure(e));
        res = g_err;
    }
    release_slot(h, seq, true);
    if (done) done(seq, rc, res.c_str(), user);
}

void fail_slot(fornax_llama * h, int seq, int rc, fornax_llama_done_cb done, void * user) {
    std::string e = g_err;
    release_slot(h, seq);
    if (done) done(seq, rc, e.c_str(), user);
}

// A free slot for a new request, or minus the error code (with the error set): for a chat (its slot given), the one that
// keeps the most of its prompt from its caller's last chat there (another caller's start counts as none, #1130); else,
// and between equals, the one that keeps least, so that another prompt's start stays for its next chat (#1043).
int free_slot(fornax_llama * h, const fornax_llama_slot * chat = nullptr) {
    if (h->slots.empty()) return -fail("this model wasn't loaded with slots (fornax_llama_create_batched)", 16);
    int best = -1, best_kept = 0;
    for (size_t i = 0; i < h->slots.size(); i++) {
        if (h->slots[i].busy) continue;
        const int k = chat && chat->session ? kept_tokens(h, (int) i, chat->prompt, chat->caller) : 0;
        if (best < 0 || k > best_kept || (k == best_kept && h->kept[i].size() < h->kept[best].size())) {
            best = (int) i;
            best_kept = k;
        }
    }
    return best >= 0 ? best : -fail("every slot is busy", 15);
}

// Takes a tokenized request into slot seq, or fails (and frees it) when the prompt doesn't fit a slot's context. A
// chat keeps the start of its prompt the slot's last one shared (#1043); a raw prompt starts on an empty one.
int start_slot(fornax_llama * h, int seq, fornax_llama_slot && s) {
    const int n_ctx_seq = (int) llama_n_ctx_seq(h->ctx);
    if ((int) s.prompt.size() >= n_ctx_seq) {
        return fail("prompt (" + std::to_string(s.prompt.size()) + " tokens) exceeds a slot's context " + std::to_string(n_ctx_seq), 2);
    }
    if (s.prompt.empty()) {
        return fail("empty prompt", 1);
    }
    s.busy = true;
    s.cached = keep_start(h, seq, s.prompt, s.session ? kept_tokens(h, seq, s.prompt, s.caller) : 0, s.caller);
    s.fed = s.alone = (size_t) s.cached;
    s.pos = s.cached;
    h->slots[seq] = std::move(s);
    return 0;
}
}  // namespace

extern "C" {

const char * fornax_llama_last_error(void) { return g_err.c_str(); }

// This thread's next fornax_llama_create* writes the fraction of the weights loaded, 0 to 1, to *fraction as it loads
// (an aligned float, stored whole: another thread may read it). Null stops it. The float must outlive the create call.
void fornax_llama_set_load_progress(float * fraction) { t_load_progress = fraction; }

fornax_llama * fornax_llama_create(const char * model_path, int n_gpu_layers, int n_ctx, int swa_full) {
    if (const char * why = fornax_failed::load_scope::refusal()) { g_err = why; return nullptr; }
    fornax_failed::load_scope loading;
    auto * h = load_model(model_path, n_gpu_layers);
    if (!h) return nullptr;
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx   = n_ctx > 0 ? n_ctx : 0;
    full_window_cache(h, cp, swa_full);
    h->ctx = llama_init_from_model(h->model, cp);
    if (!h->ctx) { g_err = "failed to create llama_context"; discard(h); return nullptr; }
    h->batch = llama_batch_ext_init(h->ctx);
    try {
        h->tmpls = common_chat_templates_init(h->model, "");
    } catch (const std::exception & e) {
        g_err = std::string("chat template: ") + e.what();
        discard(h);
        return nullptr;
    }
    return h;
}

int fornax_llama_complete(fornax_llama * h, const char * prompt, int max_tokens, float temperature, float top_p,
                        float min_p, uint32_t seed, fornax_llama_token_cb cb, void * user, char ** out_text,
                        int * out_n_prompt, int * out_n_generated) {
    *out_text = nullptr;  // before the model's breaker can refuse the call
    // Outside the breaker: refusing a slots or pooled model computes nothing, and must not trip it (a Metal count another
    // model moved meanwhile would, and a slots model's busy requests would then wait for a step that refuses).
    if (int rc = require_generative(h); rc != 0) return rc;
    return on_handle(h, "complete", [&]() -> int {
    forget_prompts(h);
    llama_memory_clear(llama_get_memory(h->ctx), true);

    const int len = (int) strlen(prompt);
    int n = -llama_tokenize(h->vocab, prompt, len, nullptr, 0, true, true);
    std::vector<llama_token> toks(n);
    if (llama_tokenize(h->vocab, prompt, len, toks.data(), n, true, true) < 0) return fail("tokenize failed", 1);
    const int n_ctx = (int) llama_n_ctx(h->ctx);
    if (n >= n_ctx) return fail("prompt (" + std::to_string(n) + " tokens) exceeds context " + std::to_string(n_ctx), 2);
    if (out_n_prompt) *out_n_prompt = n;

    sampler_ptr smpl = simple_sampler(temperature, top_p, min_p, seed);

    std::string out;
    whole_characters text;
    int pos = 0, generated = 0, rc = 0;
    const llama_token * cur = toks.data();
    int n_cur = n;
    llama_token tok;
    while (max_tokens <= 0 || generated < max_tokens) {
        if (pos + n_cur > n_ctx) break;  // context full: return what we have
        int r = decode(h, cur, n_cur, pos, cb, user);
        if (r == DECODE_STOPPED) break;
        if (r != 0) {
            rc = fail("llama_process failed: " + std::to_string(r), 3);
            break;
        }
        pos += n_cur;
        synchronize(h);
        tok = llama_sampler_sample(smpl.get(), h->ctx, -1);
        if (llama_vocab_is_eog(h->vocab, tok)) break;
        std::string piece = text.take(common_token_to_piece(h->vocab, tok, true));  // a token of any length
        out += piece;
        generated++;
        if (cb && cb(piece.data(), piece.size(), user) != 0) break;
        cur = &tok;
        n_cur = 1;
    }
    if (out_n_generated) *out_n_generated = generated;
    *out_text = dup(out);
    return rc;
    });
}

int fornax_llama_chat_json(fornax_llama * h, const char * request_json, fornax_llama_token_cb cb, void * user,
                         char ** out_response_json, uint64_t caller) {
    return chat_json_impl(h, request_json, {}, {}, cb, user, out_response_json, caller);
}

fornax_llama * fornax_llama_create_mm(const char * model_path, const char * mmproj_path, int n_gpu_layers, int n_ctx,
                                      int swa_full) {
    if (const char * why = fornax_failed::load_scope::refusal()) { g_err = why; return nullptr; }
    fornax_failed::load_scope loading;
    fornax_llama * h = fornax_llama_create(model_path, n_gpu_layers, n_ctx, swa_full);
    if (!h) return nullptr;
    mtmd_helper_log_set(log_line, nullptr);
    mtmd_context_params mp = mtmd_context_params_default();
    mp.use_gpu       = n_gpu_layers != 0;
    mp.print_timings = getenv("FORNAX_VERBOSE") != nullptr;
    mp.warmup        = false;
    try {
        // As llama-mtmd-cli does: a model whose image attention is non-causal needs the whole image in one ubatch.
        const int n_ubatch = (int) llama_n_ubatch(h->ctx);
        auto mem = mtmd_get_memory_usage(mmproj_path, mp);
        if (mem.use_non_causal && mem.image_max_tokens > n_ubatch) {
            mp.image_max_tokens = n_ubatch;
            mp.image_min_tokens = std::min(mp.image_min_tokens, n_ubatch);
        }
    } catch (const std::exception &) {}  // mtmd_init_from_file reports a bad mmproj below
    h->mctx = mtmd_init_from_file(mmproj_path, h->model, mp);
    if (!h->mctx) { g_err = std::string("unable to load mmproj: ") + mmproj_path; discard(h); return nullptr; }
    return h;
}

int fornax_llama_supports_vision(fornax_llama * h) { return h->mctx && mtmd_support_vision(h->mctx) ? 1 : 0; }

int fornax_llama_supports_audio(fornax_llama * h) { return h->mctx && mtmd_support_audio(h->mctx) ? 1 : 0; }

int fornax_llama_audio_sample_rate(fornax_llama * h) { return h->mctx ? mtmd_get_audio_sample_rate(h->mctx) : -1; }

const char * fornax_llama_media_marker(void) { return mtmd_default_marker(); }

int fornax_llama_complete_images(fornax_llama * h, const char * prompt, const unsigned char ** rgb, const uint32_t * widths,
                               const uint32_t * heights, int n_images, int max_tokens, float temperature, float top_p,
                               float min_p, uint32_t seed, fornax_llama_token_cb cb, void * user, char ** out_text,
                               int * out_n_prompt, int * out_n_generated) {
    *out_text = nullptr;  // before the model's breaker can refuse the call
    // Outside the breaker: refusing a slots or pooled model computes nothing, and must not trip it (a Metal count another
    // model moved meanwhile would, and a slots model's busy requests would then wait for a step that refuses).
    if (int rc = require_generative(h); rc != 0) return rc;
    return on_handle(h, "complete", [&]() -> int {
    if (!h->mctx || !mtmd_support_vision(h->mctx))
        return fail(h->mctx ? "this model takes no images (its mmproj has no vision encoder)"
                            : "this model takes no images (load it with its mmproj)", 12);
    std::vector<mtmd::bitmap_ptr> bmps;
    try { bmps = rgb_bitmaps(rgb, widths, heights, n_images); }
    catch (const std::exception & e) { return fail(e.what(), 11); }
    // Counted here: mtmd_tokenize reports a marker mismatch as 2, the same as a failed image, despite its header.
    const std::string marker = mtmd_default_marker(), text_in = prompt;
    int n_markers = 0;
    for (size_t at = text_in.find(marker); at != std::string::npos; at = text_in.find(marker, at + marker.size())) n_markers++;
    if (n_markers != n_images)
        return fail("the prompt has " + std::to_string(n_markers) + " image markers for " + std::to_string(n_images) + " images", 9);
    auto ptrs = raw(bmps);
    std::vector<const mtmd_bitmap *> cptrs(ptrs.begin(), ptrs.end());
    mtmd_input_text text = {prompt, strlen(prompt), true, true};
    mtmd::input_chunks_ptr chunks(mtmd_input_chunks_init());
    int r = mtmd_tokenize(h->mctx, chunks.get(), &text, cptrs.data(), cptrs.size());
    if (r != 0) return fail("tokenizing the prompt with images failed: " + std::to_string(r), 10);
    int pos = 0, n_prompt = 0;
    if (int rc = eval_chunks(h, chunks.get(), &pos, &n_prompt); rc != 0) return rc;
    if (out_n_prompt) *out_n_prompt = n_prompt;
    sampler_ptr smpl = simple_sampler(temperature, top_p, min_p, seed);
    std::string out;
    int generated = 0;
    int rc = generate(h, smpl.get(), pos, n_prompt, max_tokens, cb, user, out, generated);
    if (out_n_generated) *out_n_generated = generated;
    *out_text = dup(out);
    return rc;
    });
}

int fornax_llama_chat_json_images(fornax_llama * h, const char * request_json, const unsigned char ** rgb,
                                const uint32_t * widths, const uint32_t * heights, int n_images,
                                fornax_llama_token_cb cb, void * user, char ** out_response_json, uint64_t caller) {
    *out_response_json = nullptr;  // before the model's breaker can refuse the call
    // Outside the breaker, as fornax_llama_complete's: refusing a slots or pooled model must not trip it.
    if (int rc = require_generative(h); rc != 0) return rc;
    return on_handle(h, "chat", [&]() -> int {
    std::vector<mtmd::bitmap_ptr> bmps;
    try { bmps = rgb_bitmaps(rgb, widths, heights, n_images); }
    catch (const std::exception & e) { return fail(e.what(), 11); }
    return chat_json_impl(h, request_json, raw(bmps), {}, cb, user, out_response_json, caller);
    });
}

int fornax_llama_chat_json_media(fornax_llama * h, const char * request_json, const unsigned char ** rgb,
                               const uint32_t * widths, const uint32_t * heights, int n_images, const float ** pcm,
                               const uint32_t * n_samples, int n_audio, fornax_llama_token_cb cb, void * user,
                               char ** out_response_json, uint64_t caller) {
    *out_response_json = nullptr;  // before the model's breaker can refuse the call
    // Outside the breaker, as fornax_llama_complete's: refusing a slots or pooled model must not trip it.
    if (int rc = require_generative(h); rc != 0) return rc;
    return on_handle(h, "chat", [&]() -> int {
    std::vector<mtmd::bitmap_ptr> imgs, sounds;
    try {
        imgs = rgb_bitmaps(rgb, widths, heights, n_images);
        sounds = pcm_bitmaps(h, pcm, n_samples, n_audio);
    } catch (const std::exception & e) { return fail(e.what(), 11); }
    return chat_json_impl(h, request_json, raw(imgs), raw(sounds), cb, user, out_response_json, caller);
    });
}

int fornax_llama_decide_json(fornax_llama * h, const char * request_json, const unsigned char ** rgb,
                             const uint32_t * widths, const uint32_t * heights, int n_images, fornax_llama_token_cb cb,
                             void * user, char ** out_response_json) {
    *out_response_json = nullptr;  // before the model's breaker can refuse the call
    // Outside the breaker, as fornax_llama_complete's: refusing a slots or pooled model must not trip it.
    if (int rc = require_generative(h); rc != 0) return rc;
    return on_handle(h, "decide", [&]() -> int {
    std::vector<mtmd::bitmap_ptr> bmps;
    try { bmps = rgb_bitmaps(rgb, widths, heights, n_images); }
    catch (const std::exception & e) { return fail(e.what(), 11); }
    return decide_impl(h, request_json, raw(bmps), cb, user, out_response_json);
    });
}

fornax_llama * fornax_llama_create_pooled(const char * model_path, int n_gpu_layers, int n_ctx, int rerank) {
    if (const char * why = fornax_failed::load_scope::refusal()) { g_err = why; return nullptr; }
    fornax_failed::load_scope loading;
    auto * h = load_model(model_path, n_gpu_layers);
    if (!h) return nullptr;
    // n_ctx is the largest the context grows to; it starts at POOLED_START (or n_ctx, if smaller) and grows to fit
    // what it's given (run_pooled), so short inputs don't reserve the compute buffer of long ones.
    h->pooled_max = n_ctx > 0 ? n_ctx : (int) llama_model_n_ctx_train(h->model);
    if (h->pooled_max <= 0) { g_err = "the model gives no context size: set one"; discard(h); return nullptr; }
    h->ctx = pooled_context(h, (uint32_t) std::min(h->pooled_max, POOLED_START));
    if (!h->ctx) { g_err = "failed to create llama_context"; discard(h); return nullptr; }
    h->pooling = llama_pooling_type(h->ctx);
    if (rerank && h->pooling != LLAMA_POOLING_TYPE_RANK) {
        g_err = "not a reranker: its GGUF has no rank pooling (a classifier head)";
        discard(h);
        return nullptr;
    }
    if (!rerank && h->pooling == LLAMA_POOLING_TYPE_RANK) {
        g_err = "this is a reranker: load it to rerank, not to embed";
        discard(h);
        return nullptr;
    }
    if (!rerank && h->pooling == LLAMA_POOLING_TYPE_NONE) {
        g_err = "not an embedding model: its GGUF sets no pooling type";
        discard(h);
        return nullptr;
    }
    h->batch = llama_batch_ext_init(h->ctx);
    return h;
}

void fornax_llama_cancel(fornax_llama * h, int on) { h->cancelled.store(on != 0); }

int fornax_llama_n_embd(fornax_llama * h) { return llama_model_n_embd_out(h->model); }

int fornax_llama_embed(fornax_llama * h, const char ** texts, int n, int normalize, float * out, int * out_tokens,
                     fornax_llama_token_cb cb, void * user) {
    if (h->pooling == LLAMA_POOLING_TYPE_NONE) return fail("this model was not loaded for embeddings", 14);
    if (h->pooling == LLAMA_POOLING_TYPE_RANK) return fail("this model was loaded as a reranker: it can only rerank", 14);
    return on_handle(h, "embed", [&]() -> int {
        // As llama-embedding: the vocab's own BOS/EOS added (Qwen3-Embedding pools the EOS it appends). Unlike it,
        // the text isn't parsed for special tokens: it is the caller's data, not markup.
        std::vector<std::vector<llama_token>> inputs;
        std::vector<size_t> sizes;
        for (int i = 0; i < n; i++) {
            inputs.push_back(common_tokenize(h->vocab, texts[i], true, false));
            sizes.push_back(inputs.back().size());
        }
        if (out_tokens) for (int i = 0; i < n; i++) out_tokens[i] = (int) inputs[i].size();
        const int dim = llama_model_n_embd_out(h->model);
        return run_pooled(h, sizes, [&](size_t i) -> const std::vector<llama_token> & { return inputs[i]; }, [&](int i, const float * v) {
            common_embd_normalize(v, out + (size_t) i * dim, dim, normalize ? 2 : -1);
        }, cb, user);
    });
}

int fornax_llama_rerank(fornax_llama * h, const char * query, const char ** docs, int n, float * out_scores,
                      int * out_tokens, fornax_llama_token_cb cb, void * user) {
    if (h->pooling != LLAMA_POOLING_TYPE_RANK) return fail("this model was not loaded as a reranker", 14);
    return on_handle(h, "rerank", [&]() -> int {
        if (n <= 0) return 0;
        rerank_pairs pairs(h->vocab, llama_model_chat_template(h->model, "rerank"), query, docs[0]);
        // The query first, with the template's tokens every pair has around it: too long for the context, it is
        // refused before any document but the first is tokenized, as every pair would be (a pair tokenized whole has no
        // such part).
        if (pairs.least() > (size_t) h->pooled_max)
            return fail("query has " + std::to_string(pairs.least()) + " tokens with the reranker's template, more than the context of "
                        + std::to_string(h->pooled_max) + " (raise the context size or shorten it)", 2);
        // Each pair counted and checked, one at a time (its tokens dropped), so one that can't fit is refused before
        // any is scored and without holding every pair's tokens; they are made again as their batch is filled.
        std::vector<size_t> sizes(n);
        for (int i = 0; i < n; i++) {
            sizes[i] = pairs.count(docs[i]);
            if (int rc = check_pooled_input(h, i, sizes[i]); rc != 0) return rc;
        }
        if (out_tokens) for (int i = 0; i < n; i++) out_tokens[i] = (int) sizes[i];
        std::vector<llama_token> pair;
        // llama-server's score: the first class output (for Qwen3-Reranker, the softmax probability of "yes")
        return run_pooled(h, sizes, [&](size_t i) -> const std::vector<llama_token> & { return pairs.tokens(docs[i], pair); },
                          [&](int i, const float * v) { out_scores[i] = v[0]; }, cb, user);
    });
}

fornax_llama * fornax_llama_create_batched(const char * model_path, int n_gpu_layers, int n_ctx_slot, int n_slots,
                                           int swa_full) {
    if (const char * why = fornax_failed::load_scope::refusal()) { g_err = why; return nullptr; }
    fornax_failed::load_scope loading;
    if (n_slots < 1 || n_slots > (int) llama_max_parallel_sequences()) {
        g_err = "slots must be 1 to " + std::to_string(llama_max_parallel_sequences());
        return nullptr;
    }
    if (n_ctx_slot <= 0) { g_err = "a batched model needs a context size for each slot"; return nullptr; }
    if ((int64_t) n_ctx_slot * n_slots > INT32_MAX) { g_err = "the slots' contexts come to more tokens than a context can hold"; return nullptr; }
    auto * h = load_model(model_path, n_gpu_layers);
    if (!h) return nullptr;
    llama_context_params cp = llama_context_default_params();
    // One KV stream per sequence (not unified), so each slot has n_ctx_slot cells of its own (llama_n_ctx_seq) and
    // can never take another's: a slot that fills its context ends with "length", whatever the others are doing.
    cp.n_ctx      = (uint32_t) n_ctx_slot * (uint32_t) n_slots;
    cp.n_seq_max  = (uint32_t) n_slots;
    cp.kv_unified = false;
    full_window_cache(h, cp, swa_full);
    h->ctx = llama_init_from_model(h->model, cp);
    if (!h->ctx) { g_err = "failed to create llama_context"; discard(h); return nullptr; }
    h->batch = llama_batch_ext_init(h->ctx);
    try {
        h->tmpls = common_chat_templates_init(h->model, "");
    } catch (const std::exception & e) {
        g_err = std::string("chat template: ") + e.what();
        discard(h);
        return nullptr;
    }
    h->slots.resize(n_slots);
    h->kept.resize(n_slots);
    h->kept_for.resize(n_slots);
    return h;
}

int fornax_llama_n_slots(fornax_llama * h) { return (int) h->slots.size(); }

int fornax_llama_n_ctx_slot(fornax_llama * h) { return h->slots.empty() ? (int) llama_n_ctx(h->ctx) : (int) llama_n_ctx_seq(h->ctx); }

int fornax_llama_batch_add_json(fornax_llama * h, const char * request_json, int * out_seq, uint64_t caller) {
    *out_seq = -1;  // before the model's breaker can refuse the call
    return on_handle_no_compute(h, "chat", [&]() -> int {
    if (int seq = free_slot(h); seq < 0) return -seq;
    fornax_llama_slot s;
    s.caller = caller;
    try {
        common_json req = common_json::parse(request_json);
        s.session = std::make_unique<common_chat_session>(h->tmpls.get(), h->vocab, chat_inputs(req));
        s.prompt = chat_tokens(h->vocab, *s.session);
        s.max_tokens = request_int(req, "max_tokens", -1);
        s.stream_reasoning = req.value("stream_reasoning", false);
        s.stream_tool_calls = req.value("stream_tool_calls", false);
        common_params_sampling sp = chat_sampling(req, *s.session, h->vocab);
        s.logprobs.top = chat_logprobs_top(req);
        s.chat_smpl.reset(common_sampler_init(h->model, sp));
        if (!s.chat_smpl) return fail("failed to initialise the sampler (bad grammar?)", 6);
    } catch (const std::exception & e) {
        return fail(std::string("chat: ") + e.what(), 7);
    }
    const int seq = free_slot(h, &s);
    if (int rc = start_slot(h, seq, std::move(s)); rc != 0) return rc;
    *out_seq = seq;
    return 0;
    });
}

int fornax_llama_batch_add_raw(fornax_llama * h, const char * prompt, int max_tokens, float temperature, float top_p,
                               float min_p, uint32_t seed, int * out_seq) {
    *out_seq = -1;  // before the model's breaker can refuse the call
    return on_handle_no_compute(h, "complete", [&]() -> int {
    const int seq = free_slot(h);
    if (seq < 0) return -seq;
    fornax_llama_slot s;
    const int len = (int) strlen(prompt);
    int n = -llama_tokenize(h->vocab, prompt, len, nullptr, 0, true, true);
    s.prompt.resize(n);
    if (n > 0 && llama_tokenize(h->vocab, prompt, len, s.prompt.data(), n, true, true) < 0) return fail("tokenize failed", 1);
    s.raw_smpl = simple_sampler(temperature, top_p, min_p, seed);
    s.max_tokens = max_tokens;
    if (int rc = start_slot(h, seq, std::move(s)); rc != 0) return rc;
    *out_seq = seq;
    return 0;
    });
}

void fornax_llama_batch_cancel(fornax_llama * h, int seq) {
    if (seq >= 0 && seq < (int) h->slots.size() && h->slots[seq].busy) h->slots[seq].cancelled = true;
}

namespace {
// One step of a batched handle, inside fornax_llama_batch_step's breaker. A computation that fails part-way returns at once,
// delivering nothing: the step then fails every request (fornax_llama_batch_step).
#ifdef FORNAX_TEST_THROW
std::atomic<int> g_step_throw{0};   // a test build's alone: the nth step throws, as no compute does (fornax_llama_test_step_throw_at)
#endif
int batch_step(fornax_llama * h, fornax_llama_piece_cb on_piece, fornax_llama_done_cb on_done, void * user) {
    const uint64_t gpu_before = fornax_failed::gpu_failures();
    const int n_slots = (int) h->slots.size();
#ifdef FORNAX_TEST_THROW
    if (int v = g_step_throw.load(); v > 0 && --g_step_throw == 0) throw std::runtime_error("fornax test: a step threw");
#endif
    const int n_ctx_seq = (int) llama_n_ctx_seq(h->ctx);
    const int n_batch = (int) llama_n_batch(h->ctx);
    // Cancelled requests end with what they have, as a serial call stopped by its callback does.
    for (int i = 0; i < n_slots; i++)
        if (h->slots[i].busy && h->slots[i].cancelled) finish_slot(h, i, "stop", on_done, user);

    llama_batch_ext_clear(h->batch);
    int n = 0;
    // Running generations first, one token each, so a long prompt arriving never stalls them...
    for (int i = 0; i < n_slots; i++) {
        fornax_llama_slot & s = h->slots[i];
        if (!s.busy || s.next == LLAMA_TOKEN_NULL) continue;
        if ((s.max_tokens > 0 && s.generated >= s.max_tokens) || s.pos + 1 > n_ctx_seq) {
            finish_slot(h, i, "length", on_done, user);
            continue;
        }
        int idx = llama_batch_ext_add_token(h->batch, i, s.next);
        if (idx < 0) {
            fail_slot(h, i, fail("llama_batch_ext_add_token failed: " + std::to_string(idx), 3), on_done, user);
            continue;
        }
        llama_pos p = s.pos;
        llama_batch_ext_set_pos(h->batch, idx, &p);
        llama_batch_ext_set_output_logits(h->batch, idx, true);
        s.i_batch = idx;
        s.n_adding = 1;
        n++;
    }
    // ...then prompts, in chunks, in what is left of the batch. A prompt gets its logits once its last chunk is in.
    for (int i = 0; i < n_slots && n < n_batch; i++) {
        fornax_llama_slot & s = h->slots[i];
        if (!s.busy || s.fed >= s.prompt.size()) continue;
        s.times.started();  // its prompt's read begins as its first chunk goes in: before, it waited for room
        int take = std::min((int) (s.prompt.size() - s.fed), n_batch - n);
        int idx = -1;
        for (int k = 0; k < take; k++) {
            idx = llama_batch_ext_add_token(h->batch, i, s.prompt[s.fed + k]);
            if (idx < 0) break;
            llama_pos p = s.pos + k;
            llama_batch_ext_set_pos(h->batch, idx, &p);
        }
        if (idx < 0) {  // tokens of its are in the batch: none of it can be decoded
            const std::string e = "llama_batch_ext_add_token failed: " + std::to_string(idx);
            for (int j = 0; j < n_slots; j++)
                if (h->slots[j].busy && (j == i || h->slots[j].n_adding > 0)) { fail(e, 3); fail_slot(h, j, 3, on_done, user); }
            return -fail(e, 3);
        }
        if (s.fed + take == s.prompt.size()) {
            llama_batch_ext_set_output_logits(h->batch, idx, true);
            s.i_batch = idx;
        }
        s.n_adding = take;
        n += take;
    }
    if (n > 0) {
        if (int r = process(h); r != 0) {
            // A computation that failed part-way is the model's: the step fails every request.
            if (fornax_failed::scope::threw() || fornax_failed::gpu_failures() != gpu_before || fornax_failed::lost())
                return 0;
            // Otherwise the batch's requests fail; the others (none in this batch) carry on.
            const std::string e = "llama_process failed: " + std::to_string(r);
            for (int i = 0; i < n_slots; i++)
                if (h->slots[i].busy && h->slots[i].n_adding > 0) { fail(e, 3); fail_slot(h, i, 3, on_done, user); }
            return -fail(e, 3);
        }
        // As the breaker's check, but before a request can end with the step's output, so here and not only round the
        // call: the sampling below would read the logits (and wait) anyway. A failure fails every busy request, those of
        // this batch and those still waiting for room in one, as the model's backend refuses every graph after it. So
        // does a device found lost (fornax_failed::lost): its synchronize returns without a throw, and the logits are
        // zeros or an earlier step's (a read still pending is dropped).
        synchronize(h);
        if (fornax_failed::scope::threw() || fornax_failed::gpu_failures() != gpu_before || fornax_failed::lost())
            return 0;
    }
    for (int i = 0; i < n_slots; i++) {
        fornax_llama_slot & s = h->slots[i];
        if (!s.busy || s.n_adding == 0) continue;
        s.pos += s.n_adding;
        if (s.next == LLAMA_TOKEN_NULL) {  // a prompt chunk, not a generated token
            // alone in its batch, and after the same: as a whole read decodes it, with the slot to itself (#1043)
            if (s.alone == s.fed && s.n_adding == n) s.alone += (size_t) s.n_adding;
            s.fed += (size_t) s.n_adding;
        }
        s.n_adding = 0;
        if (s.i_batch < 0) continue;  // more prompt to go
        const int idx = s.i_batch;
        s.i_batch = -1;
        // As chat_json_impl does, a request whose grammar rejects a token, or whose output the chat parser can't
        // read (REPLY_UNREADABLE), fails alone: an exception must not cross the C boundary into the JVM.
        try {
            llama_token tok;
            if (s.session) {
                tok = common_sampler_sample(s.chat_smpl.get(), h->ctx, idx);
                common_sampler_accept(s.chat_smpl.get(), tok, true);
            } else {
                tok = llama_sampler_sample(s.raw_smpl.get(), h->ctx, idx);
            }
            const bool eog = llama_vocab_is_eog(h->vocab, tok);
            s.times.sampled(!eog);
            if (eog) { finish_slot(h, i, "stop", on_done, user); continue; }
            s.generated++;
            auto emit = [&](const std::string & p) { return on_piece ? on_piece(i, p.data(), p.size(), user) : 0; };
            bool stop;
            if (s.session) {
                chat_logprobs * lp = s.logprobs.top >= 0 ? &s.logprobs : nullptr;
                token_logprob t = lp ? token_logprobs(h, idx, tok, lp->top) : token_logprob();
                stop = chat_feed(h->vocab, *s.session, tok, s.raw, s.sent_content, s.stream_reasoning ? &s.sent_reasoning : nullptr,
                                  s.stream_tool_calls ? &s.sent_calls : nullptr, lp, std::move(t), emit);
            } else {
                std::string piece = s.whole.take(common_token_to_piece(h->vocab, tok, true));
                s.text += piece;
                stop = emit(piece) != 0;
            }
            if (stop) { finish_slot(h, i, "stop", on_done, user); continue; }
            s.next = tok;
        } catch (const std::exception & e) {
            if (fornax_failed::scope::threw()) throw;  // the model's failure, not the request's
            fail_slot(h, i, fail(std::string("chat: ") + e.what(), chat_failure(e)), on_done, user);
        }
    }
    int busy = 0;
    for (const auto & s : h->slots) busy += s.busy ? 1 : 0;
    return busy;
}
}  // namespace

int fornax_llama_batch_step(fornax_llama * h, fornax_llama_piece_cb on_piece, fornax_llama_done_cb on_done, void * user) {
    if (h->slots.empty()) return fail("this model wasn't loaded with slots (fornax_llama_create_batched)", 16);
    // A model that failed in an earlier step ended every request then, and takes no new ones (on_handle_no_compute), so
    // a later step has none to end: it refuses, touching no slot. Even from an on_done of the step that failed, whose
    // caller is still ending the requests with its own callbacks.
    if (h->failed.open()) return -fail_dead(h);
    int busy = 0;
    // An exception here isn't one request's (each has its own): what the batch holds isn't known after it.
    const int rc = fornax_failed::guarded_compute(h->failed, DEAD, 7, fail, [&] { busy = batch_step(h, on_piece, on_done, user); return 0; });
    if (rc == 0) return busy;
    // Every request ends here, the model having failed now or before (DEAD), or the step having thrown (7). A failed model's
    // slots are left as they are: releasing one would work on the context. After a throw the model goes on, so each slot's
    // sequence is cleared, as fail_slot does, or the next request in it would start on this one's cells.
    // An idle slot's cells aren't the batch's, but what a throw left isn't known: none keeps its last prompt (#1043).
    const std::string why = g_err;
    if (rc != DEAD) forget_prompts(h);
    for (size_t i = 0; i < h->slots.size(); i++) {
        if (!h->slots[i].busy) continue;
        if (rc != DEAD) try { release_slot(h, (int) i); } catch (...) {}
        h->slots[i].busy = false;
        g_err = why;
        if (on_done) on_done((int) i, rc, why.c_str(), user);
    }
    return -fail(why, rc);
}

namespace {
// How many of a sliding-window model's n_layer layers attend to the window only, from its header, as llama.cpp's
// load_swa_pattern reads it: <arch>.attention.sliding_window_pattern, a flag for each layer or every how many layers
// one is full (the others window layers); else the architecture's own pattern. -1 where neither says: counted as full.
int64_t window_layers(gguf_context * g, const std::string & a, int64_t n_layer) {
    const int64_t id = gguf_find_key(g, (a + ".attention.sliding_window_pattern").c_str());
    int64_t n_pattern = -1;
    if (id >= 0) {
        switch (gguf_get_kv_type(g, id)) {
            case GGUF_TYPE_UINT32: n_pattern = gguf_get_val_u32(g, id); break;
            case GGUF_TYPE_INT32:  n_pattern = gguf_get_val_i32(g, id); break;
            case GGUF_TYPE_ARRAY: {
                const enum gguf_type t = gguf_get_arr_type(g, id);
                if (t != GGUF_TYPE_BOOL && t != GGUF_TYPE_UINT8 && t != GGUF_TYPE_INT8) return -1;
                const auto * flags = static_cast<const uint8_t *>(gguf_get_arr_data(g, id));
                int64_t n = 0;
                for (int64_t il = 0; il < std::min<int64_t>(n_layer, (int64_t) gguf_get_arr_n(g, id)); il++) n += flags[il] != 0;
                return n;
            }
            default: return -1;
        }
    } else {
        // llama.cpp's load_swa_pattern defaults (src/models/<arch>.cpp), for the sliding-window models Fornax4j runs
        static const std::pair<const char *, int64_t> defaults[] = {
            {"gemma2", 2}, {"gemma3", 6}, {"gemma3n", 5}, {"gpt-oss", 2}, {"cohere2", 4}};
        for (const auto & [arch, n] : defaults) if (a == arch) n_pattern = n;
    }
    if (n_pattern < 0) return -1;
    if (n_pattern == 0) return n_layer;   // every layer
    return n_layer / n_pattern * (n_pattern - 1) + std::min(n_layer % n_pattern, n_pattern - 1);
}
}  // namespace

int64_t fornax_llama_kv_bytes(const char * model_path, int n_ctx, int n_seq, int swa_full) {
    return guarded("the GGUF header", (int64_t) -1, [&]() -> int64_t {
    llama_log_set(log_line, nullptr);   // gguf's errors (the file's keys among them), as load_model's: called before it
    gguf_init_params gp = {/*no_alloc*/ true, /*ctx*/ nullptr};
    std::unique_ptr<gguf_context, decltype(&gguf_free)> owned(gguf_init_from_file(model_path, gp), &gguf_free);
    gguf_context * g = owned.get();
    if (!g) { g_err = std::string("can't read the GGUF header of ") + model_path; return -1; }
    auto u32 = [&](const std::string & key, int64_t dflt) -> int64_t {
        int64_t id = gguf_find_key(g, key.c_str());
        if (id < 0) return dflt;
        switch (gguf_get_kv_type(g, id)) {
            case GGUF_TYPE_UINT32: return gguf_get_val_u32(g, id);
            case GGUF_TYPE_INT32:  return gguf_get_val_i32(g, id);
            default: return dflt;   // per-layer arrays (some hybrid models): take the default
        }
    };
    int64_t arch_id = gguf_find_key(g, "general.architecture");
    std::string a = arch_id >= 0 && gguf_get_kv_type(g, arch_id) == GGUF_TYPE_STRING ? gguf_get_val_str(g, arch_id) : "llama";
    const int64_t n_layer = u32(a + ".block_count", 0), n_embd = u32(a + ".embedding_length", 0);
    const int64_t n_head = u32(a + ".attention.head_count", 1), n_head_kv = u32(a + ".attention.head_count_kv", n_head);
    const int64_t head = n_head > 0 ? n_embd / n_head : 0;
    const int64_t k_len = u32(a + ".attention.key_length", head), v_len = u32(a + ".attention.value_length", head);
    const int64_t full = n_layer * (int64_t) n_ctx * n_head_kv * (k_len + v_len) * 2;   // F16 keys and values, as llama.cpp's default
    // A sliding-window model's window layers: with swa_full, a cache the context's size, as every other layer's; without,
    // each sequence's the window's size and a ubatch (512), rounded up to 256 cells, as llama_kv_cache_iswa makes it.
    const int64_t n_swa = u32(a + ".attention.sliding_window", a == "gemma2" ? 4096 : 0);   // Gemma 2's default, as llama.cpp's
    const int64_t swa_layers = n_swa > 0 ? window_layers(g, a, n_layer) : 0;
    if (swa_full || swa_layers <= 0 || n_seq < 1) return full;
    const int64_t per_seq = n_ctx / n_seq, cells = std::min(per_seq, (std::min(per_seq, n_swa + 512) + 255) / 256 * 256);
    return full - swa_layers * (per_seq - cells) * n_seq * n_head_kv * (k_len + v_len) * 2;
    });
}

int fornax_llama_chat_traits(const char * model_path) {
    return guarded("the chat template", -1, [&]() -> int {
    llama_log_set(log_line, nullptr);   // gguf's and the template's errors, as load_model's
    gguf_init_params gp = {/*no_alloc*/ true, /*ctx*/ nullptr};
    std::unique_ptr<gguf_context, decltype(&gguf_free)> owned(gguf_init_from_file(model_path, gp), &gguf_free);
    gguf_context * g = owned.get();
    if (!g) { g_err = std::string("can't read the GGUF header of ") + model_path; return -1; }
    auto text = [&](const char * key) -> std::string {
        const int64_t id = gguf_find_key(g, key);
        return id >= 0 && gguf_get_kv_type(g, id) == GGUF_TYPE_STRING ? gguf_get_val_str(g, id) : "";
    };
    // A special token's text, as common_chat_templates_init gives a loaded model's to the template ({{ bos_token }}):
    // empty when the vocabulary hasn't it, as a loaded model's LLAMA_TOKEN_NULL is.
    auto token = [&](const char * key) -> std::string {
        const int64_t id = gguf_find_key(g, key), tokens = gguf_find_key(g, "tokenizer.ggml.tokens");
        if (id < 0 || tokens < 0 || gguf_get_kv_type(g, tokens) != GGUF_TYPE_ARRAY
                || gguf_get_arr_type(g, tokens) != GGUF_TYPE_STRING) return "";
        int64_t i;
        switch (gguf_get_kv_type(g, id)) {
            case GGUF_TYPE_UINT32: i = gguf_get_val_u32(g, id); break;
            case GGUF_TYPE_INT32:  i = gguf_get_val_i32(g, id); break;
            default: return "";
        }
        return i >= 0 && (size_t) i < gguf_get_arr_n(g, tokens) ? fornax_vocab::token_text(g, tokens, (size_t) i) : "";
    };
    const std::string chat = text("tokenizer.chat_template"), tool_use = text("tokenizer.chat_template.tool_use");
    const std::string bos = token("tokenizer.ggml.bos_token_id"), eos = token("tokenizer.ggml.eos_token_id");
    // The templates a loaded model's chat renders with (common_chat_templates_init from the model): its own, else its
    // tool_use one, else ChatML; and a request with tools the tool_use one when it has one. Given here as overrides, since
    // there is no model, and an override is never empty: llama.cpp asserts on an empty one without a model.
    const std::string plain = !chat.empty() && chat != "chatml" ? chat : !tool_use.empty() ? tool_use : "chatml";
    const std::string with_tools = tool_use.empty() ? plain : tool_use;
    auto init = [&](const std::string & src) {
        // it rethrows its parser's error as a plain std::exception (`throw e`), whose what() says nothing
        try { return common_chat_templates_init(nullptr, src, bos, eos); }
        catch (const std::exception &) { throw std::runtime_error("llama.cpp can't parse it"); }
    };
    auto templates = init(plain);
    int traits = common_chat_templates_support_enable_thinking(templates.get()) ? 4 : 0;
    // a tool_use template that doesn't parse is ignored by a loaded model, whose chat with tools uses its own one then
    if (with_tools != plain) try { templates = init(with_tools); } catch (const std::exception &) {}
    // One tool that must be called: a template with a tool-call format (a parser of its own, or one the autoparser found)
    // gives the grammar a call is held to. Without one, the autoparser's format is NONE (chat-auto-parser-generator.cpp)
    // and a chat with tools runs as if it had none, dropping them without a word.
    common_chat_templates_inputs in;
    common_chat_msg user;
    user.role = "user";
    user.content = "test";
    in.messages = {user};
    in.tools = {{"fornax_probe", "A tool.", R"({"type": "object", "properties": {"x": {"type": "string"}}})"}};
    in.tool_choice = COMMON_CHAT_TOOL_CHOICE_REQUIRED;
    traits |= common_chat_templates_apply(templates.get(), in).grammar.empty() ? 2 : 1;
    return traits;
    });
}

namespace {
// A device's driver, where its backend can say: the Vulkan build asks Vulkan itself, as ggml doesn't give it.
struct device_driver { std::string name, info; };

#ifdef FORNAX_VULKAN
// One Vulkan physical device as an instance of this shim's own sees it: what ggml's description of it says (its
// deviceName), its PCI bus id as ggml's props give it ("domain:bus:device.function", or empty without
// VK_EXT_pci_bus_info), and its driver (VkPhysicalDeviceDriverProperties).
struct vulkan_device { std::string device_name, pci_bus_id; device_driver driver; };

// Every physical device the Vulkan loader lists, from an instance of this shim's own (ggml's is private to it), read
// once: a driver doesn't change while the process runs. Devices older than Vulkan 1.2, which has no driver properties
// in its core, are left out, as is everything when no 1.2 instance can be had.
const std::vector<vulkan_device> & vulkan_devices() {
    static const std::vector<vulkan_device> devices = [] {
        std::vector<vulkan_device> out;
        VkApplicationInfo app = {};
        app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
        app.pApplicationName = "fornax_llama devices";
        app.apiVersion = VK_API_VERSION_1_2;
        VkInstanceCreateInfo ci = {};
        ci.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
        ci.pApplicationInfo = &app;
        VkInstance instance = VK_NULL_HANDLE;
        if (vkCreateInstance(&ci, nullptr, &instance) != VK_SUCCESS) return out;
        uint32_t n = 0;
        std::vector<VkPhysicalDevice> physical;
        if (vkEnumeratePhysicalDevices(instance, &n, nullptr) == VK_SUCCESS) {
            physical.resize(n);
            if (vkEnumeratePhysicalDevices(instance, &n, physical.data()) != VK_SUCCESS) n = 0;
            physical.resize(n);
        }
        for (VkPhysicalDevice d : physical) {
            VkPhysicalDeviceProperties p;
            vkGetPhysicalDeviceProperties(d, &p);
            if (p.apiVersion < VK_API_VERSION_1_2) continue;
            uint32_t n_ext = 0;
            vkEnumerateDeviceExtensionProperties(d, nullptr, &n_ext, nullptr);
            std::vector<VkExtensionProperties> ext(n_ext);
            if (vkEnumerateDeviceExtensionProperties(d, nullptr, &n_ext, ext.data()) != VK_SUCCESS) n_ext = 0;
            bool pci = false;
            for (uint32_t i = 0; i < n_ext; i++) pci = pci || strcmp(ext[i].extensionName, VK_EXT_PCI_BUS_INFO_EXTENSION_NAME) == 0;
            VkPhysicalDevicePCIBusInfoPropertiesEXT bus = {};
            bus.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PCI_BUS_INFO_PROPERTIES_EXT;
            VkPhysicalDeviceDriverProperties driver = {};
            driver.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES;
            if (pci) driver.pNext = &bus;
            VkPhysicalDeviceProperties2 p2 = {};
            p2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
            p2.pNext = &driver;
            vkGetPhysicalDeviceProperties2(d, &p2);
            char id[16] = "";   // as ggml-vulkan.cpp's ggml_backend_vk_get_device_pci_id writes it
            if (pci) snprintf(id, sizeof(id), "%04x:%02x:%02x.%x", bus.pciDomain, bus.pciBus, bus.pciDevice, (unsigned) (uint8_t) bus.pciFunction);
            out.push_back({p2.properties.deviceName, id, {driver.driverName, driver.driverInfo}});
        }
        vkDestroyInstance(instance, nullptr);
        return out;
    }();
    return devices;
}
#endif

// The driver of one of ggml's devices, or none (false): only a Vulkan device's, in the Vulkan build. ggml's description of
// a Vulkan device is its deviceName, and its props' device_id the PCI bus id where the device has VK_EXT_pci_bus_info. The
// driver is the one physical device with both; with none, or several (one GPU under two drivers, or two cards alike
// without a bus id), there is no telling which ggml took, so none is given.
bool driver_of(const char * backend, const ggml_backend_dev_props & props, device_driver * out) {
#ifdef FORNAX_VULKAN
    if (strcmp(backend, GGML_VK_NAME) != 0 || !props.description) return false;
    const std::string pci = props.device_id ? props.device_id : "";
    const vulkan_device * match = nullptr;
    for (const vulkan_device & d : vulkan_devices()) {
        if (d.device_name != props.description || (!pci.empty() && d.pci_bus_id != pci)) continue;
        if (match) return false;
        match = &d;
    }
    if (!match) return false;
    *out = match->driver;
    return true;
#else
    (void) backend; (void) props; (void) out;
    return false;
#endif
}

// ggml's type of device, as fornax_llama_devices says it
const char * type_word(enum ggml_backend_dev_type t) {
    switch (t) {
        case GGML_BACKEND_DEVICE_TYPE_CPU:   return "cpu";
        case GGML_BACKEND_DEVICE_TYPE_GPU:   return "gpu";
        case GGML_BACKEND_DEVICE_TYPE_IGPU:  return "igpu";
        case GGML_BACKEND_DEVICE_TYPE_ACCEL: return "accel";
        case GGML_BACKEND_DEVICE_TYPE_META:  return "meta";
    }
    return "unknown";
}
}  // namespace

int fornax_llama_devices(char ** out_json) {
    return guarded("listing the devices", 7, [&]() -> int {
        start_backends();
        common_json list = common_json::array();
        for (size_t i = 0; i < ggml_backend_dev_count(); i++) {
            ggml_backend_dev_t dev = ggml_backend_dev_get(i);
            ggml_backend_dev_props props = {};
            ggml_backend_dev_get_props(dev, &props);
            ggml_backend_reg_t reg = ggml_backend_dev_backend_reg(dev);
            const char * backend = reg ? ggml_backend_reg_name(reg) : "";
            common_json d = common_json::object();
            d["name"] = props.name ? props.name : "";
            d["description"] = props.description ? props.description : "";
            d["backend"] = backend ? backend : "";
            d["type"] = type_word(props.type);
            d["memory_total"] = (uint64_t) props.memory_total;
            d["memory_free"] = (uint64_t) props.memory_free;
            device_driver driver;
            if (driver_of(backend ? backend : "", props, &driver)) {
                common_json v = common_json::object();
                v["name"] = driver.name;
                v["info"] = driver.info;
                d["driver"] = v;
            }
            list.push_back(d);
        }
        // a driver's or a device's name is the driver's text: any bytes that aren't UTF-8 become U+FFFD, not a throw
        *out_json = dup(list.dump_safe());
        return 0;
    });
}

int fornax_llama_backend_started(void) { return g_backend_started.load() ? 1 : 0; }

void fornax_llama_free(void * p) { free(p); }

#ifdef FORNAX_TEST_THROW  // a test build's alone: see ggml-backend.cpp's patch
void fornax_test_throw_at(int n);
void fornax_test_fail_at(int n);
void fornax_test_any_at(int n);
int fornax_test_count(int what);
void fornax_llama_test_throw_at(int n) { fornax_test_throw_at(n); }
void fornax_llama_test_fail_at(int n) { fornax_test_fail_at(n); }
void fornax_llama_test_any_at(int n) { fornax_test_any_at(n); }
int fornax_llama_test_count(int what) { return fornax_test_count(what); }
void fornax_llama_test_step_throw_at(int n) { g_step_throw = n; }
void fornax_llama_test_set(bool threw) { fornax_compute_restore(threw); }
int fornax_llama_test_threw(void) { return fornax_failed::scope::threw() ? 1 : 0; }
#endif
#ifdef FORNAX_GPU_TEST_COUNTER  // a test build's alone: the Metal failure count, moved by hand (fornax_failed.h)
static std::atomic<uint64_t> g_gpu_test_failures{0};
uint64_t fornax_gpu_test_failures(void) { return g_gpu_test_failures.load(); }
void fornax_llama_test_gpu_fail(void) { g_gpu_test_failures++; }
#endif

int fornax_llama_failed(fornax_llama * h) { return h->failed.open() ? 1 : 0; }

int fornax_llama_destroy(fornax_llama * h) {
    if (!h) return 0;
    // A failed model is freed too, unless its free fails part-way (fornax_failed.h's guarded_close).
    if (!fornax_failed::guarded_close(h->failed, [&] { release(h); })) return fail(fornax_failed::KEPT, DEAD);
    delete h;
    return 0;
}

}  // extern "C"
