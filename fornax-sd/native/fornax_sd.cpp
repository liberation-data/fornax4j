// stable-diffusion.cpp's compute and free calls behind fornax_failed.h's breaker (keys and codes in fornax_sd.h).
#include "fornax_sd.h"
#include "fornax_failed.h"

#include <new>
#include <string>

struct fornax_sd_ctx {
    sd_ctx_t * ctx;
    fornax_failed::breaker failed;  // open once a generation failed part-way: every later one is refused
};

struct fornax_sd_upscaler {
    sd_upscaler_t * upscaler;
    fornax_failed::breaker failed;
};

namespace {
// The thread's message for its last refused or caught call; empty when sd.cpp's own says why
thread_local std::string t_error;

int fail(const std::string & what, int rc) {
    try { t_error = what; } catch (...) { t_error.clear(); }
    return rc;
}

// A load: sd.cpp frees what a failed one took. Refused on a lost device, or once too many failed part-way (load_scope).
// An OK that leaves the engine's handle (H's member) null is a failed load: no handle is given out that holds nothing
template <class H, class P, class Create>
int load(H ** out, P H::* member, Create && create) noexcept {
    t_error.clear();
    if (!out) return fail("out is required", SD_STATUS_INVALID_ARGUMENT);
    *out = nullptr;
    if (const char * why = fornax_failed::load_scope::refusal()) return fail(why, SD_STATUS_LOAD_FAILED);
    fornax_failed::load_scope loading;
    H * h = new (std::nothrow) H{};
    if (!h) return fail("out of memory", SD_STATUS_OUT_OF_MEMORY);
    int rc;
    try {
        rc = create(h);
    } catch (const std::exception & e) {
        rc = fail(e.what(), SD_STATUS_LOAD_FAILED);
    } catch (...) {
        rc = fail("an engine call failed", SD_STATUS_LOAD_FAILED);
    }
    if (rc == SD_STATUS_OK && !(h->*member)) rc = fail("the engine loaded nothing", SD_STATUS_LOAD_FAILED);
    if (rc != SD_STATUS_OK) {
        delete h;
        return rc;
    }
    *out = h;
    return SD_STATUS_OK;
}

// A run: sd.cpp's status, or FORNAX_SD_DEAD once it or an earlier run failed part-way. A result made by a failed run is
// freed: it may be zeros (a lost device) or what an earlier run left
template <class Run>
int run(fornax_failed::breaker & model, sd_result_t ** out, Run && call) noexcept {
    t_error.clear();
    if (!out) return fail("out is required", SD_STATUS_INVALID_ARGUMENT);
    *out = nullptr;
    const int rc = fornax_failed::guarded_compute(model, FORNAX_SD_DEAD, SD_STATUS_GENERATION_FAILED,
            [](const std::string & what, int code) { return fail(what, code); }, [&] { return (int) call(); });
    if (rc != SD_STATUS_OK && *out) {
        sd_result_free(*out);  // host memory only
        *out = nullptr;
    }
    // an OK with no result would reach the caller as a success it can't read
    if (rc == SD_STATUS_OK && !*out) return fail("the engine made no result", SD_STATUS_GENERATION_FAILED);
    return rc;
}

template <class Release>
int close(fornax_failed::breaker & model, Release && release) noexcept {
    t_error.clear();
    return fornax_failed::guarded_close(model, release) ? 0 : fail(fornax_failed::KEPT, FORNAX_SD_DEAD);
}
}  // namespace

extern "C" {

const char * fornax_sd_last_error(void) { return t_error.empty() ? sd_get_last_error() : t_error.c_str(); }

int fornax_sd_ctx_create(const sd_ctx_opt_t * opt, fornax_sd_ctx ** out) {
    return load(out, &fornax_sd_ctx::ctx, [&](fornax_sd_ctx * h) { return (int) sd_ctx_create(opt, &h->ctx); });
}

sd_ctx_t * fornax_sd_ctx_get(fornax_sd_ctx * h) { return h ? h->ctx : nullptr; }

int fornax_sd_generate_image(fornax_sd_ctx * h, const sd_img_gen_opt_t * opt, sd_result_t ** out) {
    if (!h) return fail("the context is required", SD_STATUS_INVALID_ARGUMENT);
    return run(h->failed, out, [&] { return sd_generate_image(h->ctx, opt, out); });
}

int fornax_sd_generate_video(fornax_sd_ctx * h, const sd_vid_gen_opt_t * opt, sd_result_t ** out) {
    if (!h) return fail("the context is required", SD_STATUS_INVALID_ARGUMENT);
    return run(h->failed, out, [&] { return sd_generate_video(h->ctx, opt, out); });
}

int fornax_sd_ctx_free(fornax_sd_ctx * h) {
    if (!h) return 0;
    const int rc = close(h->failed, [&] { sd_ctx_free(h->ctx); });
    if (rc == 0) delete h;
    return rc;
}

int fornax_sd_upscaler_create(const sd_upscaler_opt_t * opt, fornax_sd_upscaler ** out) {
    return load(out, &fornax_sd_upscaler::upscaler,
                [&](fornax_sd_upscaler * h) { return (int) sd_upscaler_create(opt, &h->upscaler); });
}

sd_upscaler_t * fornax_sd_upscaler_get(fornax_sd_upscaler * h) { return h ? h->upscaler : nullptr; }

int fornax_sd_upscale(fornax_sd_upscaler * h, const sd_upscale_opt_t * opt, sd_result_t ** out) {
    if (!h) return fail("the upscaler is required", SD_STATUS_INVALID_ARGUMENT);
    return run(h->failed, out, [&] { return sd_upscale(h->upscaler, opt, out); });
}

int fornax_sd_upscaler_free(fornax_sd_upscaler * h) {
    if (!h) return 0;
    const int rc = close(h->failed, [&] { sd_upscaler_free(h->upscaler); });
    if (rc == 0) delete h;
    return rc;
}

}  // extern "C"
