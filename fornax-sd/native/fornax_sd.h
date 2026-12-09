// stable-diffusion.cpp's compute and free calls behind Fornax's guard for a computation that fails part-way
// (native/fornax_failed.h), as every other engine's shim has. Built into libstable-diffusion itself (build.sh passes it to
// sd.cpp's CMake, through Fornax's patch to it), so the guard reads that library's own ggml: its flags (patch 0024), its
// Metal count (0019) and its lost device (0025). The rest of sd.cpp's C API (options, results, callbacks, cancel) is
// called directly, on the sd_ctx_t or sd_upscaler_t the handle gives (fornax_sd_ctx_get, fornax_sd_upscaler_get).
//
// Each call returns sd.cpp's own status, or FORNAX_SD_DEAD: a computation of the model's failed part-way, in this call or
// an earlier one. A model refused so stays refused, every call at once, before anything is recorded; close it, and load it
// again (or restart, when the message says to). A result the call made is then freed, and *out left null. An OK that
// made no result (or, for a load, no model) is a failure too, never a null to read. What a call failed for is
// fornax_sd_last_error(): the shim's own message when it refused or caught something, else sd.cpp's.
#pragma once
#include "stable-diffusion.h"

#if defined(_WIN32) || defined(__CYGWIN__)
#define FORNAX_SD_API __declspec(dllexport)
#else
#define FORNAX_SD_API __attribute__((visibility("default")))
#endif

#ifdef __cplusplus
extern "C" {
#endif

// fornax_engine.h's FORNAX_ENGINE_DEAD: sd.cpp's statuses end at 10
#define FORNAX_SD_DEAD 1002

typedef struct fornax_sd_ctx fornax_sd_ctx;
typedef struct fornax_sd_upscaler fornax_sd_upscaler;

// The message of the calling thread's last fornax_sd call that failed: the shim's own, when it refused the call or
// caught an exception, and sd_get_last_error() otherwise.
FORNAX_SD_API const char * fornax_sd_last_error(void);

// sd_ctx_create: a load, refused once the library's device was lost or too many loads failed part-way
// (fornax_failed.h's load_scope).
FORNAX_SD_API int fornax_sd_ctx_create(const sd_ctx_opt_t * opt, fornax_sd_ctx ** out);
FORNAX_SD_API sd_ctx_t * fornax_sd_ctx_get(fornax_sd_ctx * h);
FORNAX_SD_API int fornax_sd_generate_image(fornax_sd_ctx * h, const sd_img_gen_opt_t * opt, sd_result_t ** out);
FORNAX_SD_API int fornax_sd_generate_video(fornax_sd_ctx * h, const sd_vid_gen_opt_t * opt, sd_result_t ** out);
// 0 when the context was freed and the handle with it; FORNAX_SD_DEAD when the free failed part-way: what it holds is kept
// until the process ends, and every later close returns the same, freeing nothing (fornax_failed.h's guarded_close).
FORNAX_SD_API int fornax_sd_ctx_free(fornax_sd_ctx * h);

FORNAX_SD_API int fornax_sd_upscaler_create(const sd_upscaler_opt_t * opt, fornax_sd_upscaler ** out);
FORNAX_SD_API sd_upscaler_t * fornax_sd_upscaler_get(fornax_sd_upscaler * h);
FORNAX_SD_API int fornax_sd_upscale(fornax_sd_upscaler * h, const sd_upscale_opt_t * opt, sd_result_t ** out);
FORNAX_SD_API int fornax_sd_upscaler_free(fornax_sd_upscaler * h);

#ifdef __cplusplus
}
#endif
