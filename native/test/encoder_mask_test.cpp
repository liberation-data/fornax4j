// The text encoder's causal mask at 46,341 tokens, the first length whose S * S passes INT_MAX: built in size_t, it must
// be whole, and right in the rows past int's reach. A one-layer encoder of random weights, tiny (H 16), on the CPU: the
// mask itself is the size, 4.3 GB on the host and as much in the graph. No model is loaded.
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>
#include "ggml.h"
#include "ggml-alloc.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "qwen3-enc.h"

#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); return 1; } } while (0)

static const int H = 16, FFN = 32, NH = 2, NKV = 1, D = 8, V = 4;

static unsigned seed = 1;
static float rnd() { seed = seed * 1664525u + 1013904223u; return ((seed >> 8) / 16777216.0f) - 0.5f; }

static ggml_tensor * weight(ggml_context * ctx, int64_t ne0, int64_t ne1) {
    return ne1 ? ggml_new_tensor_2d(ctx, GGML_TYPE_F32, ne0, ne1) : ggml_new_tensor_1d(ctx, GGML_TYPE_F32, ne0);
}

// hidden states of tokens, [H * S]
static std::vector<float> forward(Qwen3GGML * m, const std::vector<int> & tokens) {
    std::vector<float> out((size_t) H * tokens.size());
    qwen3_forward(m, tokens.data(), (int) tokens.size(), out.data());
    return out;
}

static bool row_equal(const std::vector<float> & a, const std::vector<float> & b, size_t row, float tol) {
    for (int h = 0; h < H; h++)
        if (!(std::fabs(a[row * H + h] - b[row * H + h]) <= tol)) return false;
    return true;
}

int main(int argc, char ** argv) {
    const int S = argc > 1 ? std::atoi(argv[1]) : 46341;
    ggml_backend_t cpu = ggml_backend_cpu_init();
    ggml_backend_cpu_set_n_threads(cpu, argc > 2 ? std::atoi(argv[2]) : 8);

    Qwen3GGML * m = new Qwen3GGML();
    m->cfg = { H, FFN, NH, NKV, D, 1, 1000000.0f, 1e-6f, true };
    m->backend = cpu;
    m->use_flash_attn = true;
    ggml_init_params wp = { 32 * ggml_tensor_overhead(), nullptr, true };
    ggml_context * wctx = ggml_init(wp);
    Qwen3Layer & ly = m->layers[0];
    ly.input_layernorm = weight(wctx, H, 0);
    ly.post_attn_layernorm = weight(wctx, H, 0);
    ly.q_proj = weight(wctx, H, NH * D);
    ly.k_proj = weight(wctx, H, NKV * D);
    ly.v_proj = weight(wctx, H, NKV * D);
    ly.o_proj = weight(wctx, NH * D, H);
    ly.q_norm = weight(wctx, D, 0);
    ly.k_norm = weight(wctx, D, 0);
    ly.gate_proj = weight(wctx, H, FFN);
    ly.up_proj = weight(wctx, H, FFN);
    ly.down_proj = weight(wctx, FFN, H);
    m->embed_tokens = weight(wctx, H, V);
    m->final_norm = weight(wctx, H, 0);
    ggml_backend_buffer_t wbuf = ggml_backend_alloc_ctx_tensors(wctx, cpu);
    CHECK(wbuf);
    for (ggml_tensor * t = ggml_get_first_tensor(wctx); t; t = ggml_get_next_tensor(wctx, t)) {
        std::vector<float> v(ggml_nelements(t));
        bool norm = ggml_n_dims(t) == 1;
        for (float & x : v) x = norm ? 1.0f : rnd() * 2.0f;
        ggml_backend_tensor_set(t, v.data(), 0, ggml_nbytes(t));
    }
    ggml_backend_t bs[1] = { cpu };
    m->sched = ggml_backend_sched_new(bs, nullptr, 1, 4096, false, true);

    std::vector<int> tokens(S);
    for (int i = 0; i < S; i++) tokens[i] = i % V;
    std::vector<float> a = forward(m, tokens);
    for (float x : a) CHECK(std::isfinite(x));

    // A token near the end changed: the rows before it can't see it (above the diagonal, -inf), the last row does (its
    // mask entry, at (S-1) * S + j, is past int's reach when S is 46,341 and j past 41,707).
    const int j = S - S / 32 - 1;
    std::vector<int> changed = tokens;
    changed[j] = (tokens[j] + 1) % V;
    std::vector<float> b = forward(m, changed);
    for (int i : { 0, j / 2, j - 1 }) CHECK(row_equal(a, b, i, 0.0f));
    CHECK(!row_equal(a, b, S - 1, 1e-6f));

    // The first rows, as a short run of the same tokens has them: the mask's start is the same.
    std::vector<int> head(tokens.begin(), tokens.begin() + 64);
    std::vector<float> c = forward(m, head);
    for (int i = 0; i < 64; i++) CHECK(row_equal(a, c, i, 1e-4f));

    ggml_backend_sched_free(m->sched);
    ggml_backend_buffer_free(wbuf);
    ggml_free(wctx);
    ggml_backend_free(cpu);
    delete m;
    printf("ok (%d tokens)\n", S);
    return 0;
}
