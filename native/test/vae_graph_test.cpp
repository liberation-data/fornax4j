// The VAE decoder's and encoder's graph context, when the next graph's malloc fails: forgotten, not freed again by the
// next call or by free. Under AddressSanitizer, CPU only; no model is loaded (the failure comes before any weight is read).
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cmath>
#include <string>
#include <vector>
#include "ggml.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "backend.h"
#include "gguf-weights.h"
static int fail_next = 0;
static void * test_malloc(size_t n) { if (fail_next) { fail_next = 0; return nullptr; } return std::malloc(n); }
#define malloc(n) test_malloc(n)
#include "vae-enc.h"
#undef malloc
#ifdef ONLY_ASAN   // leave it to AddressSanitizer to find the second free
#define STATE(c) (void) 0
#else
#define STATE(c) CHECK(c)
#endif
#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); return 1; } } while (0)
template <typename M> static void cached_graph(M & m, ggml_backend_t cpu) {   // a graph from an earlier call, of another length
    ggml_backend_t bs[1] = {cpu};
    m.sched = ggml_backend_sched_new(bs, nullptr, 1, 1024, false, true);
    size_t n = ggml_tensor_overhead() * 16;
    m.graph_buf = (uint8_t *) std::malloc(n);
    ggml_init_params p = {n, m.graph_buf, true};
    m.graph_ctx = ggml_init(p);
    m.graph_T = 5;
}
int main() {
    std::vector<float> in(64 * 16, 0.0f);
    for (int again = 0; again < 2; again++) {
        VAEGGML d; std::memset(&d, 0, sizeof d);
        cached_graph(d, ggml_backend_cpu_init());
        fail_next = 1; CHECK(vae_ggml_compute(&d, in.data(), 7) == -1); STATE(!d.graph_ctx && !d.graph_buf && d.graph_T == 0);
        if (again) { fail_next = 1; CHECK(vae_ggml_compute(&d, in.data(), 9) == -1); }   // it fails again, and frees nothing
        vae_ggml_free(&d);   // must not free the graph context a second time

        VAEEncoder e; std::memset(&e, 0, sizeof e);
        cached_graph(e, ggml_backend_cpu_init());
        fail_next = 1; CHECK(vae_enc_compute(&e, in.data(), 7) == -1); STATE(!e.graph_ctx && !e.graph_buf && e.graph_T == 0);
        if (again) { fail_next = 1; CHECK(vae_enc_compute(&e, in.data(), 9) == -1); }
        vae_enc_free(&e);
    }
    printf("ok\n");
    return 0;
}
