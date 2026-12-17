// Running out of memory for weights, a KV cache or a graph, in ACE-Step's and YuE2's sources: the call throws engine_failed
// (it ended the process) or, where it already failed the call, leaves nothing half made; a load frees what it made, the
// store and the synth pipeline what they hold of it; and a model whose call failed takes the next one. Every other model's
// load (0018) frees what it made when its weights don't fit or its file lacks a tensor, and the next load works. Under
// AddressSanitizer, CPU only. The failure is made up: the allocation calls are hooked. The models are tiny ones made here,
// in memory or in a GGUF written to the directory given. One test per process:  exits_test <test> <dir>  (no test: lists them)
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <string>
#include <vector>
#include "ggml.h"
#include "ggml-alloc.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "gguf.h"
static int  ctx_fails_in = -1;     // ggml_backend_alloc_ctx_tensors: the call after this many more fails; -1: none does
static bool oom_graph    = false;  // a graph can't be allocated, by the scheduler or by a graph allocator
static ggml_backend_buffer_t test_alloc_ctx(ggml_context * c, ggml_backend_t b) {
    if (ctx_fails_in >= 0 && ctx_fails_in-- == 0) return nullptr;
    return ggml_backend_alloc_ctx_tensors(c, b);
}
static bool test_sched_alloc(ggml_backend_sched_t s, ggml_cgraph * g) { return !oom_graph && ggml_backend_sched_alloc_graph(s, g); }
static bool test_galloc(ggml_gallocr_t a, ggml_cgraph * g) { return !oom_graph && ggml_gallocr_alloc_graph(a, g); }
#if !__has_include("cond-enc.h")
static bool same_place = false;   // a context is made where the last one was, as an allocator hands back what was just freed
static ggml_context * test_init(ggml_init_params p) {
    alignas(64) static char place[1 << 20];
    if (same_place && !p.mem_buffer && p.mem_size <= sizeof place) p.mem_buffer = place;
    return ggml_init(p);
}
#define ggml_init(p) test_init(p)
#endif
#define ggml_backend_alloc_ctx_tensors(c, b) test_alloc_ctx(c, b)
#define ggml_backend_sched_alloc_graph(s, g) test_sched_alloc(s, g)
#define ggml_gallocr_alloc_graph(a, g)       test_galloc(a, g)
#define ggml_backend_load_all()              ((void) 0)   // no backend but the test's own CPU one
// A tensor name longer than this build of ggml holds (64; the engines' own builds hold 128) stands for a shorter one, in the
// files made here and in the loads' lookups
static std::string short_name(const char * n) {
    std::string s = n;
    return s.size() < GGML_MAX_NAME ? s : s.substr(0, 40) + "#" + std::to_string(std::hash<std::string>{}(s) % 1000000);
}
static int64_t        test_find_tensor(const gguf_context * c, const char * n) { return gguf_find_tensor(c, short_name(n).c_str()); }
static ggml_tensor *  test_get_tensor(ggml_context * c, const char * n) { return ggml_get_tensor(c, short_name(n).c_str()); }
#define gguf_find_tensor(c, n) test_find_tensor(c, n)
#define ggml_get_tensor(c, n)  test_get_tensor(c, n)
#if __has_include("cond-enc.h")
#define ACESTEP 1
#include "cond-enc.h"
#define CONFIG_KEY "acestep.config_json"
#else
#define CONFIG_KEY "yue2.config_json"
#endif
#include "qwen3-lm.h"
#include "vae-enc.h"
#ifndef ACESTEP
#include "nar.h"
#endif
#include "model-store.cpp"   // the store, whose loads now throw: it deletes what it made
#ifdef ACESTEP
#include "request.cpp"   // and the synth pipeline, whose task frees its job when a load throws
#include "pipeline-synth-ops.cpp"
#include "pipeline-synth.cpp"
#endif
#undef ggml_init
#undef ggml_backend_alloc_ctx_tensors
#undef ggml_backend_sched_alloc_graph
#undef ggml_gallocr_alloc_graph
#undef gguf_find_tensor
#undef ggml_get_tensor

#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); return 1; } } while (0)

static ggml_backend_t cpu;
static std::string    dir;

static bool throws_engine_failed(const std::function<void()> & f) {
    try { f(); } catch (const engine_failed & e) { printf("  threw: %s\n", e.what()); return true; }
    return false;
}
static float rnd() { static unsigned s = 1; s = s * 1103515245u + 12345u; return ((s >> 8) & 0xffff) / 65536.0f - 0.5f; }
static void fill(ggml_tensor * t, bool ones) {   // F32 only
    std::vector<float> v(ggml_nelements(t));
    for (float & x : v) x = ones ? 1.0f + 0.1f * rnd() : 0.2f * rnd();
    if (t->buffer) ggml_backend_tensor_set(t, v.data(), 0, ggml_nbytes(t)); else memcpy(t->data, v.data(), ggml_nbytes(t));
}

// Tiny Qwen3 dims for the LMs and the text encoder
static const int V = 32, H = 16, FF = 32, NH = 2, NKV = 1, D = 8, L = 2;

// The tensors of one Qwen3 layer, in ctx, named as the GGUF has them
static void layer_tensors(ggml_context * c, Qwen3Layer * ly, int h, int ff, int nh, int nkv, int d, const std::string & p,
                          std::vector<ggml_tensor *> * all) {
    auto t = [&](const char * n, int64_t a, int64_t b) {
        ggml_tensor * x = b ? ggml_new_tensor_2d(c, GGML_TYPE_F32, a, b) : ggml_new_tensor_1d(c, GGML_TYPE_F32, a);
        ggml_set_name(x, (p + n).c_str());
        all->push_back(x);
        return x;
    };
    ly->input_layernorm     = t(".input_layernorm.weight", h, 0);
    ly->post_attn_layernorm = t(".post_attention_layernorm.weight", h, 0);
    ly->q_proj              = t(".self_attn.q_proj.weight", h, nh * d);
    ly->k_proj              = t(".self_attn.k_proj.weight", h, nkv * d);
    ly->v_proj              = t(".self_attn.v_proj.weight", h, nkv * d);
    ly->o_proj              = t(".self_attn.o_proj.weight", nh * d, h);
    ly->q_norm              = t(".self_attn.q_norm.weight", d, 0);
    ly->k_norm              = t(".self_attn.k_norm.weight", d, 0);
    ly->gate_proj           = t(".mlp.gate_proj.weight", h, ff);
    ly->up_proj             = t(".mlp.up_proj.weight", h, ff);
    ly->down_proj           = t(".mlp.down_proj.weight", ff, h);
}
static bool is_norm(ggml_tensor * t) { return strstr(t->name, "norm") != nullptr; }

static const int LAT = 4;   // YuE2's NAR: the latent width

// A tiny LM as a GGUF, for the engine's own loader; for YuE2 with the NAR half as well; the tensor named drop left out
static std::string write_lm(const std::string & drop = "") {
    std::string   path = dir + (drop.empty() ? "/lm.gguf" : "/lm-short.gguf");
    ggml_init_params p = { 4 << 20, nullptr, false };
    ggml_context *   c = ggml_init(p);
    std::vector<ggml_tensor *> all;
    ggml_tensor * e = ggml_new_tensor_2d(c, GGML_TYPE_F32, H, V); ggml_set_name(e, "model.embed_tokens.weight"); all.push_back(e);
    ggml_tensor * n = ggml_new_tensor_1d(c, GGML_TYPE_F32, H);    ggml_set_name(n, "model.norm.weight");         all.push_back(n);
    Qwen3Layer ly[L];
    for (int i = 0; i < L; i++) layer_tensors(c, &ly[i], H, FF, NH, NKV, D, "model.layers." + std::to_string(i), &all);
#ifndef ACESTEP
    for (int i = 0; i < L; i++) {   // the NAR's own layers, named as nar_load_layer reads them
        std::vector<ggml_tensor *> nar;
        layer_tensors(c, &ly[i], H, FF, NH, NKV, D, "model.layers." + std::to_string(i), &nar);
        for (ggml_tensor * t : nar) {
            std::string n = t->name, r = ".input_layernorm", a = ".self_attn", m = ".mlp", pm = ".post_attention_layernorm";
            size_t      k;
            if ((k = n.find(r)) != std::string::npos) n.replace(k, r.size(), ".nar_input_layernorm");
            else if ((k = n.find(pm)) != std::string::npos) n.replace(k, pm.size(), ".nar_pre_mlp_layernorm");
            else if ((k = n.find(a)) != std::string::npos) n.replace(k, a.size(), ".nar_self_attn");
            else if ((k = n.find(m)) != std::string::npos) n.replace(k, m.size(), ".nar_mlp");
            ggml_set_name(t, n.c_str());
            all.push_back(t);
        }
    }
    auto add = [&](const char * name, int64_t a, int64_t b) {
        ggml_tensor * x = b ? ggml_new_tensor_2d(c, GGML_TYPE_F32, a, b) : ggml_new_tensor_1d(c, GGML_TYPE_F32, a);
        ggml_set_name(x, name);
        all.push_back(x);
    };
    add("vae2llm.weight", LAT, H);             add("vae2llm.bias", H, 0);
    add("llm2vae.weight", H, LAT);             add("llm2vae.bias", LAT, 0);
    add("time_embedder.mlp.0.weight", 256, H); add("time_embedder.mlp.0.bias", H, 0);
    add("time_embedder.mlp.2.weight", H, H);   add("time_embedder.mlp.2.bias", H, 0);
#endif
    gguf_context * g = gguf_init_empty();
    for (ggml_tensor * t : all) {
        if (drop != t->name) { fill(t, is_norm(t)); gguf_add_tensor(g, t); }
    }
    char json[512];
    snprintf(json, sizeof json, "{\"vocab_size\": %d, \"hidden_size\": %d, \"intermediate_size\": %d, \"num_attention_heads\": %d, "
             "\"num_key_value_heads\": %d, \"head_dim\": %d, \"num_hidden_layers\": %d, \"tie_word_embeddings\": true, \"latent_dim\": %d}",
             V, H, FF, NH, NKV, D, L, LAT);
    gguf_set_val_str(g, CONFIG_KEY, json);
    bool ok = gguf_write_to_file(g, path.c_str(), false);
    gguf_free(g);
    ggml_free(c);
    if (!ok) { printf("can't write %s\n", path.c_str()); exit(2); }
    return path;
}
// A GGUF with nothing in it: gf_load takes it, and a VAE load gets as far as its weight buffer
static std::string write_empty() {
    std::string    path = dir + "/empty.gguf";
    gguf_context * g    = gguf_init_empty();
    bool ok = gguf_write_to_file(g, path.c_str(), false);
    gguf_free(g);
    if (!ok) { printf("can't write %s\n", path.c_str()); exit(2); }
    return path;
}

// Weights made in memory, on the CPU backend
struct Weights {
    ggml_context *             ctx = nullptr;
    ggml_backend_buffer_t      buf = nullptr;
    std::vector<ggml_tensor *> all;
    ggml_tensor * t(int64_t a, int64_t b = 0, bool ones = false) {
        ggml_tensor * x = b ? ggml_new_tensor_2d(ctx, GGML_TYPE_F32, a, b) : ggml_new_tensor_1d(ctx, GGML_TYPE_F32, a);
        ggml_set_name(x, ones ? "norm" : "w");
        all.push_back(x);
        return x;
    }
    void begin() { ggml_init_params p = { 512 * ggml_tensor_overhead(), nullptr, true }; ctx = ggml_init(p); }
    void alloc() { buf = ggml_backend_alloc_ctx_tensors(ctx, cpu); for (ggml_tensor * x : all) fill(x, is_norm(x)); }
    ~Weights() { ggml_backend_buffer_free(buf); ggml_free(ctx); }
};
static ggml_backend_sched_t new_sched() {
    ggml_backend_t bs[1] = { cpu };
    return ggml_backend_sched_new(bs, nullptr, 1, 8192, false, true);
}

// --- the LM's weights and KV cache, at load ----------------------------------------------------------------------------

static int lm_weights() {   // qwen3-lm.h: the weights' buffer (its failure was ignored)
    std::string path = write_lm();
    Qwen3LM *   m    = new Qwen3LM();
    ctx_fails_in = 0;
#ifdef ACESTEP
    CHECK(throws_engine_failed([&] { qw3lm_load(m, path.c_str(), 64, 1); }));
#else
    CHECK(throws_engine_failed([&] { qw3lm_load(m, path.c_str(), {}); }));
#endif
    CHECK(g_backend_refs == 1 && !m->sched && !m->wctx.ctx);   // what it made is freed, its reference to the backend dropped
    delete m;
    ctx_fails_in = -1;
    m = new Qwen3LM();   // and with the memory there, it loads
#ifdef ACESTEP
    CHECK(qw3lm_load(m, path.c_str(), 64, 1));
#else
    CHECK(qw3lm_load(m, path.c_str(), {}));
#endif
    qw3lm_free(m);
    delete m;
    CHECK(g_backend_refs == 1);
    m = new Qwen3LM();   // no file: the load returns false, what it made freed
#ifdef ACESTEP
    CHECK(!qw3lm_load(m, (dir + "/none.gguf").c_str(), 64, 1));
#else
    CHECK(!qw3lm_load(m, (dir + "/none.gguf").c_str(), {}));
#endif
    CHECK(g_backend_refs == 1 && !m->sched);
    delete m;
    return 0;
}

#ifdef ACESTEP
static int lm_kv() {   // qwen3-lm.h: the KV cache, at load
    std::string path = write_lm();
    Qwen3LM *   m    = new Qwen3LM();
    ctx_fails_in = 1;   // the weights' buffer is had, the cache's isn't
    CHECK(throws_engine_failed([&] { qw3lm_load(m, path.c_str(), 64, 2); }));
    CHECK(g_backend_refs == 1 && !m->sched && !m->wctx.ctx && !m->kv_ctx && !m->kv_buf);
    delete m;
    return 0;
}
#else
static int lm_kv() {   // qwen3-lm.h: the KV cache, apart from the model: no sets left half made
    std::string path = write_lm();
    Qwen3LM *   m    = new Qwen3LM();
    CHECK(qw3lm_load(m, path.c_str(), {}));
    Qw3lmKvCache kv;
    qw3lm_kv_init(&kv, m->cfg, m->backend);
    kv.cfg.max_seq_len = 64;
    ctx_fails_in = 0;
    CHECK(!qw3lm_kv_sets(&kv, 2));
    CHECK(kv.n_sets == 0 && !kv.ctx && !kv.buf);
    CHECK(qw3lm_kv_sets(&kv, 1));   // asked again, it allocates, and the LM computes on it
    CHECK(kv.buf != nullptr);
    int   tok[2] = { 1, 2 };
    std::vector<float> lg(V);
    qw3lm_forward(m, &kv, tok, 2, 0, lg.data(), 0, V);
    CHECK(std::isfinite(lg[0]) && kv.pos[0] == 2);
    qw3lm_kv_free(&kv);
    qw3lm_free(m);
    delete m;
    return 0;
}

static int lm_kv_graph() {   // qwen3-lm.h: the decode graph over sets that a growth that failed freed, made again in the same place
    std::string path = write_lm();
    Qwen3LM *   m    = new Qwen3LM();
    CHECK(qw3lm_load(m, path.c_str(), {}));
    Qw3lmKvCache kv;
    qw3lm_kv_init(&kv, m->cfg, m->backend);
    kv.cfg.max_seq_len = 64;
    int toks[3] = { 3, 1, 4 }, t = 5, s = 0;
    std::vector<float> lg(V), before(V), after(V);
    same_place = true;
    CHECK(qw3lm_kv_sets(&kv, 1));
    qw3lm_forward(m, &kv, toks, 3, 0, lg.data(), 0, V);
    qw3lm_forward_batch(m, &kv, &t, &s, 1, before.data(), 0, V);   // the decode graph, over these sets
    ctx_fails_in = 0;
    CHECK(!qw3lm_kv_sets(&kv, 2));
    CHECK(qw3lm_kv_sets(&kv, 1));   // the sets again, their tensors where the first ones were, their memory not
    same_place = false;
    qw3lm_forward(m, &kv, toks, 3, 0, lg.data(), 0, V);
    qw3lm_forward_batch(m, &kv, &t, &s, 1, after.data(), 0, V);   // must read and write these, not the freed ones
    CHECK(after == before && std::isfinite(after[0]));
    qw3lm_kv_free(&kv);
    qw3lm_free(m);
    delete m;
    return 0;
}
#endif

// --- the LM's graphs, in a call: the model takes the next call -----------------------------------------------------------

struct LmPair {   // the one whose call fails, and one that never failed to compare with
    Qwen3LM * a = new Qwen3LM(), * r = new Qwen3LM();
#ifndef ACESTEP
    Qw3lmKvCache ka, kr;
#endif
    bool load(const std::string & path) {
#ifdef ACESTEP
        return qw3lm_load(a, path.c_str(), 64, 1) && qw3lm_load(r, path.c_str(), 64, 1);
#else
        if (!qw3lm_load(a, path.c_str(), {}) || !qw3lm_load(r, path.c_str(), {})) return false;
        qw3lm_kv_init(&ka, a->cfg, a->backend); ka.cfg.max_seq_len = 64;
        qw3lm_kv_init(&kr, r->cfg, r->backend); kr.cfg.max_seq_len = 64;
        return qw3lm_kv_sets(&ka, 1) && qw3lm_kv_sets(&kr, 1);
#endif
    }
#ifdef ACESTEP
    void prefill(Qwen3LM * m, const int * t, int n, float * lg) { qw3lm_forward(m, t, n, 0, lg); }
    void decode(Qwen3LM * m, const int * t, float * lg) { int s = 0; qw3lm_forward_batch(m, t, &s, 1, lg); }
    int  pos(Qwen3LM * m) { return m->kv_pos[0]; }
#else
    Qw3lmKvCache * kv(Qwen3LM * m) { return m == a ? &ka : &kr; }
    void prefill(Qwen3LM * m, const int * t, int n, float * lg) { qw3lm_forward(m, kv(m), t, n, 0, lg, 0, V); }
    void decode(Qwen3LM * m, const int * t, float * lg) { int s = 0; qw3lm_forward_batch(m, kv(m), t, &s, 1, lg, 0, V); }
    int  pos(Qwen3LM * m) { return kv(m)->pos[0]; }
#endif
    ~LmPair() {
#ifndef ACESTEP
        qw3lm_kv_free(&ka); qw3lm_kv_free(&kr);
#endif
        qw3lm_free(a); qw3lm_free(r); delete a; delete r;
    }
};

static int lm_forward() {   // qwen3-lm.h: the prefill graph
    LmPair p;
    CHECK(p.load(write_lm()));
    int toks[3] = { 3, 1, 4 };
    std::vector<float> la(V), lr(V);
    oom_graph = true;
    CHECK(throws_engine_failed([&] { p.prefill(p.a, toks, 3, la.data()); }));
    oom_graph = false;
    CHECK(p.pos(p.a) == 0);   // nothing written to the cache
    p.prefill(p.a, toks, 3, la.data());
    p.prefill(p.r, toks, 3, lr.data());
    CHECK(p.pos(p.a) == 3 && la == lr && std::isfinite(la[0]));
    int t = 5;   // and decodes after it as the other does
    p.decode(p.a, &t, la.data());
    p.decode(p.r, &t, lr.data());
    CHECK(la == lr);
    return 0;
}

static int lm_batch() {   // qwen3-lm.h: the batched decode graph
    LmPair p;
    CHECK(p.load(write_lm()));
    int toks[3] = { 3, 1, 4 };
    std::vector<float> la(V), lr(V);
    p.prefill(p.a, toks, 3, la.data());
    p.prefill(p.r, toks, 3, lr.data());
    int t = 5;
    oom_graph = true;
    CHECK(throws_engine_failed([&] { p.decode(p.a, &t, la.data()); }));
    oom_graph = false;
    CHECK(p.pos(p.a) == 3);
    for (int step = 0; step < 2; step++, t++) {   // built again, then replayed
        p.decode(p.a, &t, la.data());
        p.decode(p.r, &t, lr.data());
        CHECK(la == lr && std::isfinite(la[0]));
    }
    CHECK(p.pos(p.a) == 5);
    return 0;
}

// --- the VAE's weights, at load ----------------------------------------------------------------------------------------

template <typename M> static int vae_load(void (*load)(M *, const char *)) {
    std::string path = write_empty();
    M *         m    = new M();
    ctx_fails_in = 0;
    CHECK(throws_engine_failed([&] { load(m, path.c_str()); }));
    CHECK(g_backend_refs == 1 && !m->sched && !m->weight_ctx && !m->buf);
    delete m;
    ctx_fails_in = -1;   // the buffer had, a tensor the file hasn't got: what the load made is freed as well
    m = new M();
    CHECK(throws_engine_failed([&] { load(m, path.c_str()); }));
    CHECK(g_backend_refs == 1 && !m->sched && !m->weight_ctx && !m->buf);
    delete m;
    m = new M();   // no file: the load throws before it takes the backend, and its free gives back no reference
    CHECK(throws_engine_failed([&] { load(m, (dir + "/none.gguf").c_str()); }));
    CHECK(g_backend_refs == 1);
    delete m;
    return 0;
}
static int vae_dec_weights() { return vae_load<VAEGGML>(vae_ggml_load); }   // vae.h
static int vae_enc_weights() { return vae_load<VAEEncoder>(vae_enc_load); }   // vae-enc.h

// --- the store, around a load that throws: the model it made is deleted, no entry is left ----------------------------------

static int store_load(ModelKind kind, bool lm) {
    std::string  path = lm ? write_lm() : write_empty();
    ModelStore * st   = store_create(EVICT_STRICT);
    ModelKey     k    = {};
    k.kind = kind;
    k.path = path;
#ifdef ACESTEP
    k.max_seq   = 64;
    k.n_kv_sets = 1;
#endif
    auto require = [&]() -> void * {
        switch (kind) {
            case MODEL_LM: return store_require_lm(st, k);
#ifdef ACESTEP
            case MODEL_VAE_DEC: return store_require_vae_dec(st, k);
#else
            case MODEL_VAE: return store_require_vae(st, k);
#endif
            case MODEL_VAE_ENC: return store_require_vae_enc(st, k);
            default: return nullptr;
        }
    };
    ctx_fails_in = 0;
    CHECK(throws_engine_failed([&] { require(); }));
    CHECK(st->gpu.empty() && g_backend_refs == 1);
    ctx_fails_in = -1;
    if (lm) {   // and with the memory there, the same key loads
        void * m = require();
        CHECK(m != nullptr && st->gpu.size() == 1);
        store_release(st, m);
    }
    store_free(st);
    CHECK(g_backend_refs == 1);
    return 0;
}
static int store_lm() { return store_load(MODEL_LM, true); }
#ifdef ACESTEP
static int store_vae_dec() { return store_load(MODEL_VAE_DEC, false); }
#else
static int store_vae_dec() { return store_load(MODEL_VAE, false); }
#endif
static int store_vae_enc() { return store_load(MODEL_VAE_ENC, false); }

#ifndef ACESTEP
// --- the NAR's inputs, in a call: the model takes the next call ----------------------------------------------------------

static int nar_inputs() {   // nar.h: the buffer of a shape's inputs (its failure left the tensors of no memory as the cache)
    std::string path = write_lm();
    Yue2NAR *   n    = new Yue2NAR();
    CHECK(nar_load(n, path.c_str(), {}));
    Qw3lmKvCache kv;
    qw3lm_kv_init(&kv, n->cfg, n->backend);
    kv.cfg.max_seq_len = 64;
    CHECK(qw3lm_kv_sets(&kv, 1));
    std::vector<float> x(LAT * 5), before(LAT * 3), out(LAT * 5);
    for (float & v : x) v = rnd();
    CHECK(nar_velocity(n, &kv, x.data(), 3, 1, 4, 0, 0.5f, before.data()));
    ctx_fails_in = 0;   // another shape, whose inputs can't be had
    CHECK(!nar_velocity(n, &kv, x.data(), 5, 1, 4, 0, 0.5f, out.data()));
    CHECK(nar_velocity(n, &kv, x.data(), 3, 1, 4, 0, 0.5f, out.data()));   // the first shape again
    CHECK(std::equal(before.begin(), before.end(), out.begin()) && std::isfinite(out[0]));
    CHECK(nar_velocity(n, &kv, x.data(), 5, 1, 4, 0, 0.5f, out.data()));   // and the other, the memory there now
    qw3lm_kv_free(&kv);
    nar_free(n);
    delete n;
    return 0;
}
#endif

#ifdef ACESTEP
// --- the synth pipeline, around a load that throws in a task: the task's job is freed --------------------------------------

static void dit_config(gguf_context * g) {   // a tiny DiT's config, all its keys
    const char *   u[]  = { "acestep-dit.block_count", "acestep-dit.embedding_length", "acestep-dit.feed_forward_length",
                            "acestep-dit.attention.head_count", "acestep-dit.attention.head_count_kv",
                            "acestep-dit.attention.key_length", "acestep.in_channels", "acestep.audio_acoustic_hidden_dim",
                            "acestep.patch_size", "acestep.sliding_window" };
    const uint32_t uv[] = { 1, 16, 32, 2, 1, 8, 192, 64, 2, 128 };
    for (int i = 0; i < 10; i++) gguf_set_val_u32(g, u[i], uv[i]);
    gguf_set_val_f32(g, "acestep-dit.rope.freq_base", 1000000.0f);
    gguf_set_val_f32(g, "acestep-dit.attention.layer_norm_rms_epsilon", 1e-6f);
}
static std::string write_dit() {   // DiT metadata only: the config and the silence latent ace_synth_load reads
    std::string    path = dir + "/dit.gguf";
    gguf_context * g    = gguf_init_empty();
    dit_config(g);
    ggml_init_params p = { 15000 * 64 * sizeof(float) + 4096, nullptr, false };
    ggml_context *   c = ggml_init(p);
    ggml_tensor *    t = ggml_new_tensor_2d(c, GGML_TYPE_F32, 64, 15000);
    ggml_set_name(t, "silence_latent");
    memset(t->data, 0, ggml_nbytes(t));
    gguf_add_tensor(g, t);
    bool ok = gguf_write_to_file(g, path.c_str(), false);
    gguf_free(g);
    ggml_free(c);
    if (!ok) { printf("can't write %s\n", path.c_str()); exit(2); }
    return path;
}

static int synth_job() {   // pipeline-synth.cpp: the VAE encoder's load throws from inside the task, past its deletes
    std::string    dit = write_dit(), empty = write_empty();
    ModelStore *   st  = store_create(EVICT_STRICT);
    AceSynthParams sp;
    ace_synth_default_params(&sp);
    sp.text_encoder_path = empty.c_str();
    sp.dit_path          = dit.c_str();
    sp.vae_path          = empty.c_str();
    AceSynth * sy        = ace_synth_load(st, &sp);
    CHECK(sy != nullptr);
    AceRequest req;
    request_init(&req);
    std::vector<float> ref(2 * 4800, 0.0f);   // reference audio: its encode wants the VAE encoder
    ctx_fails_in = 0;
    CHECK(throws_engine_failed([&] {
        ace_synth_job_run_dit(sy, &req, nullptr, 0, nullptr, 0, ref.data(), 4800, nullptr, 0, 1, nullptr, nullptr);
    }));
    ctx_fails_in = -1;
    CHECK(st->gpu.empty());
    ace_synth_free(sy);
    store_free(st);
    CHECK(g_backend_refs == 1);
    return 0;
}

// --- the text encoder's and the condition encoder's graphs, in a call ---------------------------------------------------

static int text_enc(bool lookup) {   // qwen3-enc.h: the forward's graph, or the embedding lookup's
    Qwen3GGML m = {};
    m.cfg = { H, FF, NH, NKV, D, L, 1000000.0f, 1e-6f, true };
    Weights w;
    w.begin();
    m.embed_tokens = w.t(H, V);
    m.final_norm   = w.t(H, 0, true);
    for (int i = 0; i < L; i++) layer_tensors(w.ctx, &m.layers[i], H, FF, NH, NKV, D, "l" + std::to_string(i), &w.all);
    w.alloc();
    m.backend = m.cpu_backend = cpu;
    m.sched   = new_sched();
    int toks[4] = { 1, 7, 2, 9 };
    std::vector<float> before(H * 4), out(H * 4);
    auto call = [&](float * o) { if (lookup) qwen3_embed_lookup(&m, toks, 4, o); else qwen3_forward(&m, toks, 4, o); };
    call(before.data());
    oom_graph = true;
    CHECK(throws_engine_failed([&] { call(out.data()); }));
    oom_graph = false;
    call(out.data());
    CHECK(out == before && std::isfinite(out[0]));
    ggml_backend_sched_free(m.sched);
    return 0;
}
static int text_enc_forward() { return text_enc(false); }
static int text_enc_embed() { return text_enc(true); }

static int cond_enc() {   // cond-enc.h: the condition encoder's graph (its width is fixed: 1024 in, 2048 out)
    const int HC = 2048;
    CondGGML  m  = {};
    m.lyric_cfg  = { HC, 8, 1, 1, D, 2, 1000000.0f, 1e-6f, false };
    Weights w;
    w.begin();
    m.lyric_embed_w = w.t(1024, HC);
    m.lyric_embed_b = w.t(HC);
    m.lyric_norm    = w.t(HC, 0, true);
    m.text_proj_w   = w.t(1024, HC);
    for (int i = 0; i < 2; i++) layer_tensors(w.ctx, &m.lyric_layers[i], HC, 8, 1, 1, D, "l" + std::to_string(i), &w.all);
    w.alloc();
    m.backend = m.cpu_backend = cpu;
    m.sched   = new_sched();
    std::vector<float> text(1024 * 2), lyric(1024 * 3), before, out;
    for (float & x : text) x = rnd();
    for (float & x : lyric) x = rnd();
    int S = 0;
    cond_ggml_forward(&m, text.data(), 2, lyric.data(), 3, nullptr, 0, before, &S);
    oom_graph = true;
    CHECK(throws_engine_failed([&] { cond_ggml_forward(&m, text.data(), 2, lyric.data(), 3, nullptr, 0, out, &S); }));
    oom_graph = false;
    cond_ggml_forward(&m, text.data(), 2, lyric.data(), 3, nullptr, 0, out, &S);
    CHECK(S == 5 && out == before && std::isfinite(out[0]));
    ggml_backend_sched_free(m.sched);
    return 0;
}
#endif

// --- the other models' loads: their weights that don't fit, or a tensor their file hasn't got ------------------------------

// A made-up model file: its metadata, and its tensors (F32, [a] or [a, b]), the one named drop left out
struct Tn {
    std::string name;
    int64_t     a = 8, b = 8;
};
static std::string write_model(const std::string & file, const std::vector<Tn> & ts, const std::function<void(gguf_context *)> & kv,
                               const std::string & drop = "") {
    std::string path  = dir + "/" + file;
    size_t      bytes = 4096;
    for (const Tn & t : ts) bytes += ggml_tensor_overhead() + 4 * t.a * (t.b ? t.b : 1) + 64;
    ggml_init_params p = { bytes, nullptr, false };
    ggml_context *   c = ggml_init(p);
    gguf_context *   g = gguf_init_empty();
    if (kv) kv(g);
    for (const Tn & t : ts) {
        if (t.name == drop) continue;
        ggml_tensor * x = t.b ? ggml_new_tensor_2d(c, GGML_TYPE_F32, t.a, t.b) : ggml_new_tensor_1d(c, GGML_TYPE_F32, t.a);
        ggml_set_name(x, short_name(t.name.c_str()).c_str());
        fill(x, false);
        gguf_add_tensor(g, x);
    }
    bool ok = gguf_write_to_file(g, path.c_str(), false);
    gguf_free(g);
    ggml_free(c);
    if (!ok) { printf("can't write %s\n", path.c_str()); exit(2); }
    return path;
}
static void add(std::vector<Tn> * ts, const std::string & prefix, const std::vector<const char *> & names) {
    for (const char * n : names) ts->push_back({ prefix + n });
}

// A load that fails frees what it made: its reference to the backend, its scheduler, its weights (LeakSanitizer the rest:
// the GGUF it had open, the struct the store made). First its weights don't fit (it returns false), at each allocation in
// fits; then a tensor is missing (it throws); then the good file loads, and its free gives back all it took.
template <typename M, typename Load>
static int load_fails(Load load, void (*free_m)(M *), const std::string & good, const std::string & missing,
                      std::vector<int> fits = { 0 }) {
    for (int f : fits) {
        M * m = new M();
        ctx_fails_in = f;
        CHECK(!load(m, good.c_str()));
        ctx_fails_in = -1;
        CHECK(g_backend_refs == 1 && !m->sched && !m->wctx.ctx);
        delete m;
    }
    M * m = new M();
    CHECK(throws_engine_failed([&] { load(m, missing.c_str()); }));
    CHECK(g_backend_refs == 1 && !m->sched && !m->wctx.ctx);
    delete m;
    m = new M();
    CHECK(load(m, good.c_str()));
    free_m(m);
    delete m;
    CHECK(g_backend_refs == 1);
    return 0;
}

// The same through the store: a load that throws leaves no entry and deletes the struct, one that returns false leaves no
// entry, and the good file loads after them
template <typename M>
static int store_fails(M * (*require)(ModelStore *, const ModelKey &), ModelKind kind, const std::string & good,
                       const std::string & missing) {
    ModelStore * st = store_create(EVICT_STRICT);
    ModelKey     k  = {};
    k.kind = kind;
    k.path = missing;
    CHECK(throws_engine_failed([&] { require(st, k); }));
    CHECK(st->gpu.empty() && g_backend_refs == 1);
    k.path       = good;
    ctx_fails_in = 0;
    CHECK(require(st, k) == nullptr);
    ctx_fails_in = -1;
    CHECK(st->gpu.empty() && g_backend_refs == 1);
    M * m = require(st, k);
    CHECK(m != nullptr && st->gpu.size() == 1);
    store_release(st, m);
    store_free(st);
    CHECK(g_backend_refs == 1);
    return 0;
}

#ifdef ACESTEP
static const std::vector<const char *> QWEN3_LAYER = {
    ".input_layernorm.weight", ".post_attention_layernorm.weight", ".self_attn.q_proj.weight", ".self_attn.k_proj.weight",
    ".self_attn.v_proj.weight", ".self_attn.o_proj.weight", ".self_attn.q_norm.weight", ".self_attn.k_norm.weight",
    ".mlp.gate_proj.weight", ".mlp.up_proj.weight", ".mlp.down_proj.weight"
};
static void qwen3_layers(std::vector<Tn> * ts, const std::string & prefix, int n) {
    for (int i = 0; i < n; i++) add(ts, prefix + std::to_string(i), QWEN3_LAYER);
}

static int load_text_enc() {   // qwen3-enc.h: the text encoder (28 layers, its config fixed)
    std::vector<Tn> ts = { { "embed_tokens.weight" }, { "norm.weight", 8, 0 } };
    qwen3_layers(&ts, "layers.", 28);
    std::string good = write_model("te.gguf", ts, nullptr), missing = write_model("te-short.gguf", ts, nullptr, ts.back().name);
    auto load = [](Qwen3GGML * m, const char * p) { return qwen3_load_text_encoder(m, p); };
    if (load_fails<Qwen3GGML>(load, qwen3_free, good, missing)) return 1;
    return store_fails(store_require_text_enc, MODEL_TEXT_ENC, good, missing);
}

static int load_cond_enc() {   // cond-enc.h: the condition encoder (8 lyric layers, 4 timbre ones)
    std::vector<Tn> ts;
    for (const char * e : { "encoder.lyric_encoder.", "encoder.timbre_encoder." }) {
        add(&ts, e, { "embed_tokens.weight", "embed_tokens.bias", "norm.weight" });
        qwen3_layers(&ts, std::string(e) + "layers.", e[8] == 'l' ? 8 : 4);
    }
    add(&ts, "", { "encoder.text_projector.weight", "null_condition_emb" });
    std::string good = write_model("cond.gguf", ts, nullptr), missing = write_model("cond-short.gguf", ts, nullptr, "null_condition_emb");
    auto load = [](CondGGML * m, const char * p) { return cond_ggml_load(m, p); };
    if (load_fails<CondGGML>(load, cond_ggml_free, good, missing)) return 1;
    return store_fails(store_require_cond_enc, MODEL_COND_ENC, good, missing);
}

static int load_dit() {   // dit.h: the DiT (one layer, write_dit's config)
    std::vector<Tn> ts;
    for (const char * e : { "decoder.time_embed.", "decoder.time_embed_r." })
        add(&ts, e, { "linear_1.weight", "linear_1.bias", "linear_2.weight", "linear_2.bias", "time_proj.weight", "time_proj.bias" });
    ts.push_back({ "decoder.proj_in.1.weight", 192 * 2, 16 });   // read whole, as [H, in_channels, patch]
    add(&ts, "decoder.", { "proj_in.1.bias", "condition_embedder.weight", "condition_embedder.bias" });
    add(&ts, "decoder.layers.0.", { "self_attn_norm.weight", "self_attn.q_proj.weight", "self_attn.k_proj.weight",
                                    "self_attn.v_proj.weight", "self_attn.o_proj.weight", "self_attn.q_norm.weight",
                                    "self_attn.k_norm.weight", "cross_attn_norm.weight", "cross_attn.q_proj.weight",
                                    "cross_attn.k_proj.weight", "cross_attn.v_proj.weight", "cross_attn.o_proj.weight",
                                    "cross_attn.q_norm.weight", "cross_attn.k_norm.weight", "mlp_norm.weight",
                                    "mlp.gate_proj.weight", "mlp.up_proj.weight", "mlp.down_proj.weight", "scale_shift_table" });
    add(&ts, "decoder.", { "norm_out.weight", "scale_shift_table" });
    ts.push_back({ "decoder.proj_out.1.weight", 64 * 2, 16 });   // read whole, as [H, out_channels, patch]
    ts.push_back({ "decoder.proj_out.1.bias" });
    std::string good = write_model("dit.gguf", ts, dit_config), missing = write_model("dit-short.gguf", ts, dit_config, ts.back().name);
    auto load = [](DiTGGML * m, const char * p) { return dit_ggml_load(m, p); };
    if (load_fails<DiTGGML>(load, dit_ggml_free, good, missing)) return 1;
    return store_fails(store_require_dit, MODEL_DIT, good, missing);
}

static std::vector<Tn> fsq_tensors() {   // the FSQ tokenizer's and detokenizer's, of the DiT's file
    std::vector<Tn> ts;
    add(&ts, "tokenizer.", { "audio_acoustic_proj.weight", "audio_acoustic_proj.bias", "attention_pooler.embed_tokens.weight",
                             "attention_pooler.embed_tokens.bias", "attention_pooler.special_token",
                             "attention_pooler.norm.weight", "quantizer.project_in.weight", "quantizer.project_in.bias",
                             "quantizer.project_out.weight", "quantizer.project_out.bias" });
    qwen3_layers(&ts, "tokenizer.attention_pooler.layers.", 2);
    add(&ts, "detokenizer.", { "embed_tokens.weight", "embed_tokens.bias", "norm.weight", "proj_out.weight", "proj_out.bias",
                               "special_tokens" });
    qwen3_layers(&ts, "detokenizer.layers.", 2);
    return ts;
}

static int load_fsq_tok() {   // fsq-tok.h: the FSQ tokenizer
    std::vector<Tn> ts   = fsq_tensors();
    std::string     good = write_model("fsq.gguf", ts, nullptr);
    std::string missing  = write_model("fsq-short.gguf", ts, nullptr, "tokenizer.attention_pooler.layers.1.mlp.down_proj.weight");
    auto load = [](TokGGML * m, const char * p) { return tok_ggml_load(m, p); };
    if (load_fails<TokGGML>(load, tok_ggml_free, good, missing)) return 1;
    return store_fails(store_require_fsq_tok, MODEL_FSQ_TOK, good, missing);
}

static int load_fsq_detok() {   // fsq-detok.h: the FSQ detokenizer
    std::vector<Tn> ts   = fsq_tensors();
    std::string     good = write_model("fsq.gguf", ts, nullptr);
    std::string missing  = write_model("fsq-short.gguf", ts, nullptr, "detokenizer.layers.1.mlp.down_proj.weight");
    auto load = [](DetokGGML * m, const char * p) { return detok_ggml_load(m, p); };
    if (load_fails<DetokGGML>(load, detok_ggml_free, good, missing)) return 1;
    return store_fails(store_require_fsq_detok, MODEL_FSQ_DETOK, good, missing);
}
#else
static int load_nar() {   // nar.h: the NAR half of the LM's file
    std::string good = write_lm(), missing = write_lm("time_embedder.mlp.2.bias");
    auto load = [](Yue2NAR * m, const char * p) { return nar_load(m, p, {}); };
    if (load_fails<Yue2NAR>(load, nar_free, good, missing)) return 1;
    return store_fails(store_require_nar, MODEL_NAR, good, missing);
}

// MERT (one conformer layer, one ConvNeXt block), as the file beside a head built on it: <dir>/MERT-T.gguf for x/MERT
static std::string write_mert(const std::string & drop = "") {
    std::vector<Tn> ts = { { "feature_extractor.spectrogram.window", 8, 0 }, { "feature_extractor.mel_scale.fb", 5 * 2, 0 },
                           { "feature_extractor.mel_mean", 2, 0 }, { "feature_extractor.mel_std", 2, 0 } };
    add(&ts, "subsampling_module.0.convnext_layers.0.",
        { "depthwise_block.1.weight", "depthwise_block.1.bias", "pointwise_block.0.weight", "pointwise_block.0.bias",
          "pointwise_block.1.weight", "pointwise_block.1.bias", "pointwise_block.3.weight", "pointwise_block.3.bias",
          "pointwise_block.4.weight", "pointwise_block.4.bias" });
    for (const char * s : { "subsampling_module.1.", "subsampling_module.2." })
        add(&ts, s, { "resampling_layer.0.weight", "resampling_layer.0.bias", "resampling_layer.2.weight", "resampling_layer.2.bias" });
    add(&ts, "layers.0.",
        { "ffn1_layer_norm.weight", "ffn1_layer_norm.bias", "ffn1.w_1.weight", "ffn1.w_1.bias", "ffn1.w_2.weight", "ffn1.w_2.bias",
          "attn_layer_norm.weight", "attn_layer_norm.bias", "attn.query_proj.weight", "attn.query_proj.bias",
          "attn.key_proj.weight", "attn.key_proj.bias", "attn.value_proj.weight", "attn.value_proj.bias",
          "attn.out_proj.weight", "attn.out_proj.bias", "conv_module.layer_norm.weight", "conv_module.layer_norm.bias",
          "conv_module.conv_block.1.weight", "conv_module.conv_block.3.weight", "conv_module.conv_block.4.1.weight",
          "conv_module.conv_block.4.1.bias", "conv_module.conv_block.6.weight", "ffn2_layer_norm.weight",
          "ffn2_layer_norm.bias", "ffn2.w_1.weight", "ffn2.w_1.bias", "ffn2.w_2.weight", "ffn2.w_2.bias",
          "final_layer_norm.weight", "final_layer_norm.bias" });
    auto kv = [](gguf_context * g) {
        gguf_set_val_str(g, "mert2.config_json",
                         "{\"n_fft\": 8, \"hop_length\": 4, \"win_length\": 8, \"num_mel_bins\": 2, \"subsampling_channels\": [8, 8, 8], "
                         "\"subsampling_depths\": [1, 0, 0], \"subsampling_layer_norm_eps\": 1e-6, \"hidden_size\": 8, "
                         "\"intermediate_size\": 16, \"num_hidden_layers\": 1, \"num_attention_heads\": 2, "
                         "\"conv_depthwise_kernel_size\": 3, \"layer_norm_eps\": 1e-5, \"rotary_embedding_base\": 10000, "
                         "\"inputs_to_logits_ratio\": 960, \"sampling_rate\": 24000}");
    };
    return write_model(drop.empty() ? "MERT-T.gguf" : "MERT-short.gguf", ts, kv, drop);
}

static int load_mert() {   // mert.h: MERT, onto the backend of the head that loads it (it holds no reference of its own)
    std::string good = write_mert(), missing = write_mert("layers.0.final_layer_norm.bias");
    Mert * m = new Mert();
    ctx_fails_in = 0;
    CHECK(!mert_load(m, good, cpu, {}));
    ctx_fails_in = -1;
    CHECK(!m->wctx.ctx);
    delete m;
    m = new Mert();
    CHECK(throws_engine_failed([&] { mert_load(m, missing, cpu, {}); }));
    CHECK(!m->wctx.ctx);
    delete m;
    m = new Mert();
    CHECK(mert_load(m, good, cpu, {}));
    mert_free(m);
    delete m;
    return 0;
}

// A head on MERT: its weights that don't fit are MERT's (the first allocation) or its own (the second)
static int load_atok() {   // audio-tokenizer.h: the audio tokenizer
    write_mert();
    std::vector<Tn> ts;
    add(&ts, "", { "inp.weight", "inp.bias", "pos", "norm.weight", "norm.bias", "head.weight", "head.bias" });
    add(&ts, "enc.layers.0.", { "self_attn.in_proj_weight", "self_attn.in_proj_bias", "self_attn.out_proj.weight",
                                "self_attn.out_proj.bias", "norm1.weight", "norm1.bias", "norm2.weight", "norm2.bias",
                                "linear1.weight", "linear1.bias", "linear2.weight", "linear2.bias" });
    auto kv = [](gguf_context * g) {
        gguf_set_val_str(g, "yue2-tokenizer.config_json",
                         "{\"mert_layer\": 0, \"chunk_seconds\": 1, \"frame_rate\": 25, \"window\": 4, \"hidden_size\": 8, "
                         "\"num_hidden_layers\": 1, \"num_attention_heads\": 2, \"intermediate_size\": 16, \"vocab_size\": 8, "
                         "\"layer_norm_eps\": 1e-5, \"instance_norm_eps\": 1e-5, \"base_model_name_or_path\": \"x/MERT\"}");
    };
    std::string good = write_model("atok-T.gguf", ts, kv), missing = write_model("atok2-T.gguf", ts, kv, ts.back().name);
    auto load = [](AudioTokenizer * m, const char * p) { return atok_load(m, p); };
    if (load_fails<AudioTokenizer>(load, atok_free, good, missing, { 0, 1 })) return 1;
    return store_fails(store_require_atok, MODEL_ATOK, good, missing);
}

static int load_ss2() {   // sheetsage.h: SheetSage (one decoder layer, no LoRA terms)
    write_mert();
    std::vector<Tn> ts;
    add(&ts, "", { "layer_weight", "encoder_projection.weight", "encoder_projection.bias", "token_embedding.weight",
                   "decoder.embed_positions.weight", "decoder.layernorm_embedding.weight", "decoder.layernorm_embedding.bias" });
    for (const char * a : { "self_attn.", "encoder_attn." })
        for (const char * w : { "q_proj.", "k_proj.", "v_proj.", "out_proj." })
            for (const char * x : { "weight", "bias" }) ts.push_back({ std::string("decoder.layers.0.") + a + w + x });
    add(&ts, "decoder.layers.0.", { "self_attn_layer_norm.weight", "self_attn_layer_norm.bias", "encoder_attn_layer_norm.weight",
                                    "encoder_attn_layer_norm.bias", "fc1.weight", "fc1.bias", "fc2.weight", "fc2.bias",
                                    "final_layer_norm.weight", "final_layer_norm.bias" });
    auto kv = [](gguf_context * g) {
        gguf_set_val_str(g, "sheetsage2.config_json",
                         "{\"hidden_size\": 8, \"intermediate_size\": 16, \"decoder_layers\": 1, \"num_attention_heads\": 2, "
                         "\"vocab_size\": 8, \"max_output_seq_len\": 4, \"input_audio_length\": 300, \"time_hz\": 25, "
                         "\"lora_alpha\": 1, \"lora_rank\": 1, \"sampling_rate\": 24000, \"base_model_name_or_path\": \"x/MERT\"}");
        std::string r;
        for (const char * k : { "prompt", "subbeat_shift", "time", "meter", "eighth_position", "structure", "key", "majmin_chord",
                                "full_chord", "pitch", "duration" })
            r += std::string(r.empty() ? "" : ", ") + "\"" + k + "\": [0, 1]";
        std::string t = "{\"n_tokens\": 8, \"pad\": 0, \"sos\": 1, \"eos\": 2, \"out\": 3, \"ranges\": {" + r + "}";
        for (const char * k : { "prompts", "structures", "majmin_chords", "full_chords", "full_chords_abc", "keys", "keys_abc",
                                "meters", "duration_templates", "duration_boundaries" })
            t += std::string(", \"") + k + "\": []";
        gguf_set_val_str(g, "sheetsage2.tokenizer_json", (t + "}").c_str());
    };
    std::string good = write_model("ss2-T.gguf", ts, kv), missing = write_model("ss2b-T.gguf", ts, kv, ts.back().name);
    auto load = [](SheetSage2 * m, const char * p) { return ss2_load(m, p); };
    if (load_fails<SheetSage2>(load, ss2_free, good, missing, { 0, 1 })) return 1;
    return store_fails(store_require_ss2, MODEL_SS2, good, missing);
}
#endif

static const struct { const char * name; int (*run)(); } tests[] = {
    { "lm_weights", lm_weights }, { "lm_kv", lm_kv }, { "lm_forward", lm_forward }, { "lm_batch", lm_batch },
    { "vae_dec_weights", vae_dec_weights }, { "vae_enc_weights", vae_enc_weights },
    { "store_lm", store_lm }, { "store_vae_dec", store_vae_dec }, { "store_vae_enc", store_vae_enc },
#ifdef ACESTEP
    { "text_enc_forward", text_enc_forward }, { "text_enc_embed", text_enc_embed }, { "cond_enc", cond_enc },
    { "synth_job", synth_job },
    { "load_text_enc", load_text_enc }, { "load_cond_enc", load_cond_enc }, { "load_dit", load_dit },
    { "load_fsq_tok", load_fsq_tok }, { "load_fsq_detok", load_fsq_detok },
#else
    { "lm_kv_graph", lm_kv_graph }, { "nar_inputs", nar_inputs },
    { "load_nar", load_nar }, { "load_mert", load_mert }, { "load_atok", load_atok }, { "load_ss2", load_ss2 },
#endif
};

int main(int argc, char ** argv) {
    if (argc < 3) { for (auto & t : tests) printf("%s\n", t.name); return 0; }
    setvbuf(stdout, nullptr, _IONBF, 0);   // what it printed is seen when LeakSanitizer ends the process
    dir = argv[2];
    cpu = ggml_backend_cpu_init();
    ggml_backend_cpu_set_n_threads(cpu, 2);
    g_backend_cache = { cpu, cpu, false };   // what backend_init hands every model: the test holds one reference
    g_backend_refs  = 1;
    for (auto & t : tests) {
        if (strcmp(t.name, argv[1]) != 0) continue;
        int rc = t.run();
        if (rc == 0) { backend_release(cpu, cpu); printf("ok\n"); }
        return rc;
    }
    printf("no test %s\n", argv[1]);
    return 2;
}
