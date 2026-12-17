// ACE-Step 1.5 (acestep.cpp) as a Fornax single-model engine: native/fornax_engine.h's contract with prefix
// fornax_acestep.
//
// Config (fornax_acestep_open): {"text_encoder": path, "dit": path, "vae": path, "lm": path (optional: without it,
// requests need caption and lyrics only, no codes), "keep_loaded": true (keep every module resident between runs)}.
// Request (fornax_acestep_run): acestep.cpp's request JSON (caption, lyrics, bpm, duration, keyscale, seed, ...).
// Output: 48 kHz stereo, and as json the request after the LM filled in metadata, lyrics and seeds. No input audio.
// A run whose computation failed part-way (native/fornax_failed.h) returns FORNAX_ENGINE_DEAD, whatever else went
// wrong: its output is dropped, and every later run fails so at once, until the model is loaded again.
#pragma once
#include "fornax_engine.h"

#ifdef __cplusplus
extern "C" {
#endif

const char * fornax_acestep_last_error(void);
void * fornax_acestep_open(const char * config_json);
const char * fornax_acestep_info(void * h);
int fornax_acestep_run(void * h, const char * request_json, const fornax_engine_input * in, fornax_engine_output * out,
                       fornax_engine_progress_cb progress, void * user);
void fornax_acestep_cancel(void * h, int on);
void fornax_acestep_free(void * p);
int fornax_acestep_close(void * h);

#ifdef __cplusplus
}
#endif
