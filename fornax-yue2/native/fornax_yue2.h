// YuE2 (yue2.cpp) as a Fornax single-model engine: native/fornax_engine.h's contract with prefix fornax_yue2.
//
// Config (fornax_yue2_open): {"model": path, "vae": path, "keep_loaded": true (keep both backbone halves and the VAE
// resident between runs), "max_seq": 0 (the LM's sequence limit; 0 = the full 24576)}.
// Request (fornax_yue2_run): yue2.cpp's request JSON. Output: 48 kHz stereo, and as json
// {"request": the request that replays the song (score, semantic tokens, seeds), as a JSON text in a string,
// "score": the ABC score YuE2 wrote}.
// No input audio.
// A run whose computation failed part-way (native/fornax_failed.h) returns FORNAX_ENGINE_DEAD, whatever else went
// wrong: its output is dropped, and every later run fails so at once, until the model is loaded again.
#pragma once
#include "fornax_engine.h"

#ifdef __cplusplus
extern "C" {
#endif

const char * fornax_yue2_last_error(void);
void * fornax_yue2_open(const char * config_json);
const char * fornax_yue2_info(void * h);
int fornax_yue2_run(void * h, const char * request_json, const fornax_engine_input * in, fornax_engine_output * out,
                    fornax_engine_progress_cb progress, void * user);
void fornax_yue2_cancel(void * h, int on);
void fornax_yue2_free(void * p);
int fornax_yue2_close(void * h);

#ifdef __cplusplus
}
#endif
