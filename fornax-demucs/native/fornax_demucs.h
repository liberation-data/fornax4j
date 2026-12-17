// HTDemucs stem separation (stems.cpp's libstems C ABI) as a Fornax single-model engine: native/fornax_engine.h's
// contract with prefix fornax_demucs.
//
// Config (fornax_demucs_open): {"model": path, "device": "cpu" to keep it off the GPU (else the best backend),
// "cpu_threads": 0 (0 = the engine's own count)}.
// Info: {"name": "htdemucs", "backend": "Vulkan0", "sources": ["drums", "bass", "other", "vocals"], "sample_rate":
// 44100 (the model's own), "channels": 2 (of each stem)}.
// Request (fornax_demucs_run): {"shifts": 0, "overlap": -1 (the model's own), "seed": 0}, with the song as input
// audio. Output: every stem's channels in turn (sources x channels planes, at the input's rate), and as json
// {"sources": [...]}. Progress: passes done of the total.
// A run whose computation failed part-way (native/fornax_failed.h) returns FORNAX_ENGINE_DEAD, whatever else went
// wrong: its output is dropped, and every later run fails so at once, until the model is loaded again.
#pragma once
#include "fornax_engine.h"

#ifdef __cplusplus
extern "C" {
#endif

const char * fornax_demucs_last_error(void);
void * fornax_demucs_open(const char * config_json);
const char * fornax_demucs_info(void * h);
int fornax_demucs_run(void * h, const char * request_json, const fornax_engine_input * in, fornax_engine_output * out,
                      fornax_engine_progress_cb progress, void * user);
void fornax_demucs_cancel(void * h, int on);
void fornax_demucs_free(void * p);
int fornax_demucs_close(void * h);

#ifdef __cplusplus
}
#endif
