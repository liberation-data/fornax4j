// The Vulkan submit budget (patch 0033, fornax4j#1014): runs long ops one graph each on the first Vulkan device and
// writes each output to <dir>/<case>.bin, so that submit_budget.sh can compare a run with no budget, byte for byte,
// against one whose small budget splits every op into pieces. It also reports, per case, what the backend logged
// (GGML_VK_SUBMIT_BUDGET_LOG): how many submissions it timed, the longest, how many pieces it split the op into, how many
// rates it learned, and how many submissions it set against work they didn't hold.
//   submit_budget_test <dir>                  every case
//   submit_budget_test <dir> storage_range    only a matmul whose A is over the device's storage buffer range
//   submit_budget_test --cpu-device           the index of the first CPU Vulkan device (llvmpipe), for
//                                             GGML_VK_VISIBLE_DEVICES; exits 1 with none
#include "ggml.h"
#include "ggml-alloc.h"
#include "ggml-backend.h"
#include "ggml-vulkan.h"

#include <vulkan/vulkan.h>

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <string>
#include <vector>

namespace {

struct heard {
    int submissions = 0;
    std::vector<double> ms;    // each timed submission's time
    std::vector<double> ratio; // each fully estimated one's time over the time predicted when it was read
    int untimed = 0;           // submissions not timed: every timing slot waited to be read
    int splits = 0;        // nodes the graph loop chose to split
    int not_split = 0;     // nodes an op declined to split
    int pieces = 0;        // pieces the ops reported
    int by_columns = 0;    // matmuls split by ranges of output columns (n)
    int learned = 0;       // rates the timed submissions updated
    int misattributed = 0; // submissions counted as fully estimated that took under 1% of their predicted time: the
                           // work counted in them was recorded in another
    int unpredicted = 0;   // submissions counted as fully estimated, predicted at nothing, that took 0.1 ms or more: the
                           // work recorded in them was counted in another
};
heard g_heard;

void on_log(ggml_log_level, const char * text, void *) {
    double ms, budget, predicted;
    unsigned parts;
    if (sscanf(text, "ggml_vulkan: submission took %lf ms", &ms) == 1) {
        g_heard.submissions++;
        g_heard.ms.push_back(ms);
        const bool estimated = sscanf(text, "ggml_vulkan: submission took %lf ms (budget %lf ms, predicted %lf ms", &ms,
                &budget, &predicted) == 3 && strstr(text, "not estimated") == nullptr;
        if (estimated && predicted > 0) {
            g_heard.ratio.push_back(ms / predicted);
        }
        if (estimated && predicted >= 10 && ms < predicted / 100) {
            g_heard.misattributed++;
            fputs(text, stderr);
        }
        if (estimated && predicted == 0 && ms >= 0.1) {
            g_heard.unpredicted++;
            fputs(text, stderr);
        }
    } else if (strstr(text, "submission not timed") != nullptr) {
        g_heard.untimed++;
    } else if (strstr(text, " rate ") != nullptr && strstr(text, "(measured ") != nullptr) {
        g_heard.learned++;
    } else if (strstr(text, "pieces") != nullptr && strstr(text, " predicted ") != nullptr) {
        g_heard.splits++;
    } else if (strstr(text, "not split") != nullptr) {
        g_heard.not_split++;
        fputs(text, stderr);
    } else if (strstr(text, "split into") != nullptr) {
        const char * p = strstr(text, "split into ") + strlen("split into ");
        if (sscanf(p, "%u", &parts) == 1) g_heard.pieces += (int)parts;
        unsigned n;
        unsigned long long columns;
        const char * c = strstr(text, " columns ");
        if (sscanf(text, "ggml_vulkan: matmul m=%*u n=%u", &n) == 1 && c != nullptr &&
                sscanf(c, " columns %llu", &columns) == 1 && columns < n) {
            g_heard.by_columns++;
        }
    }
}

// Deterministic values in [-1, 1)
void fill(std::vector<float> & v, uint32_t seed) {
    uint32_t x = seed * 2654435761u + 1;
    for (auto & f : v) {
        x = x * 1664525u + 1013904223u;
        f = (float)((x >> 8) & 0xFFFFFF) / (float)0x800000 - 1.0f;
    }
}

// The bytes of a tensor of this type holding these floats (quantised or converted on the CPU)
std::vector<uint8_t> encode(ggml_type type, const std::vector<float> & v, int64_t row) {
    std::vector<uint8_t> out(ggml_row_size(type, row) * (v.size() / row));
    if (type == GGML_TYPE_F32) {
        memcpy(out.data(), v.data(), out.size());
    } else if (type == GGML_TYPE_F16) {
        ggml_fp32_to_fp16_row(v.data(), (ggml_fp16_t *)out.data(), (int64_t)v.size());
    } else {
        ggml_quantize_chunk(type, v.data(), out.data(), 0, (int64_t)v.size() / row, row, nullptr);
    }
    return out;
}

ggml_backend_t g_backend;
std::string g_dir;
int g_failures = 0;

// One case: build(ctx) makes its input tensors and returns the output; each input is filled after allocation.
void run(const char * name, const std::function<ggml_tensor *(ggml_context *, std::vector<ggml_tensor *> &)> & build) {
    ggml_init_params params = { 64 * ggml_tensor_overhead() + ggml_graph_overhead(), nullptr, true };
    ggml_context * ctx = ggml_init(params);
    std::vector<ggml_tensor *> inputs;
    ggml_tensor * out = build(ctx, inputs);
    ggml_cgraph * gf = ggml_new_graph(ctx);
    ggml_build_forward_expand(gf, out);
    ggml_backend_buffer_t buf = ggml_backend_alloc_ctx_tensors(ctx, g_backend);
    if (buf == nullptr) {
        printf("FAILED: %s: could not allocate\n", name);
        g_failures++;
        ggml_free(ctx);
        return;
    }
    uint32_t seed = 1;
    for (ggml_tensor * t : inputs) {
        std::vector<float> v(ggml_nelements(t));
        fill(v, seed++);
        auto bytes = encode(t->type, v, t->ne[0]);
        ggml_backend_tensor_set(t, bytes.data(), 0, bytes.size());
    }
    // Twice: cold, sized by the rates earlier cases taught (another op's, for the first conv_3d), then warm, sized by
    // the rates this op's own pieces just taught. Each prints its line; both outputs must be the same.
    std::vector<uint8_t> cold;
    for (const char * pass : { "cold", "case" }) {
        g_heard = heard();
        if (ggml_backend_graph_compute(g_backend, gf) != GGML_STATUS_SUCCESS) {
            printf("FAILED: %s: compute\n", name);
            g_failures++;
        }
        ggml_backend_synchronize(g_backend);
        std::vector<uint8_t> result(ggml_nbytes(out));
        ggml_backend_tensor_get(out, result.data(), 0, result.size());
        std::vector<double> & t = g_heard.ms;
        std::sort(t.begin(), t.end());
        std::vector<double> & r = g_heard.ratio;
        std::sort(r.begin(), r.end());
        printf("%s %s submissions=%d max_ms=%.3f ratio_median=%.3f untimed=%d splits=%d pieces=%d not_split=%d "
               "by_columns=%d learned=%d misattributed=%d unpredicted=%d bytes=%zu\n", pass, name, g_heard.submissions,
               t.empty() ? 0.0 : t.back(), r.empty() ? 0.0 : r[r.size() / 2], g_heard.untimed, g_heard.splits,
               g_heard.pieces, g_heard.not_split, g_heard.by_columns, g_heard.learned, g_heard.misattributed,
               g_heard.unpredicted, result.size());
        if (!t.empty()) {   // each submission's time, for a failure's diagnosis
            printf("times %s %s", pass, name);
            for (double ms : t) printf(" %.2f", ms);
            printf("\n");
        }
        fflush(stdout);
        if (cold.empty()) {
            cold = std::move(result);
            continue;
        }
        if (result != cold) {
            printf("FAILED: %s: the warm run's output differs from the cold run's\n", name);
            g_failures++;
        }
        std::string path = g_dir + "/" + name + ".bin";
        FILE * f = fopen(path.c_str(), "wb");
        if (f == nullptr || fwrite(result.data(), 1, result.size(), f) != result.size()) {
            printf("FAILED: %s: could not write %s\n", name, path.c_str());
            g_failures++;
        }
        if (f) fclose(f);
    }
    ggml_backend_buffer_free(buf);
    ggml_free(ctx);
}

ggml_tensor * input(ggml_context * ctx, std::vector<ggml_tensor *> & in, ggml_type type, int64_t a, int64_t b, int64_t c = 1, int64_t d = 1) {
    ggml_tensor * t = ggml_new_tensor_4d(ctx, type, a, b, c, d);
    in.push_back(t);
    return t;
}

}  // namespace

// The index of the first CPU Vulkan device, as GGML_VK_VISIBLE_DEVICES counts them (vkEnumeratePhysicalDevices' order)
int cpu_device() {
    VkApplicationInfo app {};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.apiVersion = VK_API_VERSION_1_2;
    VkInstanceCreateInfo info {};
    info.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    info.pApplicationInfo = &app;
    VkInstance instance;
    if (vkCreateInstance(&info, nullptr, &instance) != VK_SUCCESS) {
        return -1;
    }
    uint32_t n = 0;
    vkEnumeratePhysicalDevices(instance, &n, nullptr);
    std::vector<VkPhysicalDevice> devices(n);
    vkEnumeratePhysicalDevices(instance, &n, devices.data());
    int found = -1;
    for (uint32_t i = 0; i < n && found < 0; i++) {
        VkPhysicalDeviceProperties props;
        vkGetPhysicalDeviceProperties(devices[i], &props);
        if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU) {
            found = (int)i;
        }
    }
    vkDestroyInstance(instance, nullptr);
    return found;
}

int main(int argc, char ** argv) {
    if (argc == 2 && strcmp(argv[1], "--cpu-device") == 0) {
        const int i = cpu_device();
        if (i < 0) {
            return 1;
        }
        printf("%d\n", i);
        return 0;
    }
    const bool storage_range = argc == 3 && strcmp(argv[2], "storage_range") == 0;
    if (argc != 2 && !storage_range) {
        fprintf(stderr, "usage: %s <output dir> [storage_range] | --cpu-device\n", argv[0]);
        return 2;
    }
    g_dir = argv[1];
    ggml_log_set(on_log, nullptr);
    if (ggml_backend_vk_get_device_count() < 1) {
        printf("FAILED: no Vulkan device\n");
        return 1;
    }
    g_backend = ggml_backend_vk_init(0);

    // mul_mat: weights [K, M] by activations [K, N] -> [M, N]
    auto mm = [](ggml_type wt, int64_t K, int64_t M, int64_t N, int64_t B) {
        return [=](ggml_context * ctx, std::vector<ggml_tensor *> & in) {
            ggml_tensor * w = input(ctx, in, wt, K, M, B);
            ggml_tensor * x = input(ctx, in, GGML_TYPE_F32, K, N, B);
            return ggml_mul_mat(ctx, w, x);
        };
    };
    if (storage_range) {
        // An A of 141 MB, over llvmpipe's 128 MB storage buffer range: ggml-vulkan records it as three matmuls over
        // ranges of its rows, which a budget splits each into pieces. 9 columns, one more than the mat-vec path takes.
        run("mul_mat_storage_range", mm(GGML_TYPE_F16, 64, 1100000, 9, 1));
        ggml_backend_free(g_backend);
        printf("%s\n", g_failures ? "FAILED" : "done");
        return g_failures ? 1 : 0;
    }
    run("mul_mat_f32", mm(GGML_TYPE_F32, 4096, 4096, 2048, 1));
    run("mul_mat_f16", mm(GGML_TYPE_F16, 4096, 4096, 4096, 1));
    run("mul_mat_q4_0", mm(GGML_TYPE_Q4_0, 4096, 4096, 4096, 1));
    run("mul_mat_q8_0_ragged", mm(GGML_TYPE_Q8_0, 4096, 6000, 4001, 1));   // tails that aren't whole tiles
    run("mul_mat_f16_batched", mm(GGML_TYPE_F16, 2048, 2048, 2048, 8));   // 4 ran under 5 ms on a fast run
    // One tile of output rows: split by ranges of output columns. f16 activations, to keep them small.
    run("mul_mat_f16_columns", [](ggml_context * ctx, std::vector<ggml_tensor *> & in) {
        ggml_tensor * w = input(ctx, in, GGML_TYPE_F16, 4096, 128);
        ggml_tensor * x = input(ctx, in, GGML_TYPE_F16, 4096, 65536);
        return ggml_mul_mat(ctx, w, x);
    });

    // conv_2d direct: kernel [3, 3, 256, 512], input [256, 256, 256, 1]: longer than the budget on ggml-vulkan's halo
    // kernel too (about 8 ms on a Radeon 8060S), which a device with cooperative matrices runs it on, split or not
    run("conv_2d", [](ggml_context * ctx, std::vector<ggml_tensor *> & in) {
        ggml_tensor * k = input(ctx, in, GGML_TYPE_F16, 3, 3, 256, 512);
        ggml_tensor * x = input(ctx, in, GGML_TYPE_F32, 256, 256, 256, 1);
        return ggml_conv_2d_direct(ctx, k, x, 1, 1, 1, 1, 1, 1);
    });

    // conv_2d of few output positions (64 x 64, under the 8K at which the halo kernel copies the filter): on the halo
    // kernel it reads the f16 filter in place, so each piece moves its filter window instead of copying it
    run("conv_2d_in_place", [](ggml_context * ctx, std::vector<ggml_tensor *> & in) {
        ggml_tensor * k = input(ctx, in, GGML_TYPE_F16, 3, 3, 2048, 2048);
        ggml_tensor * x = input(ctx, in, GGML_TYPE_F32, 64, 64, 2048, 1);
        return ggml_conv_2d_direct(ctx, k, x, 1, 1, 1, 1, 1, 1);
    });

    // conv_3d direct: kernel [3, 3, 3, 64 * 1024], input [64, 64, 8, 64]. It splits by whole channel tiles, so many
    // output channels for its length.
    run("conv_3d", [](ggml_context * ctx, std::vector<ggml_tensor *> & in) {
        ggml_tensor * k = input(ctx, in, GGML_TYPE_F16, 3, 3, 3, 64 * 1024);
        ggml_tensor * x = input(ctx, in, GGML_TYPE_F32, 64, 64, 8, 64);
        return ggml_conv_3d_direct(ctx, k, x, 1, 1, 1, 1, 1, 1, 1, 1, 1, 64, 1, 1024);
    });

    // im2col_3d alone, two batch items (64 input channels each): kernel [3, 3, 3, 64 * 64], input [64, 64, 32, 2 * 64]
    // -> f16 [64 * 27, 64, 64, 2 * 32]
    run("im2col_3d", [](ggml_context * ctx, std::vector<ggml_tensor *> & in) {
        ggml_tensor * k = input(ctx, in, GGML_TYPE_F16, 3, 3, 3, 64 * 64);
        ggml_tensor * x = input(ctx, in, GGML_TYPE_F32, 64, 64, 32, 2 * 64);
        return ggml_im2col_3d(ctx, k, x, 64, 1, 1, 1, 1, 1, 1, 1, 1, 1, GGML_TYPE_F16);
    });

    // The decode's shape in stable-diffusion.cpp with the direct conv off (#1012): im2col_3d, then one mul_mat over
    // every output position, at f32 precision.
    run("conv_3d_im2col", [](ggml_context * ctx, std::vector<ggml_tensor *> & in) {
        const int64_t IC = 128, OC = 128;
        ggml_tensor * w = input(ctx, in, GGML_TYPE_F16, 3, 3, 3, IC * OC);
        ggml_tensor * x = input(ctx, in, GGML_TYPE_F32, 64, 64, 24, IC);
        ggml_tensor * col = ggml_im2col_3d(ctx, w, x, IC, 1, 1, 1, 1, 1, 1, 1, 1, 1, w->type);
        ggml_tensor * y = ggml_mul_mat(ctx, ggml_reshape_2d(ctx, col, col->ne[0], col->ne[1] * col->ne[2] * col->ne[3]),
                                       ggml_reshape_2d(ctx, w, 27 * IC, OC));
        ggml_prec_set_acc(y, GGML_PREC_F32);
        return y;
    });

    ggml_backend_free(g_backend);
    printf("%s\n", g_failures ? "FAILED" : "done");
    return g_failures ? 1 : 0;
}
