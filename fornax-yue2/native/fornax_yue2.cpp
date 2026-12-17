// yue2.cpp's header-only pipeline as a Fornax single-model engine (native/fornax_engine.h; keys in fornax_yue2.h).
#include "fornax_yue2.h"
#include "fornax_engine_support.h"
#include "fornax_log.h"
#include "ggml.h"
#include "fornax_failed.h"
#include "fornax_poll.h"

#include "pipeline.h"
#include "request.h"

#include <cmath>
#include <cstdlib>
#include <string>
#include <vector>

using namespace fornax_engine;

struct fornax_yue2 {
    ModelStore * store = nullptr;
    Yue2Pipeline pipeline;
    std::string  model_path, vae_path;  // owned: the pipeline and store key off these
    // P_cancel's flag, and the run's progress callback, ticked from yue2.cpp's cancel polls (at each LM token, NAR step and
    // VAE tile) with stage 0: pipeline_generate runs all three in one call, so the shim can't say which it is in
    fornax_poll::poll poll;
    fornax_failed::breaker failed;  // open once a run failed part-way: every later one is refused (fornax_failed.h)
};

namespace {
// A token list of more values than the context, as yue2.cpp's own parser reads it, allowed one value more: it has read
// more than the context's values only when there are. The context's values and then one it refuses (x, -1) aren't too
// long: pipeline_generate refuses them as it does any list with such a value.
bool too_long(const std::string & csv, int context) {
    std::vector<int> values;
    pipeline_parse_tokens(csv, &values, (size_t) context + 1);
    return values.size() > (size_t) context;
}
}  // namespace

extern "C" {

const char * fornax_yue2_last_error(void) { return error().c_str(); }

void * fornax_yue2_open(const char * config_json) {
    if (const char * why = fornax_failed::load_scope::refusal()) { fail(why, 0); return nullptr; }
    fornax_failed::load_scope loading;
    Json c(config_json);
    if (!c.ok()) { fail("the config isn't a JSON object", 0); return nullptr; }
    // ggml's log (a GGUF's errors among it), all of it as ggml's own logger prints it, made printable (fornax_log.h).
    // The engine's own lines go to stderr, made printable too (native/fornax_stderr.h, which build.sh forces in). Once per
    // process: yue2.cpp's logger, set when its backend is first set up, sends each line on to this one, and setting this
    // one again would put it in that logger's place.
    static const bool logged = [] {
        ggml_log_set([](ggml_log_level, const char * text, void *) { fornax_log::print(text); }, nullptr);
        return true;
    }();
    (void) logged;
    auto * h       = new fornax_yue2();
    h->model_path  = c.str("model");
    h->vae_path    = c.str("vae");
    if (h->model_path.empty() || h->vae_path.empty()) { fail("the config needs model and vae", 0); delete h; return nullptr; }
    h->store       = store_create(c.flag("keep_loaded", true) ? EVICT_NEVER : EVICT_STRICT);
    h->pipeline.store = h->store;
    Yue2PipelineParams params;
    params.max_seq = (int) c.num("max_seq", 0);
    if (!pipeline_configure(&h->pipeline, h->model_path.c_str(), h->vae_path.c_str(), params)) {
        fail("pipeline_configure failed (see stderr)", 0);
        store_free(h->store);
        delete h;
        return nullptr;
    }
    return h;
}

const char * fornax_yue2_info(void *) { return "{\"engine\": \"yue2.cpp\", \"sample_rate\": 48000, \"channels\": 2}"; }

int fornax_yue2_run(void * handle, const char * request_json, const fornax_engine_input *, fornax_engine_output * out,
                    fornax_engine_progress_cb progress, void * user) {
    auto * h = static_cast<fornax_yue2 *>(handle);
    clear_output(out);
    // Its progress is ticks alone: yue2.cpp counts no units a caller could show, but each poll is a step boundary
    const auto polling = h->poll.run(progress, user);
    // A computation that fails part-way fails the run and every later one (FORNAX_ENGINE_DEAD, fornax_failed.h), whatever
    // it returns; any other exception fails the run alone (1).
    // Every graph of the LM, the NAR stage and the VAE is waited for as it is computed (ggml_backend_sched_graph_compute, or
    // ggml_backend_graph_compute for a static graph), so the last one has been when the run returns. The two failures it
    // catches itself are found before anything computes, and are the request's alone.
    const int rc = fornax_failed::guarded_compute(h->failed, FORNAX_ENGINE_DEAD, 1, fail, [&]() -> int {
    try {
    Yue2Request r;
    request_init(&r);
    // Each refusal from here to the run is mirrored, with its message, in Yue2Model.checked, which every caller runs
    // first; Yue2ModelTest.everyRefusalTheShimMakesIsMirrored pins the two together, so a new one here needs its Java twin
    if (!request_parse_json(&r, request_json)) return fail("malformed request JSON", 1);
    // A stream replayed or continued, and each stage's budget, fit the LM's context, as every stream it writes does
    const int context = h->pipeline.kv.cfg.max_seq_len;
    if (too_long(r.semantic_tokens, context) || too_long(r.source_tokens, context))
        return fail("semantic_tokens and source_tokens can list at most " + std::to_string(context) + " frames", FORNAX_ENGINE_INVALID);
    if (r.abc_sampling.max_tokens > context || r.semantic_sampling.max_tokens > context)
        return fail("abc_sampling.max_tokens and semantic_sampling.max_tokens can be at most " + std::to_string(context),
                    FORNAX_ENGINE_INVALID);
    // yue2.cpp turns the duration into an int (25 frames a second) without a check, and allocates for every step
    if (!std::isfinite(r.duration) || r.duration > 1e6f) return fail("duration must be at most 1000000 seconds", FORNAX_ENGINE_INVALID);
    if (!std::isfinite(r.cfg_scale) || !std::isfinite(r.source_start) || !std::isfinite(r.source_end))
        return fail("cfg_scale, source_start and source_end must be numbers", FORNAX_ENGINE_INVALID);
    request_resolve_seed(&r);
    r.lm_batch_size    = 1;
    r.synth_batch_size = 1;

    std::vector<Yue2Song> songs;
    if (!pipeline_generate(&h->pipeline, r, &songs, fornax_poll::poll::cancelled, &h->poll) || songs.empty()) {
        if (h->poll.cancel.load()) return fail("cancelled", FORNAX_ENGINE_CANCELLED);
        return fail("pipeline_generate failed (see stderr)", 2);
    }
    Yue2Song & s = songs[0];
    Yue2Request replay = request_replay(r, s.score.empty() ? r.abc : s.score, pipeline_format_tokens(s.tokens), 0, 0);
    // the replay request as a string, so it reaches the caller as yue2.cpp wrote it
    std::string json = "{\"request\": " + quote(request_to_json(&replay)) + ", \"score\": " + quote(s.score) + "}";
    return guarded(12, [&] { set_output(out, s.audio.data(), s.T_audio, 2, 48000, json); return 0; });
    } catch (const lm_context_full & e) {
        return fail(e.what(), 6);  // a prompt or a song too long for the LM's context, found before it computes
    } catch (const engine_failed & e) {
        return fail(e.what(), 9);  // a model file that isn't what it should be, or memory that can't be had: nothing computing
    }
    });
    if (rc != 0) drop_output(out);
    return rc;
}

void fornax_yue2_cancel(void * h, int on) { if (h) static_cast<fornax_yue2 *>(h)->poll.cancel.store(on != 0); }

void fornax_yue2_free(void * p) { free(p); }

int fornax_yue2_close(void * handle) {
    auto * h = static_cast<fornax_yue2 *>(handle);
    if (!h) return 0;
    // A failed model is freed too, unless its free fails part-way (fornax_failed.h's guarded_close).
    if (!fornax_failed::guarded_close(h->failed, [&] {
            pipeline_free(&h->pipeline);
            store_free(h->store);
        }))
        return fail(fornax_failed::KEPT, FORNAX_ENGINE_DEAD);
    delete h;
    return 0;
}

}  // extern "C"
