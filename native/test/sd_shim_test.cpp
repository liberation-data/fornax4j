// Tests fornax-sd/native/fornax_sd.cpp, the shim built into libstable-diffusion, on the CPU with no model: stubs for
// stable-diffusion.cpp's calls it wraps, and for the thread flag (patch 0029), the Metal count and the lost-device flag
// (0025) its guard reads. See sd_shim.sh.
#include "fornax_sd.h"

#include <sanitizer/lsan_interface.h>

#include <cstdio>
#include <cstring>
#include <stdexcept>
#include <string>

namespace {
int g_failures = 0;

void check(bool ok, const char * what) {
    printf("%s: %s\n", ok ? "ok" : "FAILED", what);
    if (!ok) g_failures++;
}

// What the next stubbed call does
enum class next { ok, flag, gpu, lose, throws, status, empty };
next g_next = next::ok;
int g_runs = 0, g_frees = 0, g_results = 0;
}  // namespace

// The guard's inputs, as the patches define them (failed_test.cpp's stubs)
uint64_t g_count = 0;
extern "C" uint64_t fornax_gpu_test_failures(void) { return g_count; }
static thread_local bool g_threw = false;
extern "C" bool fornax_compute_mark(void) { const bool outer = g_threw; g_threw = false; return outer; }
extern "C" void fornax_compute_restore(bool outer) { g_threw = outer; }
extern "C" bool fornax_compute_threw(void) { return g_threw; }
extern "C" const char * fornax_compute_cause(void) { return ""; }
static bool g_lost = false;
extern "C" bool fornax_compute_lost(void) { return g_lost; }

struct sd_ctx_t { int id; };
struct sd_upscaler { int id; };
struct sd_result { int id; };

static sd_ctx_t g_ctx{1};
static sd_upscaler g_upscaler{2};

static int act(sd_result_t ** out) {
    g_runs++;
    if (g_next == next::empty) return SD_STATUS_OK;  // OK, and nothing made
    if (out) { *out = new sd_result{g_runs}; g_results++; }  // a result is made, as a run that went wrong late makes one
    switch (g_next) {
        case next::flag: g_threw = true; return SD_STATUS_OK;  // the engine caught it and went on
        case next::gpu: g_count++; return SD_STATUS_OK;
        case next::lose: g_lost = true; return SD_STATUS_OK;   // zeros, returned as a success
        case next::throws: throw std::runtime_error("a request it couldn't take");
        case next::status: return SD_STATUS_INVALID_ARGUMENT;
        default: return SD_STATUS_OK;
    }
}

extern "C" {
const char * sd_get_last_error(void) { return "sd.cpp's own message"; }
sd_status_t sd_ctx_create(const sd_ctx_opt_t *, sd_ctx_t ** out) {
    if (g_next == next::status) return SD_STATUS_LOAD_FAILED;
    if (g_next == next::empty) return SD_STATUS_OK;  // OK, and no context
    if (g_next == next::throws) throw std::runtime_error("a model it couldn't read");
    if (g_next == next::flag) { g_threw = true; return SD_STATUS_LOAD_FAILED; }  // a compute of its failed part-way, which freed nothing
    *out = &g_ctx;
    return SD_STATUS_OK;
}
void sd_ctx_free(sd_ctx_t *) {
    g_frees++;
    if (g_next == next::flag) g_threw = true;  // its wait failed part-way
}
sd_status_t sd_generate_image(sd_ctx_t *, const sd_img_gen_opt_t *, sd_result_t ** out) { return (sd_status_t) act(out); }
sd_status_t sd_generate_video(sd_ctx_t *, const sd_vid_gen_opt_t *, sd_result_t ** out) { return (sd_status_t) act(out); }
sd_status_t sd_upscaler_create(const sd_upscaler_opt_t *, sd_upscaler_t ** out) {
    if (g_next == next::empty) return SD_STATUS_OK;
    *out = &g_upscaler; return SD_STATUS_OK; }
void sd_upscaler_free(sd_upscaler_t *) {
    g_frees++;
    if (g_next == next::flag) g_threw = true;
}
sd_status_t sd_upscale(sd_upscaler_t *, const sd_upscale_opt_t *, sd_result_t ** out) { return (sd_status_t) act(out); }
void sd_result_free(sd_result_t * r) { if (r) { g_results--; delete r; } }
}

static void reset() { g_next = next::ok; g_runs = g_frees = 0; g_lost = false; }

int main() {
    sd_result_t * r = nullptr;
    {
        reset();
        fornax_sd_ctx * h = nullptr;
        check(fornax_sd_ctx_create(nullptr, &h) == SD_STATUS_OK && h && fornax_sd_ctx_get(h) == &g_ctx, "a load gives a handle with its context");
        check(fornax_sd_generate_image(h, nullptr, &r) == SD_STATUS_OK && r, "a run that doesn't fail gives its result");
        sd_result_free(r);
        g_next = next::status;
        check(fornax_sd_generate_image(h, nullptr, &r) == SD_STATUS_INVALID_ARGUMENT && !r && g_results == 0,
              "sd.cpp's own failure is its status, and the result is freed");
        check(strcmp(fornax_sd_last_error(), "sd.cpp's own message") == 0, "with sd.cpp's message");
        g_next = next::throws;
        check(fornax_sd_generate_video(h, nullptr, &r) == SD_STATUS_GENERATION_FAILED && !r && g_results == 0,
              "an exception that isn't a compute's fails the run, no further");
        check(strcmp(fornax_sd_last_error(), "a request it couldn't take") == 0, "with the exception's message");
        g_next = next::ok;
        check(fornax_sd_generate_image(h, nullptr, &r) == SD_STATUS_OK, "and the next run goes on");
        sd_result_free(r);
        check(fornax_sd_ctx_free(h) == 0 && g_frees == 1, "a close frees the context");
    }
    for (next how : {next::flag, next::gpu}) {
        reset();
        fornax_sd_ctx * h = nullptr;
        fornax_sd_ctx_create(nullptr, &h);
        g_next = how;
        check(fornax_sd_generate_video(h, nullptr, &r) == FORNAX_SD_DEAD && !r && g_results == 0,
              how == next::flag ? "a compute that failed part-way fails the run, its result dropped"
                                : "so does a failed Metal command buffer");
        check(strstr(fornax_sd_last_error(), "failed part-way") != nullptr, "with the breaker's message, not sd.cpp's");
        g_next = next::ok;
        const int runs = g_runs;
        check(fornax_sd_generate_image(h, nullptr, &r) == FORNAX_SD_DEAD && g_runs == runs && !r,
              "and every later run is refused before it starts");
        check(fornax_sd_ctx_free(h) == 0 && g_frees == 1, "a failed model is freed when closed");
    }
    {
        reset();
        fornax_sd_ctx * h = nullptr;
        fornax_sd_ctx_create(nullptr, &h);
        g_next = next::flag;
        fornax_sd_generate_image(h, nullptr, &r);
        check(fornax_sd_ctx_free(h) == FORNAX_SD_DEAD && g_frees == 1, "a close whose free failed part-way keeps the handle");
        check(fornax_sd_ctx_free(h) == FORNAX_SD_DEAD && g_frees == 1, "and a later close frees nothing more");
        __lsan_ignore_object(h);  // kept until the process ends, by design
    }
    {
        reset();
        fornax_sd_upscaler * u = nullptr;
        check(fornax_sd_upscaler_create(nullptr, &u) == SD_STATUS_OK && fornax_sd_upscaler_get(u) == &g_upscaler, "an upscaler loads");
        g_next = next::lose;
        check(fornax_sd_upscale(u, nullptr, &r) == FORNAX_SD_DEAD && !r && g_results == 0, "a lost device fails a pass that returned 0, its zeros dropped");
        check(strstr(fornax_sd_last_error(), "restart the application") != nullptr, "saying to restart");
        check(fornax_sd_upscaler_free(u) == 0, "it is closed");
        fornax_sd_ctx * h = nullptr;
        check(fornax_sd_ctx_create(nullptr, &h) == SD_STATUS_LOAD_FAILED && !h, "and nothing loads on the lost device");
        check(strstr(fornax_sd_last_error(), "restart the application") != nullptr, "saying to restart");
    }
    {
        reset();
        g_next = next::status;
        fornax_sd_ctx * h = nullptr;
        check(fornax_sd_ctx_create(nullptr, &h) == SD_STATUS_LOAD_FAILED && !h, "a load sd.cpp refuses gives its status and no handle");
        check(fornax_sd_ctx_create(nullptr, nullptr) == SD_STATUS_INVALID_ARGUMENT, "and a null out is refused");
        check(fornax_sd_generate_image(nullptr, nullptr, &r) == SD_STATUS_INVALID_ARGUMENT, "as is a null handle");
        check(fornax_sd_generate_video(nullptr, nullptr, &r) == SD_STATUS_INVALID_ARGUMENT, "for a video too");
        check(fornax_sd_upscale(nullptr, nullptr, &r) == SD_STATUS_INVALID_ARGUMENT, "and an upscaler");
        check(fornax_sd_upscaler_free(nullptr) == 0, "closing none of those does nothing");
        fornax_sd_ctx * live = nullptr;
        g_next = next::ok;
        fornax_sd_ctx_create(nullptr, &live);
        const int runs = g_runs;
        check(fornax_sd_generate_image(live, nullptr, nullptr) == SD_STATUS_INVALID_ARGUMENT && g_runs == runs, "a null out is refused before the run");
        fornax_sd_ctx_free(live);
        g_next = next::status;
        check(fornax_sd_ctx_free(nullptr) == 0, "and closing none does nothing");
        g_next = next::throws;
        check(fornax_sd_ctx_create(nullptr, &h) == SD_STATUS_LOAD_FAILED && !h, "a load that throws gives no handle");
        check(strcmp(fornax_sd_last_error(), "a model it couldn't read") == 0, "with the exception's message");
    }
    {   // an OK that made nothing is a failure, not a success to read
        reset();
        fornax_sd_ctx * h = nullptr;
        fornax_sd_ctx_create(nullptr, &h);
        g_next = next::empty;
        check(fornax_sd_generate_image(h, nullptr, &r) == SD_STATUS_GENERATION_FAILED && !r, "a run that is OK with no result fails");
        check(strstr(fornax_sd_last_error(), "no result") != nullptr, "saying so");
        g_next = next::ok;
        check(fornax_sd_generate_image(h, nullptr, &r) == SD_STATUS_OK && r, "and the model goes on: nothing of the GPU's failed");
        sd_result_free(r);
        fornax_sd_ctx_free(h);
        g_next = next::empty;
        check(fornax_sd_ctx_create(nullptr, &h) == SD_STATUS_LOAD_FAILED && !h, "a load that is OK with no context gives no handle");
        fornax_sd_upscaler * u = nullptr;
        check(fornax_sd_upscaler_create(nullptr, &u) == SD_STATUS_LOAD_FAILED && !u, "nor does an upscaler");
    }
    {
        reset();
        fornax_sd_upscaler * u = nullptr;
        fornax_sd_upscaler_create(nullptr, &u);
        g_next = next::flag;
        check(fornax_sd_upscale(u, nullptr, &r) == FORNAX_SD_DEAD && !r && g_results == 0, "an upscaler's pass fails part-way");
        check(fornax_sd_upscaler_free(u) == FORNAX_SD_DEAD && g_frees == 1, "and a close whose free failed part-way keeps it");
        check(fornax_sd_upscaler_free(u) == FORNAX_SD_DEAD && g_frees == 1, "freeing nothing more");
        check(strstr(fornax_sd_last_error(), "memory is kept") != nullptr, "saying its memory is kept");
        __lsan_ignore_object(u);
    }
    {   // last: the count of loads that failed part-way is the library's, and never goes down
        reset();
        fornax_sd_ctx * h = nullptr;
        g_next = next::flag;
        for (int i = 0; i < 3; i++)
            check(fornax_sd_ctx_create(nullptr, &h) == SD_STATUS_LOAD_FAILED && !h, "a load that fails part-way gives no handle");
        g_next = next::ok;
        check(fornax_sd_ctx_create(nullptr, &h) == SD_STATUS_LOAD_FAILED && !h && strstr(fornax_sd_last_error(), "restart it") != nullptr,
              "after three of them, no model loads: restart");
        fornax_sd_upscaler * u = nullptr;
        check(fornax_sd_upscaler_create(nullptr, &u) == SD_STATUS_LOAD_FAILED && !u, "nor an upscaler");
    }
    printf("%s\n", g_failures ? "FAILED" : "all ok");
    return g_failures ? 1 : 0;
}
