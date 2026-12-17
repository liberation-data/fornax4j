// acestep.cpp's C++ pipeline as a Fornax single-model engine (native/fornax_engine.h; keys in fornax_acestep.h).
// One handle = one ModelStore + optional LM + synth (text-enc, DiT, VAE). Audio out = planar stereo f32 @ 48 kHz.

#include "fornax_acestep.h"
#include "fornax_engine_support.h"
#include "fornax_log.h"
#include "ggml.h"
#include "fornax_failed.h"
#include "fornax_poll.h"

#include "model-store.h"
#include "pipeline-lm.h"
#include "pipeline-synth.h"
#include "pipeline-synth-ops.h"
#include "weight-ctx.h"
#include "request.h"
#include "task-types.h"

#include <cmath>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <string>

using namespace fornax_engine;

struct fornax_acestep {
    ModelStore * store = nullptr;
    AceLm *      lm    = nullptr;
    AceSynth *   synth = nullptr;
    // acestep keeps these const char* in its params and reads them lazily, so the handle owns copies
    std::string  lm_path, text_enc_path, dit_path, vae_path;
    // P_cancel's flag, and the run's progress callback, ticked from acestep.cpp's cancel polls with the stage (STAGE_*)
    fornax_poll::poll poll;
    fornax_failed::breaker failed;  // open once a run failed part-way: every later one is refused (fornax_failed.h)
};

namespace {
// Frees what a handle holds, for a load that failed (in its scope: what a failed compute leaves is kept) or a close.
void release(fornax_acestep * h) {
    if (h->lm) ace_lm_free(h->lm);
    if (h->synth) ace_synth_free(h->synth);
    if (h->store) store_free(h->store);
}

// The stages a tick names (fornax_engine.h): acestep.cpp polls its cancel callback at each LM token, DiT step and VAE tile
enum : int32_t { STAGE_LM = 1, STAGE_DIT = 2, STAGE_VAE = 3 };
// Why acestep.cpp can't take these numbers, or "": it checks none of them. It turns the duration into an int (25 frames a
// second), and 600 s is the most its latents hold; under a frame of time there is nothing to diffuse. The audio codes are
// 5 a second of that song, counted by the engine's own reader (ops_count_audio_codes, native/patches/acestep.cpp/0030).
std::string bad_request(const AceRequest & r) {
    if (!std::isfinite(r.duration) || r.duration > 600) return "duration must be at most 600 seconds (0 leaves it to the engine)";
    if (ops_count_audio_codes(r.audio_codes, ACE_MAX_AUDIO_CODES) > ACE_MAX_AUDIO_CODES)
        return "audio_codes can hold at most " + std::to_string(ACE_MAX_AUDIO_CODES) + " codes (600 seconds at 5 a second)";
    if (r.duration > 0 && r.duration < 0.04f) return "duration must be at least 0.04 seconds (0 leaves it to the engine)";
    if (!std::isfinite(r.lm_temperature) || !std::isfinite(r.lm_top_p) || !std::isfinite(r.lm_cfg_scale))
        return "lm_temperature, lm_top_p and lm_cfg_scale must be numbers";
    if (!std::isfinite(r.guidance_scale) || !std::isfinite(r.shift) || !std::isfinite(r.latent_shift) || !std::isfinite(r.latent_rescale))
        return "guidance_scale, shift, latent_shift and latent_rescale must be numbers";
    return "";
}

int  stopped_or(fornax_acestep * h, int rc, const char * what) {
    if (h->poll.cancel.load()) return fail("cancelled", FORNAX_ENGINE_CANCELLED);
    return fail(what, rc);
}
}  // namespace

extern "C" {

const char * fornax_acestep_last_error(void) { return error().c_str(); }

void * fornax_acestep_open(const char * config_json) {
    if (const char * why = fornax_failed::load_scope::refusal()) { fail(why, 0); return nullptr; }
    fornax_failed::load_scope loading;
    Json c(config_json);
    if (!c.ok()) { fail("the config isn't a JSON object", 0); return nullptr; }
    // ggml's log (a GGUF's errors among it), all of it as ggml's own logger prints it, made printable (fornax_log.h).
    // The engine's own lines go to stderr, made printable too (native/fornax_stderr.h, which build.sh forces in). Once per
    // process: acestep.cpp's logger, set when its backend is first set up, sends each line on to this one, and setting this
    // one again would put it in that logger's place.
    static const bool logged = [] {
        ggml_log_set([](ggml_log_level, const char * text, void *) { fornax_log::print(text); }, nullptr);
        return true;
    }();
    (void) logged;
    auto * h  = new fornax_acestep();
    h->lm_path       = c.str("lm");
    h->text_enc_path = c.str("text_encoder");
    h->dit_path      = c.str("dit");
    h->vae_path      = c.str("vae");
    if (h->text_enc_path.empty() || h->dit_path.empty() || h->vae_path.empty()) {
        fail("the config needs text_encoder, dit and vae", 0);
        delete h;
        return nullptr;
    }
    h->store  = store_create(c.flag("keep_loaded", true) ? EVICT_NEVER : EVICT_STRICT);
    if (!h->lm_path.empty()) {
        AceLmParams p;
        ace_lm_default_params(&p);
        p.model_path = h->lm_path.c_str();
        p.max_batch  = 1;
        h->lm        = ace_lm_load(h->store, &p);
        if (!h->lm) { fail("ace_lm_load failed: " + h->lm_path, 0); release(h); delete h; return nullptr; }
    }
    AceSynthParams sp;
    ace_synth_default_params(&sp);
    sp.text_encoder_path = h->text_enc_path.c_str();
    sp.dit_path          = h->dit_path.c_str();
    sp.vae_path          = h->vae_path.c_str();
    // acestep.cpp decodes 1024 latent frames per tile. On a power-limited GPU (a laptop on battery) one tile
    // that long can exceed the driver's compute timeout and lose the device; 512 avoids that and costs little.
    sp.vae_chunk = 512;
    if (const char * v = getenv("FORNAX_ACESTEP_VAE_CHUNK")) sp.vae_chunk = atoi(v);
    h->synth             = ace_synth_load(h->store, &sp);
    if (!h->synth) { fail("ace_synth_load failed", 0); release(h); delete h; return nullptr; }
    return h;
}

const char * fornax_acestep_info(void *) { return "{\"engine\": \"acestep.cpp\", \"sample_rate\": 48000, \"channels\": 2}"; }

int fornax_acestep_run(void * handle, const char * request_json, const fornax_engine_input *, fornax_engine_output * out,
                       fornax_engine_progress_cb progress, void * user) {
    auto * h = static_cast<fornax_acestep *>(handle);
    clear_output(out);
    // Its progress is ticks alone: acestep.cpp counts no units a caller could show, but each poll is a step boundary
    const auto polling = h->poll.run(progress, user);
    // A computation that fails part-way fails the run and every later one (FORNAX_ENGINE_DEAD, fornax_failed.h), whatever
    // it returns; any other exception fails the run alone (1).
    // Every graph of the LM, the DiT and the VAE is waited for as it is computed (ggml_backend_sched_graph_compute, or
    // ggml_backend_graph_compute for a static graph), so the last one has been when the run returns. The two failures it
    // catches itself are found before anything computes, and are the request's alone.
    const int rc = fornax_failed::guarded_compute(h->failed, FORNAX_ENGINE_DEAD, 1, fail, [&]() -> int {
    try {
    AceRequest req;
    request_init(&req);
    // Each refusal from here to the run (bad_request's among them) is mirrored, with its message, in AceStepModel.checked,
    // which every caller runs first; AceStepModelTest.everyRefusalTheShimMakesIsMirrored pins the two together, so a new
    // one here needs its Java twin
    if (!request_parse_json(&req, request_json)) return fail("malformed request JSON", 1);
    if (std::string e = bad_request(req); !e.empty()) return fail(e, FORNAX_ENGINE_INVALID);
    request_resolve_lm_seed(&req);
    request_resolve_seed(&req);

    // Stage 1 (optional): the 5 Hz LM writes metadata, lyrics and audio codes.
    if (h->lm && req.audio_codes.empty()) {
        int mode = req.lm_mode == LM_MODE_NAME_INSPIRE ? LM_MODE_INSPIRE
                 : req.lm_mode == LM_MODE_NAME_FORMAT  ? LM_MODE_FORMAT
                                                       : LM_MODE_GENERATE;
        AceRequest written;
        request_init(&written);
        h->poll.stage = STAGE_LM;
        if (ace_lm_generate(h->lm, &req, 1, &written, nullptr, nullptr, fornax_poll::poll::cancelled, &h->poll, mode) != 0)
            return stopped_or(h, 2, "ace_lm_generate failed");
        req = written;
    }

    // Stage 2: DiT (flow matching over latents), then VAE decode to 48 kHz stereo.
    // the job and the audio are freed however the call ends: the VAE's load, or memory that can't be had, throws from inside
    h->poll.stage = STAGE_DIT;
    std::unique_ptr<AceSynthJob, void (*)(AceSynthJob *)> job(
        ace_synth_job_run_dit(h->synth, &req, nullptr, 0, nullptr, 0, nullptr, 0, nullptr, 0, 1, fornax_poll::poll::cancelled,
                              &h->poll),
        ace_synth_job_free);
    if (!job) return stopped_or(h, 3, "ace_synth_job_run_dit failed");
    AceAudio audio{};
    std::unique_ptr<AceAudio, void (*)(AceAudio *)> audio_freed(&audio, ace_audio_free);
    h->poll.stage = STAGE_VAE;
    int rc = ace_synth_job_run_vae(h->synth, job.get(), &audio, fornax_poll::poll::cancelled, &h->poll);
    job.reset();
    if (rc != 0 || !audio.samples) return stopped_or(h, 4, "ace_synth_job_run_vae failed");

    return guarded(12, [&] { set_output(out, audio.samples, audio.n_samples, 2, 48000, request_to_json(&req, true)); return 0; });
    } catch (const lm_context_full & e) {
        return fail(e.what(), 6);  // a prompt or a song too long for the LM's context, found before it computes
    } catch (const engine_failed & e) {
        return fail(e.what(), 9);  // a model file that isn't what it should be, or memory that can't be had: nothing computing
    }
    });
    if (rc != 0) drop_output(out);
    return rc;
}

void fornax_acestep_cancel(void * h, int on) { if (h) static_cast<fornax_acestep *>(h)->poll.cancel.store(on != 0); }

void fornax_acestep_free(void * p) { free(p); }

int fornax_acestep_close(void * handle) {
    auto * h = static_cast<fornax_acestep *>(handle);
    if (!h) return 0;
    // A failed model is freed too, unless its free fails part-way (fornax_failed.h's guarded_close).
    if (!fornax_failed::guarded_close(h->failed, [&] { release(h); })) return fail(fornax_failed::KEPT, FORNAX_ENGINE_DEAD);
    delete h;
    return 0;
}

}  // extern "C"
