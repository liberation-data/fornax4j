// Tests fornax-acestep/native/fornax_acestep.cpp, the shim built into libfornax_acestep, on the CPU with no model: stubs
// for acestep.cpp's LM, DiT and VAE calls, each polling the cancel callback it is given as the engine does at each LM
// token, DiT step and VAE tile, and for the thread flag and lost-device flag its guard reads (failed_test.cpp's). Checks
// that each poll ticks the run's progress callback with its stage (fornax_engine.h), and that a NULL callback, a cancel
// during a tick and a run with no LM stage work. See acestep_shim.sh.
#include "fornax_acestep.h"

#include "model-store.h"
#include "pipeline-lm.h"
#include "pipeline-synth.h"
#include "pipeline-synth-ops.h"

#include <cstdio>
#include <cstdlib>
#include <utility>
#include <vector>

namespace {
int g_failures = 0;

void check(bool ok, const char * what) {
    printf("%s: %s\n", ok ? "ok" : "FAILED", what);
    if (!ok) g_failures++;
}

// The steps each stubbed stage polls for, as the engine's loops do
constexpr int LM_TOKENS = 3, DIT_STEPS = 4, VAE_TILES = 2;

// Each stage stops at the first poll that says the run was cancelled, and fails, as the engine's do
bool polled(bool (*cancel)(void *), void * data, int n) {
    for (int i = 0; i < n; i++)
        if (cancel && cancel(data)) return false;
    return true;
}

struct heard {
    std::vector<std::pair<int32_t, int32_t>> calls;
    void * cancel_at_dit = nullptr;  // the handle to cancel at the DiT's first tick, as a cancel while parked there
};

void progress(int32_t done, int32_t total, void * user) {
    auto * h = static_cast<heard *>(user);
    h->calls.emplace_back(done, total);
    if (h->cancel_at_dit && total == 2) fornax_acestep_cancel(h->cancel_at_dit, 1);
}

std::vector<std::pair<int32_t, int32_t>> ticks(int lm, int dit, int vae) {
    std::vector<std::pair<int32_t, int32_t>> t;
    for (int i = 0; i < lm; i++) t.emplace_back(-1, 1);
    for (int i = 0; i < dit; i++) t.emplace_back(-1, 2);
    for (int i = 0; i < vae; i++) t.emplace_back(-1, 3);
    return t;
}
}  // namespace

// The guard's inputs, as the patches define them (failed_test.cpp's stubs)
extern "C" uint64_t fornax_gpu_test_failures(void) { return 0; }
static thread_local bool g_threw = false;
extern "C" bool fornax_compute_mark(void) { const bool outer = g_threw; g_threw = false; return outer; }
extern "C" void fornax_compute_restore(bool outer) { g_threw = outer; }
extern "C" bool fornax_compute_threw(void) { return g_threw; }
extern "C" const char * fornax_compute_cause(void) { return ""; }
extern "C" bool fornax_compute_lost(void) { return false; }
void ggml_log_set(ggml_log_callback, void *) {}

// acestep.cpp's calls the shim makes. The handles are tokens: the shim only passes them back.
struct ModelStore { int id; };
struct AceLm { int id; };
struct AceSynth { int id; };
struct AceSynthJob { int id; };
static ModelStore g_store{1};
static AceLm g_lm{2};
static AceSynth g_synth{3};

ModelStore * store_create(EvictPolicy) { return &g_store; }
void store_free(ModelStore *) {}
void ace_lm_default_params(AceLmParams *) {}
AceLm * ace_lm_load(ModelStore *, const AceLmParams *) { return &g_lm; }
void ace_lm_free(AceLm *) {}
int ace_lm_generate(AceLm *, const AceRequest * reqs, int, AceRequest * out, const char *, const char *,
                    bool (*cancel)(void *), void * cancel_data, int) {
    if (!polled(cancel, cancel_data, LM_TOKENS)) return -1;
    *out = reqs[0];
    return 0;
}
void ace_synth_default_params(AceSynthParams *) {}
AceSynth * ace_synth_load(ModelStore *, const AceSynthParams *) { return &g_synth; }
void ace_synth_free(AceSynth *) {}
AceSynthJob * ace_synth_job_run_dit(AceSynth *, const AceRequest *, const float *, int, const float *, int, const float *,
                                    int, const float *, int, int, bool (*cancel)(void *), void * cancel_data) {
    return polled(cancel, cancel_data, DIT_STEPS) ? new AceSynthJob{4} : nullptr;
}
void ace_synth_job_free(AceSynthJob * job) { delete job; }
int ace_synth_job_run_vae(AceSynth *, AceSynthJob *, AceAudio * out, bool (*cancel)(void *), void * cancel_data) {
    if (!polled(cancel, cancel_data, VAE_TILES)) return -1;
    out->n_samples = 4;
    out->sample_rate = 48000;
    out->samples = static_cast<float *>(calloc(2 * 4, sizeof(float)));
    return 0;
}
void ace_audio_free(AceAudio * audio) { free(audio->samples); audio->samples = nullptr; }
int ops_count_audio_codes(const std::string &, int) { return 0; }

static int run(void * h, const char * request, fornax_engine_progress_cb cb, void * user) {
    fornax_engine_output out{};
    const int rc = fornax_acestep_run(h, request, nullptr, &out, cb, user);
    if (rc == 0) {
        fornax_acestep_free(out.json);
        fornax_acestep_free(out.samples);
    }
    return rc;
}

int main() {
    void * h = fornax_acestep_open(R"({"lm": "lm.gguf", "text_encoder": "te.gguf", "dit": "dit.gguf", "vae": "vae.gguf"})");
    check(h != nullptr, "opens on the stubs");
    if (!h) return 1;
    const char * song = R"({"caption": "a song", "duration": 10})";

    heard all;
    check(run(h, song, progress, &all) == 0, "a song runs");
    check(all.calls == ticks(LM_TOKENS, DIT_STEPS, VAE_TILES),
          "each LM token, DiT step and VAE tile ticks the callback as done -1, with stage 1, 2 and 3");

    // A song from audio codes skips the LM: its first tick is the DiT's
    heard codes;
    check(run(h, R"({"caption": "a song", "duration": 10, "audio_codes": "1,2,3"})", progress, &codes) == 0, "a song from codes runs");
    check(codes.calls == ticks(0, DIT_STEPS, VAE_TILES), "and ticks the DiT's steps and the VAE's tiles alone");

    // A NULL callback: the polls read the cancel flag alone, and the last run's callback isn't ticked again
    check(run(h, song, nullptr, nullptr) == 0, "a NULL callback: the song runs");
    check(all.calls.size() == (size_t) (LM_TOKENS + DIT_STEPS + VAE_TILES) && codes.calls.size() == (size_t) (DIT_STEPS + VAE_TILES),
          "and no earlier run's callback is ticked");

    // A cancel during a tick (a caller that parked the run there, then cancelled it) stops the run at that poll
    heard cancelled;
    cancelled.cancel_at_dit = h;
    check(run(h, song, progress, &cancelled) == FORNAX_ENGINE_CANCELLED, "a cancel during the DiT's first tick cancels the run");
    check(cancelled.calls == ticks(LM_TOKENS, 1, 0), "at that tick: no step after it is polled");
    fornax_acestep_cancel(h, 0);
    heard again;
    check(run(h, song, progress, &again) == 0 && again.calls == ticks(LM_TOKENS, DIT_STEPS, VAE_TILES),
          "cleared, the next run runs whole");

    check(fornax_acestep_close(h) == 0, "closes");
    printf("%s\n", g_failures ? "FAILED" : "all passed");
    return g_failures ? 1 : 0;
}
