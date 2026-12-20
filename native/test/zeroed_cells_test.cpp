// Patch 0031 (freed KV cells are zeroed), on the CPU, on a made-up model (novocab_gguf.py --inf-v) whose token "d" has
// an infinite V. A sequence of "a b d d d d" has its rest taken off (seq_rm), then "c" and "a" are decoded after "a b":
// the freed cells, still holding d's V, are masked, and without flash attention the CPU multiplies their weight of zero
// by it, which gives NaN unless they were zeroed first. Each run must give exactly the logits of the same steps with a
// finite token ("e") in place of "d". Run with flash attention off and on, in a unified cache and in one stream per
// sequence (sequence 1: stream 1), after a whole-stream copy (seq_cp to another stream) and after a state restore into
// a fresh context. The second decode needs no zeroing after the first's, so its graph can't be the first's reused.
// And a graph that zeroes cells, reused by a decode that zeroes as many (#1138: the zeros are an input, set again).
//   zeroed_cells_test <model.gguf>
#include <cmath>
#include <cstdlib>
#include <cstdio>
#include <cstring>
#include <tuple>
#include <vector>
#include "ggml.h"
#include "llama.h"

static const llama_token A = 4, B = 5, C = 6, D = 7, E = 3;

static llama_model * model;

static llama_context * context(bool fa, bool unified) {
    llama_context_params p = llama_context_default_params();
    p.n_ctx = 128; p.n_batch = 16; p.n_ubatch = 16; p.n_seq_max = 2; p.kv_unified = unified; p.n_threads = 2;
    p.n_threads_batch = 2;
    p.flash_attn_type = fa ? LLAMA_FLASH_ATTN_TYPE_ENABLED : LLAMA_FLASH_ATTN_TYPE_DISABLED;
    return llama_init_from_model(model, p);
}

// decodes toks at p0.. in seq; the last token's logits, or none on failure
static std::vector<float> decode(llama_context * ctx, const std::vector<llama_token> & toks, llama_pos p0,
                                 llama_seq_id seq) {
    llama_batch b = llama_batch_init((int32_t) toks.size(), 0, 1);
    for (size_t i = 0; i < toks.size(); i++) {
        b.token[i] = toks[i]; b.pos[i] = p0 + (llama_pos) i; b.n_seq_id[i] = 1; b.seq_id[i][0] = seq;
        b.logits[i] = i + 1 == toks.size();
    }
    b.n_tokens = (int32_t) toks.size();
    const int r = llama_decode(ctx, b);
    llama_batch_free(b);
    if (r != 0) return {};
    const float * l = llama_get_logits_ith(ctx, -1);
    return std::vector<float>(l, l + llama_vocab_n_tokens(llama_model_get_vocab(model)));
}

enum how { RM, COPY, RESTORE };

// The zeros a set_rows that zeroes cells copies (a view of the attn_inp_v_zeros input), each checked as the graph runs:
// how many were, and how many were not all zero.
struct zeros_seen { int checked = 0, nonzero = 0; };

static bool check_zeros(ggml_tensor * t, bool ask, void * user) {
    ggml_tensor * src = t->op == GGML_OP_SET_ROWS ? t->src[0] : nullptr;   // src[0]: the rows copied
    const bool zeroing = src && src->view_src && !strcmp(src->view_src->name, "attn_inp_v_zeros");
    if (ask || !zeroing) return zeroing;
    auto * seen = (zeros_seen *) user;
    std::vector<uint8_t> bytes(ggml_nbytes(src));
    memcpy(bytes.data(), src->data, bytes.size());   // the CPU backend's: host memory
    seen->checked++;
    for (uint8_t b : bytes) if (b) { seen->nonzero++; break; }
    return true;
}

// "a b e e e e e" (a finite V throughout), its positions 2-4 taken off and "c" decoded (in cell 2, zeroing cells 3 and
// 4), then its positions 5-6 taken off and "c" decoded again (in cell 3, zeroing cells 5 and 6): the second decode
// zeroes as many cells as the first, so it reuses the first's graph (it must), and its zeros input is set again. Every
// zeroing set_rows must copy zeros, and both decodes' logits must be those of the same steps with no graph reused.
static bool run_reused(bool fa, bool unified, const char ** why) {
    std::vector<float> got[2];
    for (bool reuse : {true, false}) {
        if (!reuse) setenv("LLAMA_GRAPH_REUSE_DISABLE", "1", 1);
        zeros_seen seen;
        llama_context_params p = llama_context_default_params();
        p.n_ctx = 128; p.n_batch = 16; p.n_ubatch = 16; p.n_seq_max = 2; p.kv_unified = unified; p.n_threads = 2;
        p.n_threads_batch = 2; p.cb_eval = check_zeros; p.cb_eval_user_data = &seen;
        p.flash_attn_type = fa ? LLAMA_FLASH_ATTN_TYPE_ENABLED : LLAMA_FLASH_ATTN_TYPE_DISABLED;
        llama_context * ctx = llama_init_from_model(model, p);
        unsetenv("LLAMA_GRAPH_REUSE_DISABLE");
        const llama_seq_id seq = 1;
        bool ok = !decode(ctx, {A, B, E, E, E, E, E}, 0, seq).empty();
        int32_t reused = 0;
        for (const auto & [p0, p1, pos] : {std::tuple{2, 5, 7}, std::tuple{5, 7, 8}}) {
            if (!ok) break;
            llama_memory_seq_rm(llama_get_memory(ctx), seq, p0, p1);
            reused = llama_perf_context(ctx).n_reused;
            std::vector<float> l = decode(ctx, {C}, pos, seq);
            ok = !l.empty();
            got[reuse].insert(got[reuse].end(), l.begin(), l.end());
        }
        const bool was_reused = llama_perf_context(ctx).n_reused > reused;
        llama_free(ctx);
        if (!ok) { *why = "decode failed"; return false; }
        if (was_reused != reuse) {
            *why = reuse ? "the second decode didn't reuse the first's graph" : "reused";
            return false;
        }
        if (seen.checked < 2) { *why = "no zeroing set_rows seen"; return false; }
        if (seen.nonzero) { *why = "a zeroing set_rows copied rows that aren't zero"; return false; }
    }
    if (got[0] != got[1]) { *why = "differs from no graph reused"; return false; }
    *why = "zeros copied, the same as with no graph reused";
    return true;
}

// "a b x x x x", the rest taken off, then "c" and "a": the two decodes' logits, one after the other
static std::vector<float> run(llama_token x, bool fa, bool unified, how h) {
    const llama_seq_id seq = 1;
    llama_context * ctx = context(fa, unified);
    std::vector<float> out;
    llama_seq_id at = h == COPY ? 0 : seq;
    if (decode(ctx, {A, B, x, x, x, x}, 0, at).empty()) { llama_free(ctx); return {}; }
    if (h == RESTORE) {  // into a fresh context: what the restore wrote is all it holds
        std::vector<uint8_t> state(llama_state_seq_get_size(ctx, at));
        llama_state_seq_get_data(ctx, state.data(), state.size(), at);
        llama_free(ctx);
        ctx = context(fa, unified);
        if (llama_state_seq_set_data(ctx, state.data(), state.size(), at) == 0) { llama_free(ctx); return {}; }
    }
    llama_memory_t mem = llama_get_memory(ctx);
    llama_memory_seq_rm(mem, at, 2, -1);
    if (h == COPY) {  // the whole of stream 0, freed cells and all, to stream 1
        llama_memory_seq_cp(mem, 0, seq, -1, -1);
        at = seq;
    }
    for (const auto & [tok, pos] : {std::pair{C, 2}, std::pair{A, 3}}) {
        std::vector<float> l = decode(ctx, {tok}, pos, at);
        if (l.empty()) { out.clear(); break; }
        out.insert(out.end(), l.begin(), l.end());
    }
    llama_free(ctx);
    return out;
}

static void quiet(ggml_log_level level, const char * text, void *) {
    if (level == GGML_LOG_LEVEL_ERROR) fputs(text, stderr);
}

int main(int argc, char ** argv) {
    if (argc != 2) { printf("usage: zeroed_cells_test <model.gguf>\n"); return 2; }
    llama_log_set(quiet, nullptr);
    llama_backend_init();
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    model = llama_model_load_from_file(argv[1], mp);
    if (!model) { printf("could not load %s\n", argv[1]); return 2; }
    int bad = 0, n = 0;
    for (how h : {RM, COPY, RESTORE}) for (bool fa : {false, true}) for (bool unified : {true, false}) {
        if (h == COPY && unified) continue;  // a copy within a stream copies no data
        const char * name = h == RM ? "seq_rm" : h == COPY ? "seq_cp to another stream" : "state restored";
        std::vector<float> want = run(E, fa, unified, h), got = run(D, fa, unified, h);
        bool finite = !got.empty();
        for (float v : got) finite = finite && std::isfinite(v);
        const bool ok = finite && !want.empty() && want.size() == got.size()
                && !memcmp(want.data(), got.data(), want.size() * sizeof(float));
        printf("%s %s, flash attention %s, %s cache: %s\n", ok ? "ok    " : "FAILED", name, fa ? "on" : "off",
               unified ? "unified" : "per-sequence", got.empty() ? "decode failed" : !finite ? "not finite"
               : ok ? "the same as on finite cells" : "differs from finite cells");
        bad += !ok; n++;
    }
    for (bool fa : {false, true}) for (bool unified : {true, false}) {
        const char * why = "";
        const bool ok = run_reused(fa, unified, &why);
        printf("%s a zeroing graph reused, flash attention %s, %s cache: %s\n", ok ? "ok    " : "FAILED",
               fa ? "on" : "off", unified ? "unified" : "per-sequence", why);
        bad += !ok; n++;
    }
    llama_model_free(model);
    printf("%d of %d passed\n", n - bad, n);
    return bad ? 1 : 0;
}
