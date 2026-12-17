// Follows stems.cpp's tools/stems-libtest.c (its reference host for the C ABI), which matches stems-split --float32.
// As a Fornax single-model engine: native/fornax_engine.h's contract, keys in fornax_demucs.h.
#include "fornax_demucs.h"
#include "fornax_engine_support.h"
#include "fornax_log.h"
#include "fornax_failed.h"
#include "libstems_v1.h"
#include "ggml.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <string>

using namespace fornax_engine;

namespace {
const stems_api_v1 * api() {
    static const stems_api_v1 * a = stems_get_api(STEMS_ABI_VERSION_1);
    return a;
}
}  // namespace

struct fornax_demucs {
    fornax_failed::breaker failed;  // open once a run failed part-way: every later one is refused (fornax_failed.h)
    stems_context * ctx = nullptr;
    stems_model_info_v1 info{};
    std::atomic<bool> cancel{false};
    fornax_engine_progress_cb progress = nullptr;
    void * user = nullptr;
    std::string info_json;  // fornax_demucs_info's, built once the model is loaded
};

extern "C" {

const char * fornax_demucs_last_error(void) { return error().c_str(); }

void * fornax_demucs_open(const char * config_json) {
    if (const char * why = fornax_failed::load_scope::refusal()) { fail(why, 0); return nullptr; }
    fornax_failed::load_scope loading;
    Json c(config_json);
    if (!c.ok()) { fail("the config isn't a JSON object", 0); return nullptr; }
    std::string model_path = c.str("model"), device = c.str("device");
    int32_t cpu_threads = (int32_t) c.num("cpu_threads", 0);
    if (model_path.empty()) { fail("the config needs model", 0); return nullptr; }
    const stems_api_v1 * a = api();
    if (!a) { fail("libstems ABI v1 is not available", 0); return nullptr; }
    static bool inited = false;
    if (!inited) {
        // Quiet by default: only ggml's errors, unless FORNAX_VERBOSE is set; made printable either way (fornax_log.h).
        // (stems.cpp itself prints a line or two naming the backend it chose.)
        ggml_log_set([](ggml_log_level level, const char * text, void *) {
            if (level >= GGML_LOG_LEVEL_ERROR || fornax_log::verbose()) fornax_log::print(text);
        }, nullptr);
        inited = true;
    }
    stems_context_config_v1 cfg{};
    cfg.size = sizeof cfg;
    a->context_config_init(&cfg);
    cfg.model_path = model_path.c_str();
    cfg.device = device.empty() ? nullptr : device.c_str();
    cfg.cpu_threads = cpu_threads > 0 ? cpu_threads : 0;
    stems_error_v1 err{};
    err.size = sizeof err;
    a->error_init(&err);
    auto * h = new fornax_demucs();
    if (a->context_create(&cfg, &h->ctx, &err) != STEMS_STATUS_OK_V1) {
        fail("unable to load " + model_path + ": " + err.message, 0);
        delete h;
        return nullptr;
    }
    h->info.size = sizeof h->info;
    a->model_info_init(&h->info);
    if (a->model_info(h->ctx, &h->info, &err) != STEMS_STATUS_OK_V1) {
        fail(err.message, 0);
        a->context_destroy(h->ctx);  // not close: in this load's scope, which keeps what a failed compute leaves
        delete h;
        return nullptr;
    }
    std::string sources;
    for (uint32_t i = 0; i < h->info.n_sources; i++) sources += (i ? ", " : "") + quote(h->info.source_names[i]);
    h->info_json = "{\"name\": " + quote(h->info.name) + ", \"backend\": " + quote(h->info.backend)
            + ", \"sources\": [" + sources + "], \"sample_rate\": " + std::to_string(h->info.sample_rate)
            + ", \"channels\": " + std::to_string(h->info.audio_channels) + "}";
    return h;
}

const char * fornax_demucs_info(void * h) { return static_cast<fornax_demucs *>(h)->info_json.c_str(); }

int fornax_demucs_run(void * handle, const char * request_json, const fornax_engine_input * in, fornax_engine_output * out,
                      fornax_engine_progress_cb progress, void * user) {
    auto * h = static_cast<fornax_demucs *>(handle);
    const stems_api_v1 * a = api();
    clear_output(out);
    // A computation that fails part-way, where libstems catches the throw itself or a Metal buffer fails, fails the run
    // and every later one (fornax_failed.h): each of libstems' graphs is waited for as it is computed
    // (ggml_backend_graph_compute), so the last one has been when separate returns.
    const int rc = fornax_failed::guarded_compute(h->failed, FORNAX_ENGINE_DEAD, (int) STEMS_STATUS_INTERNAL_ERROR_V1, fail, [&]() -> int {
    Json r(request_json && *request_json ? request_json : "{}");
    if (!r.ok()) return fail("malformed request JSON", FORNAX_ENGINE_INVALID);
    if (!in || !in->samples || in->frames <= 0 || in->channels <= 0 || in->sample_rate <= 0)
        return fail("audio needs samples, channels and a sample rate", FORNAX_ENGINE_INVALID);
    // what stems.cpp computes from samples that aren't numbers isn't checked; the bound is the other shims' (fornax_llama.cpp)
    if (in->frames > INT64_MAX / in->channels) return fail("audio is too long", FORNAX_ENGINE_INVALID);
    for (int64_t i = 0; i < in->frames * in->channels; i++)
        if (!(std::fabs(in->samples[i]) <= 4294967296.f))  // false of NaN
            return fail("audio has samples that aren't numbers, or are far too large: they should be from -1 to 1", FORNAX_ENGINE_INVALID);
    stems_request_v1 req{};
    req.size = sizeof req;
    a->request_init(&req);
    req.input.samples = in->samples;
    req.input.n_samples = (uint64_t) in->frames;
    req.input.n_channels = (uint32_t) in->channels;
    req.input.sample_rate = (uint32_t) in->sample_rate;
    req.input.layout = STEMS_AUDIO_PLANAR_V1;
    req.shifts = (int32_t) std::clamp(r.num("shifts", 0), (int64_t) INT32_MIN, (int64_t) INT32_MAX);
    req.overlap = (float) r.real("overlap", -1);
    req.seed = (uint32_t) r.num("seed", 0);
    h->progress = progress;
    h->user = user;
    req.callback_user = h;
    // The poll only reads the flag, and ticks nothing (fornax_engine.h): HTDemucs makes it its backend's abort callback too
    // (native/patches/stems.cpp/0014), asked inside a chunk's graph, where the caller must not hold the run. Each pass's
    // progress, sent between graphs on this thread, is the run's step boundary instead.
    req.should_cancel = [](void * u) -> int32_t { return static_cast<fornax_demucs *>(u)->cancel.load() ? 1 : 0; };
    if (progress) {
        req.on_progress = [](void * u, const stems_progress_v1 * p) {
            auto * hh = static_cast<fornax_demucs *>(u);
            hh->progress(p->pass, p->total, hh->user);
        };
    }
    stems_result_v1 res{};
    res.size = sizeof res;
    a->result_init(&res);
    stems_error_v1 err{};
    err.size = sizeof err;
    a->error_init(&err);
    const int32_t rc = a->separate(h->ctx, &req, &res, &err);  // catches its own exceptions, a compute's among them
    h->progress = nullptr;
    h->user = nullptr;
    if (rc != STEMS_STATUS_OK_V1) {
        a->result_free(&res);
        if (rc == STEMS_STATUS_CANCELLED_V1) return fail("cancelled", FORNAX_ENGINE_CANCELLED);
        return fail(err.message, rc == STEMS_STATUS_INVALID_ARGUMENT_V1 ? FORNAX_ENGINE_INVALID : rc);
    }
    // libstems allocates its result with malloc and frees it with free; the caller takes it over, sources x channels
    // planes of the input's frames. Should the computation have failed part-way (libstems catches that itself), these
    // stems may be garbage: guarded_compute then fails the run, and drop_output below frees them.
    out->samples = res.samples;
    out->frames = in->frames;
    out->channels = (int32_t) (h->info.n_sources * h->info.audio_channels);
    out->sample_rate = in->sample_rate;
    return guarded((int) STEMS_STATUS_OUT_OF_MEMORY_V1, [&] {
        std::string sources;
        for (uint32_t i = 0; i < h->info.n_sources; i++) sources += (i ? ", " : "") + quote(h->info.source_names[i]);
        out->json = dup("{\"sources\": [" + sources + "]}");
        return 0;
    });
    });
    if (rc != 0) drop_output(out);
    return rc;
}

void fornax_demucs_cancel(void * h, int on) { if (h) static_cast<fornax_demucs *>(h)->cancel = on != 0; }

#ifdef FORNAX_TEST_THROW  // a test build's alone: see ggml-backend.cpp's patch
void fornax_test_throw_at(int n);
void fornax_test_fail_at(int n);
void fornax_test_any_at(int n);
int fornax_test_count(int what);
void fornax_demucs_test_throw_at(int n) { fornax_test_throw_at(n); }
void fornax_demucs_test_fail_at(int n) { fornax_test_fail_at(n); }
void fornax_demucs_test_any_at(int n) { fornax_test_any_at(n); }
int fornax_demucs_test_count(int what) { return fornax_test_count(what); }
#endif
#ifdef FORNAX_GPU_TEST_COUNTER  // a test build's alone: the Metal failure count, moved by hand (fornax_failed.h)
static std::atomic<uint64_t> g_gpu_test_failures{0};
uint64_t fornax_gpu_test_failures(void) { return g_gpu_test_failures.load(); }
void fornax_demucs_test_gpu_fail(void) { g_gpu_test_failures++; }
#endif

void fornax_demucs_free(void * p) { std::free(p); }

int fornax_demucs_close(void * handle) {
    auto * h = static_cast<fornax_demucs *>(handle);
    if (!h) return 0;
    // A failed model is freed too, unless its free fails part-way (fornax_failed.h's guarded_close).
    if (!fornax_failed::guarded_close(h->failed, [&] { if (h->ctx) api()->context_destroy(h->ctx); }))
        return fail(fornax_failed::KEPT, FORNAX_ENGINE_DEAD);
    delete h;
    return 0;
}

}  // extern "C"
