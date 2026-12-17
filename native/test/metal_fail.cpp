// Tests llama.cpp patch 0019 (a failed Metal command buffer is seen) with ggml's own API and no model, against a ggml built
// with -DGGML_METAL_TEST_FAIL_NTH=n, which counts the nth command buffer of the process as failed. Built and run by
// metal_fail.sh, with the same n defined here. With n past the end (n > GRAPHS) nothing may fail:
//   (a) ggml_metal_failures() goes from 0 to 1 by the graph that commits the nth buffer (a graph commits one at least, so by
//       graph n), and is 1 as soon as that graph's compute has returned, as it waits for the buffers and their handlers;
//   (b) a graph computed after it fails (GGML_STATUS_FAILED), as the backend refuses every graph after a failure;
//   (c) a fresh backend afterwards computes correctly (the test hook fires once a process), and freeing the failed one
//       doesn't hang;
//   (d) with n past the end, every graph on two backends is computed correctly and the count stays 0.
// Off macOS (a syntax check only) it runs (d) on the CPU backend, with a count that never moves.
#include "ggml.h"
#include "ggml-alloc.h"
#include "ggml-backend.h"
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <vector>

#ifndef GGML_METAL_TEST_FAIL_NTH
#error "build with -DGGML_METAL_TEST_FAIL_NTH=n, as ggml was"
#endif

#ifdef __APPLE__
#include "ggml-metal.h"
extern "C" uint64_t ggml_metal_failures(void);   // ggml-metal-context.h (patch 0019); not in ggml's public headers
static ggml_backend_t make_backend() { return ggml_backend_metal_init(); }
#else
#include "ggml-cpu.h"
extern "C" uint64_t ggml_metal_failures(void) { return 0; }
static ggml_backend_t make_backend() { return ggml_backend_cpu_init(); }
#endif

// Patch 0024: after a failed compute, its thread refuses further work until the next call marks its start. Each run()
// is a call, marked as a shim marks one.
extern "C" bool fornax_compute_mark(void);
extern "C" void fornax_compute_restore(bool outer);
struct Call {
    const bool outer = fornax_compute_mark();
    ~Call() { fornax_compute_restore(outer); }
};

#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); exit(1); } } while (0)

static const int GRAPHS = 64;   // at most, in each part
static const int N = 4096;      // elements a tensor

struct Graph {
    ggml_context * ctx;
    ggml_cgraph * gf;
    ggml_tensor * a, * b, * z;
    ggml_backend_buffer_t buf;
};

// z = (a + b) * b + a, on the backend's own buffer
static Graph graph(ggml_backend_t be) {
    ggml_init_params p = {16 * ggml_tensor_overhead() + ggml_graph_overhead(), nullptr, true};
    Graph g;
    g.ctx = ggml_init(p);
    g.a = ggml_new_tensor_1d(g.ctx, GGML_TYPE_F32, N);
    g.b = ggml_new_tensor_1d(g.ctx, GGML_TYPE_F32, N);
    g.z = ggml_add(g.ctx, ggml_mul(g.ctx, ggml_add(g.ctx, g.a, g.b), g.b), g.a);
    g.gf = ggml_new_graph(g.ctx);
    ggml_build_forward_expand(g.gf, g.z);
    g.buf = ggml_backend_alloc_ctx_tensors(g.ctx, be);
    CHECK(g.buf);
    return g;
}

static void free_graph(Graph & g) {
    ggml_backend_buffer_free(g.buf);
    ggml_free(g.ctx);
}

// Computes the graph with inputs that depend on k; on success, *correct says whether z is right.
static ggml_status run(ggml_backend_t be, Graph & g, int k, bool * correct) {
    Call call;
    std::vector<float> a(N), b(N), z(N);
    for (int i = 0; i < N; i++) { a[i] = (float) k + 0.5f * (float) (i % 17); b[i] = 2.0f + (float) (i % 3); }
    ggml_backend_tensor_set(g.a, a.data(), 0, sizeof(float) * N);
    ggml_backend_tensor_set(g.b, b.data(), 0, sizeof(float) * N);
    const ggml_status st = ggml_backend_graph_compute(be, g.gf);   // waits: compute_async, then synchronize
    *correct = false;
    if (st != GGML_STATUS_SUCCESS) return st;
    ggml_backend_tensor_get(g.z, z.data(), 0, sizeof(float) * N);
    bool ok = true;
    for (int i = 0; i < N; i++) {
        const float want = (a[i] + b[i]) * b[i] + a[i];
        if (std::fabs(z[i] - want) > 1e-3f * std::fmax(1.0f, std::fabs(want))) ok = false;
    }
    *correct = ok;
    return st;
}

// Every graph succeeds and is right, and the count doesn't move.
static void all_good(ggml_backend_t be, int graphs, uint64_t failures) {
    Graph g = graph(be);
    for (int k = 1; k <= graphs; k++) {
        bool ok;
        CHECK(run(be, g, k, &ok) == GGML_STATUS_SUCCESS);
        CHECK(ok);
        CHECK(ggml_metal_failures() == failures);
    }
    free_graph(g);
}

int main() {
    const long nth = GGML_METAL_TEST_FAIL_NTH;
    ggml_backend_t be = make_backend();
    CHECK(be);
    CHECK(ggml_metal_failures() == 0);   // making a backend commits nothing that fails

    if (nth > GRAPHS) {   // (d)
        ggml_backend_t be2 = make_backend();
        CHECK(be2);
        all_good(be, GRAPHS, 0);
        all_good(be2, GRAPHS, 0);
        // and interleaved, a graph on each in turn
        Graph g1 = graph(be), g2 = graph(be2);
        for (int k = 1; k <= GRAPHS / 4; k++) {
            bool ok1, ok2;
            CHECK(run(be, g1, k, &ok1) == GGML_STATUS_SUCCESS && ok1);
            CHECK(run(be2, g2, k + 1000, &ok2) == GGML_STATUS_SUCCESS && ok2);
        }
        CHECK(ggml_metal_failures() == 0);
        free_graph(g1);
        free_graph(g2);
        ggml_backend_free(be2);
        ggml_backend_free(be);
        printf("ok: n=%ld past the end: %d graphs on each of two backends, all correct, no failure counted\n", nth, GRAPHS + GRAPHS / 4);
        return 0;
    }

    // (a)
    Graph g = graph(be);
    int seen_at = -1;
    ggml_status st_seen = GGML_STATUS_SUCCESS;
    for (int k = 1; k <= nth && seen_at < 0; k++) {
        bool ok;
        const ggml_status st = run(be, g, k, &ok);
        const uint64_t f = ggml_metal_failures();
        CHECK(f <= 1);
        if (f == 0) {
            CHECK(st == GGML_STATUS_SUCCESS);   // before the nth buffer, every graph is right
            CHECK(ok);
        } else {
            seen_at = k;
            st_seen = st;   // its own compute may report it or not (it is seen in the wait); its result isn't checked
        }
    }
    printf("n=%ld: the failure was counted by graph %d (its compute returned %d)\n", nth, seen_at, (int) st_seen);
    CHECK(seen_at > 0);   // by graph n at the latest

    // (b)
    for (int k = 0; k < 3; k++) {
        bool ok;
        CHECK(run(be, g, 100 + k, &ok) == GGML_STATUS_FAILED);
    }
    CHECK(ggml_metal_failures() == 1);   // refused graphs commit nothing
    ggml_backend_synchronize(be);        // returns, after a failure
    free_graph(g);
    ggml_backend_free(be);               // returns: no handler is left waiting

    // (c)
    ggml_backend_t fresh = make_backend();
    CHECK(fresh);
    all_good(fresh, 8, 1);
    ggml_backend_free(fresh);
    printf("ok: n=%ld: counted once, later graphs refused, a fresh backend computes correctly\n", nth);
    return 0;
}
