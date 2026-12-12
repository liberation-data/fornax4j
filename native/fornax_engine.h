// The contract every single-model Fornax engine follows (fornax#7): one model behind one handle, JSON in, JSON and
// audio out. Fornax's Java class org.fornax4j.SingleModelEngine binds any library that follows it, by
// the engine's prefix, so a new engine is a C file of open/run over the engine's own API, a build.sh function, and
// a small Java class on SingleModelEngine for its typed API.
//
// An engine with prefix P (fornax_acestep, fornax_yue2, fornax_demucs) exports exactly these, with C linkage:
//
//   const char * P_last_error(void);
//       This thread's error text for the last failing call, or "".
//   void * P_open(const char * config_json);
//       Loads the model. config_json holds the engine's model paths and options (each engine documents its keys).
//       NULL on failure, P_last_error says why.
//   const char * P_info(void * h);
//       A JSON object describing the loaded model: at least "sample_rate" and "channels" of what P_run returns, and
//       whatever else the engine knows (a model's name, the backend it runs on). Owned by the handle.
//   int P_run(void * h, const char * request_json, const fornax_engine_input * in, fornax_engine_output * out,
//             fornax_engine_progress_cb progress, void * user);
//       Runs one request: request_json is the engine's own request schema; in is audio to work on, or NULL; progress
//       may be NULL. Returns 0 and fills out, FORNAX_ENGINE_CANCELLED after P_cancel, FORNAX_ENGINE_INVALID for a
//       request or input it can't take, or another non-zero code; P_last_error says why. One call at a time per handle.
//   void P_cancel(void * h, int on);
//       on != 0 asks the P_run in progress to stop, from any thread. It stays set until cleared with on = 0, which the
//       caller does before each run.
//   void P_free(void * p);
//       Frees what P_run returned in out (its json and samples).
//   int  P_close(void * h);   // 0, or FORNAX_ENGINE_DEAD: what it holds is kept
//       Frees the model. h may be NULL.
#pragma once
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/** Audio given to P_run: planar float32, channels blocks of frames samples each. */
typedef struct fornax_engine_input {
    const float * samples;
    int64_t       frames;       // per channel
    int32_t       channels;
    int32_t       sample_rate;
} fornax_engine_input;

/** What P_run returns: a response JSON object and audio, each optional; free both with P_free. */
typedef struct fornax_engine_output {
    char *  json;               // UTF-8, or NULL
    float * samples;            // planar float32, channels blocks of frames samples each, or NULL
    int64_t frames;
    int32_t channels;
    int32_t sample_rate;
} fornax_engine_output;

/** Progress through a run: done of total units of the engine's own (steps, segments). */
typedef void (*fornax_engine_progress_cb)(int32_t done, int32_t total, void * user);

/** P_run's return code when P_cancel stopped it. */
#define FORNAX_ENGINE_CANCELLED 1000
/** P_run's return code for a request or input the engine can't take (P_last_error says why); Java throws an
    IllegalArgumentException for it, and an IllegalStateException for any other non-zero code. */
#define FORNAX_ENGINE_INVALID 1001
/** P_run's return code when a computation failed part-way, in this run or an earlier one: the handle runs nothing more, and
    must be closed and loaded again (native/fornax_failed.h). P_close returns it when its own free failed part-way: what it
    holds is kept until the process ends. Java throws an IllegalStateException saying the model failed. */
#define FORNAX_ENGINE_DEAD 1002

#ifdef __cplusplus
}
#endif
