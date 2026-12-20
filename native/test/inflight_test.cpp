// The bound on Vulkan submissions in flight (stable-diffusion.cpp's patch 0034, fornax4j#1091): runs one graph of many
// submissions on the first Vulkan device, twice (the second reusing the backend's fences), and writes its output to
// <dir>/<case>.bin, so that inflight.sh can compare a bounded run, byte for byte, against an unbounded one. It reports
// what the backend logged (GGML_VK_SUBMIT_BUDGET_LOG): how many submissions it bounded, the most it found in flight
// just after one (each of its last submissions whose fence wasn't yet signalled), and the bound it named.
//   inflight_test <dir> chain   64 matmuls one after another (32 submissions with GGML_VK_MAX_NODES_PER_SUBMIT=1)
//   inflight_test <dir> split   one long matmul, which a small submit budget (0033) records in pieces, each submitted
//                              on its own
#include "ggml.h"
#include "ggml-alloc.h"
#include "ggml-backend.h"
#include "ggml-vulkan.h"

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

namespace {

struct heard {
    int bounded = 0;     // submissions logged with what was in flight
    unsigned most = 0;   // the most in flight just after one
    unsigned bound = 0;  // the bound each line named (the last)
    int pieces = 0;      // nodes the submit budget split
};
heard g_heard;

void on_log(ggml_log_level, const char * text, void *) {
    unsigned n, at_most;
    if (sscanf(text, "ggml_vulkan: %u in flight (at most %u)", &n, &at_most) == 2) {
        g_heard.bounded++;
        g_heard.most = n > g_heard.most ? n : g_heard.most;
        g_heard.bound = at_most;
    } else if (strstr(text, "split into") != nullptr) {
        g_heard.pieces++;
    } else if (strstr(text, "GGML_VK_MAX_INFLIGHT") != nullptr) {
        fputs(text, stdout);   // the warning for a value it ignored, which inflight.sh looks for
    }
}

// Deterministic values in [-1, 1), times scale
std::vector<float> values(size_t n, uint32_t seed, float scale) {
    std::vector<float> v(n);
    uint32_t x = seed * 2654435761u + 1;
    for (auto & f : v) {
        x = x * 1664525u + 1013904223u;
        f = ((float)((x >> 8) & 0xFFFFFF) / (float)0x800000 - 1.0f) * scale;
    }
    return v;
}

void set(ggml_tensor * t, const std::vector<float> & v) {
    if (t->type == GGML_TYPE_F16) {
        std::vector<ggml_fp16_t> h(v.size());
        ggml_fp32_to_fp16_row(v.data(), h.data(), (int64_t)v.size());
        ggml_backend_tensor_set(t, h.data(), 0, h.size() * sizeof(h[0]));
    } else {
        ggml_backend_tensor_set(t, v.data(), 0, v.size() * sizeof(float));
    }
}

}  // namespace

int main(int argc, char ** argv) {
    if (argc != 3 || (strcmp(argv[2], "chain") != 0 && strcmp(argv[2], "split") != 0)) {
        fprintf(stderr, "usage: %s <output dir> chain|split\n", argv[0]);
        return 2;
    }
    const std::string dir = argv[1], name = argv[2];
    ggml_log_set(on_log, nullptr);
    if (ggml_backend_vk_get_device_count() < 1) {
        printf("FAILED: no Vulkan device\n");
        return 1;
    }
    ggml_backend_t backend = ggml_backend_vk_init(0);

    ggml_init_params params = { 256 * ggml_tensor_overhead() + ggml_graph_overhead(), nullptr, true };
    ggml_context * ctx = ggml_init(params);
    std::vector<std::pair<ggml_tensor *, std::vector<float>>> inputs;
    ggml_tensor * out;
    if (name == "chain") {
        // y <- W y, 64 times: about a millisecond of GPU time each on a Radeon 8060S, far longer than recording one
        // takes, so that unbounded they queue up. W's values are scaled so y stays about the same size.
        const int64_t K = 2048, N = 512;
        ggml_tensor * w = ggml_new_tensor_2d(ctx, GGML_TYPE_F16, K, K);
        ggml_tensor * y = ggml_new_tensor_2d(ctx, GGML_TYPE_F32, K, N);
        inputs.push_back({ w, values(K * K, 1, 1.7f / 45.25f) });   // 45.25: sqrt(K)
        inputs.push_back({ y, values(K * N, 2, 1.0f) });
        for (int i = 0; i < 64; i++) {
            y = ggml_mul_mat(ctx, w, y);
        }
        out = y;
    } else {
        // f16 4096 x 4096 by 4096 columns: about 8 ms, which a 2 ms budget splits into pieces
        const int64_t K = 4096;
        ggml_tensor * w = ggml_new_tensor_2d(ctx, GGML_TYPE_F16, K, K);
        ggml_tensor * x = ggml_new_tensor_2d(ctx, GGML_TYPE_F32, K, K);
        inputs.push_back({ w, values(K * K, 3, 1.0f) });
        inputs.push_back({ x, values(K * K, 4, 1.0f) });
        out = ggml_mul_mat(ctx, w, x);
    }
    ggml_cgraph * gf = ggml_new_graph(ctx);
    ggml_build_forward_expand(gf, out);
    ggml_backend_buffer_t buf = ggml_backend_alloc_ctx_tensors(ctx, backend);
    if (buf == nullptr) {
        printf("FAILED: %s: could not allocate\n", name.c_str());
        return 1;
    }
    for (auto & [t, v] : inputs) {
        set(t, v);
    }

    int failures = 0;
    std::vector<uint8_t> first;
    for (const char * pass : { "cold", "case" }) {
        g_heard = heard();
        if (ggml_backend_graph_compute(backend, gf) != GGML_STATUS_SUCCESS) {
            printf("FAILED: %s: compute\n", name.c_str());
            failures++;
        }
        ggml_backend_synchronize(backend);
        std::vector<uint8_t> result(ggml_nbytes(out));
        ggml_backend_tensor_get(out, result.data(), 0, result.size());
        printf("%s %s bounded=%d most=%u bound=%u pieces=%d bytes=%zu\n", pass, name.c_str(), g_heard.bounded,
               g_heard.most, g_heard.bound, g_heard.pieces, result.size());
        fflush(stdout);
        if (first.empty()) {
            first = std::move(result);
            continue;
        }
        if (result != first) {
            printf("FAILED: %s: the second run's output differs from the first's\n", name.c_str());
            failures++;
        }
        const std::string path = dir + "/" + name + ".bin";
        FILE * f = fopen(path.c_str(), "wb");
        if (f == nullptr || fwrite(result.data(), 1, result.size(), f) != result.size()) {
            printf("FAILED: %s: could not write %s\n", name.c_str(), path.c_str());
            failures++;
        }
        if (f) fclose(f);
    }
    ggml_backend_buffer_free(buf);
    ggml_free(ctx);
    ggml_backend_free(backend);
    printf("%s\n", failures ? "FAILED" : "done");
    return failures ? 1 : 0;
}
