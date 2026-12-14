// Follows whisper.cpp's examples/cli/cli.cpp (the reference): whisper_full on the whole clip, token timestamps on.
#include "fornax_whisper.h"
#include "fornax_failed.h"
#include "whisper.h"
#include "fornax_log.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

namespace {
thread_local std::string g_err;
int fail(const std::string & e, int rc) { g_err = e; return rc; }

// A transcription whose computation failed part-way, and every later one: fornax_failed.h.
const int DEAD = -104;
// A transcription that threw for any other reason: it fails alone.
const int THREW = -105;
}  // namespace

struct fornax_whisper {
    whisper_context * ctx = nullptr;
    bool dtw = false;
    std::atomic<bool> cancelled{false};
    fornax_failed::breaker failed;  // open once a call failed part-way: every later one is refused (fornax_failed.h)
    // streaming: segments already handed to the segment callback
    fornax_whisper_progress_cb progress = nullptr;
    fornax_whisper_segment_cb segment = nullptr;
    void * user = nullptr;
    int32_t reported = 0;
};

namespace {
// The transcription this thread is in, for the log: whisper.cpp tells a cancelled call's stop as an error ("failed to
// encode", "failed to decode", "failed to auto-detect language", "encoder_begin_callback returned false"), which read as
// a broken model (fornax4j#913). Once the call is cancelled its lines go only to a verbose log: the caller has its
// CancellationException. Thread-local, as whisper.cpp logs these from the thread that called whisper_full: another
// thread's transcription, failing for real, still logs. Only whisper.cpp's own lines (each starts with its function's
// name, whisper_...): ggml's, a GPU backend's failure among them, are still shown. native/test/whisper_cancel_log.sh.
thread_local const fornax_whisper * t_transcribing = nullptr;

// whisper.cpp's log, quiet by default: only errors, unless FORNAX_VERBOSE is set (then all but debug lines, as
// whisper.cpp's own logger); made printable either way (fornax_log.h). Set once, by the first model or detector made.
void quiet_logs() {
    static const bool set = [] {
        whisper_log_set([](ggml_log_level level, const char * text, void *) {
            const bool stopping = t_transcribing != nullptr && t_transcribing->cancelled.load() && text
                                  && strncmp(text, "whisper_", 8) == 0;
            bool shown = (level >= GGML_LOG_LEVEL_ERROR && !stopping) || (fornax_log::verbose() && level != GGML_LOG_LEVEL_DEBUG);
            if (shown) fornax_log::print(text);
        }, nullptr);
        return true;
    }();
    (void) set;
}

// Hands every segment not yet reported to the callback. whisper.cpp's own n_new is unreliable with DTW on (its DTW
// branch passes a segment index), so this counts for itself, and transcribe() flushes whatever is left at the end.
void report(fornax_whisper * h) {
    if (!h->segment) return;
    int32_t n = whisper_full_n_segments(h->ctx);
    if (n > h->reported) {
        int32_t first = h->reported;
        h->reported = n;
        h->segment(first, n - first, h->user);
    }
}
}  // namespace

extern "C" {

const char * fornax_whisper_last_error(void) { return g_err.c_str(); }

fornax_whisper * fornax_whisper_create(const char * model_path, int32_t use_gpu, int32_t gpu_device, int32_t flash_attn,
                                   int32_t dtw_preset) {
    if (const char * why = fornax_failed::load_scope::refusal()) { g_err = why; return nullptr; }
    fornax_failed::load_scope loading;
    quiet_logs();
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = use_gpu != 0;
    cp.gpu_device = gpu_device;
    cp.flash_attn = flash_attn != 0 && dtw_preset == 0;
    if (dtw_preset != 0) {
        cp.dtw_token_timestamps = true;
        cp.dtw_aheads_preset = (whisper_alignment_heads_preset) dtw_preset;
    }
    whisper_context * ctx = whisper_init_from_file_with_params(model_path, cp);
    if (!ctx) { g_err = std::string("unable to load whisper model: ") + model_path; return nullptr; }
    auto * h = new fornax_whisper();
    h->ctx = ctx;
    h->dtw = cp.dtw_token_timestamps;
    return h;
}

int32_t fornax_whisper_is_multilingual(fornax_whisper * h) { return whisper_is_multilingual(h->ctx); }

const char * fornax_whisper_model_type(fornax_whisper * h) { return whisper_model_type_readable(h->ctx); }

int32_t fornax_whisper_params_layout(int64_t * size, int64_t * offsets, int32_t n) {
    const int64_t o[] = {
        offsetof(fornax_whisper_params, language), offsetof(fornax_whisper_params, initial_prompt),
        offsetof(fornax_whisper_params, vad_model_path), offsetof(fornax_whisper_params, translate),
        offsetof(fornax_whisper_params, n_threads), offsetof(fornax_whisper_params, beam_size),
        offsetof(fornax_whisper_params, temperature), offsetof(fornax_whisper_params, temperature_inc),
        offsetof(fornax_whisper_params, entropy_thold), offsetof(fornax_whisper_params, logprob_thold),
        offsetof(fornax_whisper_params, no_speech_thold), offsetof(fornax_whisper_params, max_text_ctx),
        offsetof(fornax_whisper_params, suppress_nst), offsetof(fornax_whisper_params, vad_threshold),
        offsetof(fornax_whisper_params, vad_min_speech_ms), offsetof(fornax_whisper_params, vad_min_silence_ms),
        offsetof(fornax_whisper_params, vad_max_speech_s), offsetof(fornax_whisper_params, vad_speech_pad_ms),
        offsetof(fornax_whisper_params, vad_samples_overlap),
    };
    const int32_t count = sizeof o / sizeof o[0];
    *size = sizeof(fornax_whisper_params);
    for (int32_t i = 0; i < n && i < count; i++) offsets[i] = o[i];
    return count;
}

int32_t fornax_whisper_transcribe(fornax_whisper * h, const float * pcm, int32_t n_samples, const fornax_whisper_params * kp,
                                fornax_whisper_progress_cb progress, fornax_whisper_segment_cb segment, void * user) {
    // Every graph of whisper_full's is waited for as it is computed (ggml_backend_sched_graph_compute, and
    // ggml_backend_graph_compute for DTW), so its last one has been when it returns. Segments that the segment callback
    // already had are the caller's to drop. No exception leaves it: whisper_full catches none of its own.
    const int32_t result = fornax_failed::guarded_compute(h->failed, DEAD, THREW, fail, [&]() -> int32_t {
    // whisper_full leaves the last call's spectrogram when there is no audio, and would transcribe it again
    if (!pcm || n_samples <= 0) { g_err = "no audio"; return -103; }
    // Samples that aren't numbers, or whose powers aren't, become token probabilities that aren't: the DTW timestamps sort
    // and index by them, and crash. 2^32 is past any integer sample taken for a float, and, by arithmetic rather than by
    // test, safe: a power spectrum of 400 samples is under (2^32 * 2^9)^2 = 2^82 over 2^8 bins, under a float's 2^128.
    if (!std::all_of(pcm, pcm + n_samples, [](float f) { return std::isfinite(f) && std::fabs(f) <= 4294967296.f; })) {
        g_err = "the audio has samples that aren't numbers, or are far too large: they should be from -1 to 1";
        return -101;
    }
    // it adds temperature_inc until it passes 1: a step too small to reach it never ends, and fills memory meanwhile
    if (!std::isfinite(kp->temperature) || !std::isfinite(kp->temperature_inc) || (kp->temperature_inc > 0 && kp->temperature_inc < 0.001f)) {
        g_err = "temperature must be a number, and its increment 0 or at least 0.001";
        return -101;
    }
    const char * language = kp->language;
    const bool beam = kp->beam_size > 1;
    whisper_full_params p = whisper_full_default_params(beam ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY);
    // past what ggml allows, starting the threads can fail, which ends the process: the ones that started are never joined
    if (kp->n_threads > 0) p.n_threads = std::min(kp->n_threads, GGML_MAX_N_THREADS);
    if (beam) p.beam_search.beam_size = kp->beam_size;
    if (kp->temperature >= 0) p.temperature = kp->temperature;
    p.temperature_inc = kp->temperature_inc;
    p.entropy_thold = kp->entropy_thold;
    p.logprob_thold = kp->logprob_thold;
    p.no_speech_thold = kp->no_speech_thold;
    // no_context only clears the text carried over from the previous whisper_full call: always, since Fornax's
    // transcriptions are independent. Within a call, each window is prompted with up to n_max_text_ctx tokens before it.
    p.no_context = true;
    if (kp->max_text_ctx >= 0) p.n_max_text_ctx = kp->max_text_ctx;
    p.suppress_nst = kp->suppress_nst != 0;
    if (kp->vad_model_path && *kp->vad_model_path) {
        p.vad = true;
        p.vad_model_path = kp->vad_model_path;
        p.vad_params.threshold = kp->vad_threshold;
        p.vad_params.min_speech_duration_ms = kp->vad_min_speech_ms;
        p.vad_params.min_silence_duration_ms = kp->vad_min_silence_ms;
        p.vad_params.max_speech_duration_s = kp->vad_max_speech_s;
        p.vad_params.speech_pad_ms = kp->vad_speech_pad_ms;
        p.vad_params.samples_overlap = kp->vad_samples_overlap;
    }
    p.print_progress = false;
    p.print_realtime = false;
    p.print_timestamps = false;
    p.print_special = false;
    p.token_timestamps = true;
    const bool multilingual = whisper_is_multilingual(h->ctx);
    const bool detect = language == nullptr || *language == '\0' || strcmp(language, "auto") == 0;
    // whisper.cpp takes an unknown language as id -1 and decodes from a garbage prompt, so refuse it here.
    if (!detect && whisper_lang_id(language) < 0) {
        g_err = std::string("unknown language: ") + language;
        return -101;
    }
    if (!multilingual) {
        p.language = "en";
        p.translate = false;
    } else {
        p.language = detect ? "auto" : language;
        p.translate = kp->translate != 0;
    }
    if (kp->initial_prompt && *kp->initial_prompt) p.initial_prompt = kp->initial_prompt;

    h->cancelled = false;
    h->progress = progress;
    h->segment = segment;
    h->user = user;
    h->reported = 0;
    p.abort_callback = [](void * u) { return static_cast<fornax_whisper *>(u)->cancelled.load(); };
    p.abort_callback_user_data = h;
    p.encoder_begin_callback = [](whisper_context *, whisper_state *, void * u) {
        return !static_cast<fornax_whisper *>(u)->cancelled.load();
    };
    p.encoder_begin_callback_user_data = h;
    if (progress) {
        p.progress_callback = [](whisper_context *, whisper_state *, int pct, void * u) {
            auto * hh = static_cast<fornax_whisper *>(u);
            hh->progress(pct, hh->user);
        };
        p.progress_callback_user_data = h;
    }
    if (segment) {
        p.new_segment_callback = [](whisper_context *, whisper_state *, int, void * u) {
            report(static_cast<fornax_whisper *>(u));
        };
        p.new_segment_callback_user_data = h;
    }

    struct transcribing {   // set for whisper_full alone, however it ends
        explicit transcribing(const fornax_whisper * h) { t_transcribing = h; }
        ~transcribing() { t_transcribing = nullptr; }
    };
    int rc;
    {
        transcribing scope(h);
        rc = whisper_full(h->ctx, p, pcm, n_samples);
    }
    if (h->cancelled) rc = -100;
    if (rc != 0) {
        g_err = h->cancelled ? "cancelled" : "whisper_full failed: " + std::to_string(rc);
        // whisper.cpp loads the VAD model on first use and fails the whole call when it can't
        if (!h->cancelled && p.vad) g_err += std::string(" (VAD model: ") + p.vad_model_path + ")";
    } else {
        report(h);
        if (progress) progress(100, user);
    }
    return rc;
    });
    h->progress = nullptr;
    h->segment = nullptr;
    h->user = nullptr;
    return result;
}

int32_t fornax_whisper_knows_language(const char * code) {
    quiet_logs();   // whisper_lang_id logs a code it doesn't know, perhaps before any model is made
    return code && whisper_lang_id(code) >= 0 ? 1 : 0;
}

void fornax_whisper_cancel(fornax_whisper * h) { h->cancelled = true; }

const char * fornax_whisper_language(fornax_whisper * h) { return whisper_lang_str(whisper_full_lang_id(h->ctx)); }

int32_t fornax_whisper_n_segments(fornax_whisper * h) { return whisper_full_n_segments(h->ctx); }
int64_t fornax_whisper_segment_t0(fornax_whisper * h, int32_t s) { return whisper_full_get_segment_t0(h->ctx, s); }
int64_t fornax_whisper_segment_t1(fornax_whisper * h, int32_t s) { return whisper_full_get_segment_t1(h->ctx, s); }
const char * fornax_whisper_segment_text(fornax_whisper * h, int32_t s) { return whisper_full_get_segment_text(h->ctx, s); }
int32_t fornax_whisper_n_tokens(fornax_whisper * h, int32_t s) { return whisper_full_n_tokens(h->ctx, s); }

int32_t fornax_whisper_n_vad_segments(fornax_whisper * h) { return whisper_full_n_vad_segments(h->ctx); }
int64_t fornax_whisper_vad_segment_t0(fornax_whisper * h, int32_t s) { return whisper_full_get_vad_segment_t0(h->ctx, s); }
int64_t fornax_whisper_vad_segment_t1(fornax_whisper * h, int32_t s) { return whisper_full_get_vad_segment_t1(h->ctx, s); }

const char * fornax_whisper_token(fornax_whisper * h, int32_t s, int32_t t, int32_t * special, float * p, int64_t * t0,
                                int64_t * t1, int64_t * t_dtw) {
    whisper_token_data d = whisper_full_get_token_data(h->ctx, s, t);
    *special = d.id >= whisper_token_eot(h->ctx);
    *p = d.p;
    *t0 = whisper_full_get_token_t0(h->ctx, s, t);
    *t1 = whisper_full_get_token_t1(h->ctx, s, t);
    *t_dtw = h->dtw ? d.t_dtw : -1;
    return whisper_full_get_token_text(h->ctx, s, t);
}

int32_t fornax_whisper_destroy(fornax_whisper * h) {
    if (!h) return 0;
    // A failed model is freed too, unless its free fails part-way (fornax_failed.h's guarded_close): what is left is kept
    // then, until the process ends.
    if (!fornax_failed::guarded_close(h->failed, [&] { if (h->ctx) whisper_free(h->ctx); })) return fail(fornax_failed::KEPT, DEAD);
    delete h;
    return 0;
}

}  // extern "C"

// ---- voice activity detection ----

struct fornax_whisper_vad {
    whisper_vad_context * ctx = nullptr;
    fornax_failed::breaker failed;  // as a model's: open once a call failed part-way (fornax_failed.h)
};

namespace {
// Silero's frame at 16 kHz. whisper.cpp reads its own from the model file (whisper_vad_context's n_window) but has no
// call that gives it, so the detector checks, when it is made, that its model's frame is this one.
const int32_t VAD_FRAME = 512;

// The number of probabilities whisper.cpp gives for n samples of silence: one per frame, the last padded.
int probes(whisper_vad_context * ctx, int n) {
    std::vector<float> zeros(n, 0.0f);
    if (!whisper_vad_detect_speech(ctx, zeros.data(), n)) return -1;
    return whisper_vad_n_probs(ctx);
}
}  // namespace

extern "C" {

fornax_whisper_vad * fornax_whisper_vad_create(const char * model_path, int32_t n_threads) {
    if (const char * why = fornax_failed::load_scope::refusal()) { g_err = why; return nullptr; }
    fornax_failed::load_scope loading;
    quiet_logs();
    whisper_vad_context * ctx = nullptr;
    try {
        whisper_vad_context_params cp = whisper_vad_default_context_params();
        // past what ggml allows, starting the threads can fail, which ends the process (as for transcribe)
        if (n_threads > 0) cp.n_threads = std::min(n_threads, GGML_MAX_N_THREADS);
        cp.use_gpu = false;   // whisper.cpp runs its VAD on the CPU whatever this says; said so, all the same
        ctx = whisper_vad_init_from_file_with_params(model_path, cp);
        if (!ctx) { g_err = std::string("unable to load the VAD model: ") + model_path; return nullptr; }
        // a frame of VAD_FRAME samples gives one probability, and one sample more two: the model's frame is VAD_FRAME
        const int one = probes(ctx, VAD_FRAME), two = one < 0 ? -1 : probes(ctx, VAD_FRAME + 1);
        if (one != 1 || two != 2) {
            whisper_vad_free(ctx);
            g_err = two < 0 ? std::string("unable to run the VAD model: ") + model_path
                    : std::string("not a Silero VAD model with ") + std::to_string(VAD_FRAME) + "-sample frames at 16 kHz: " + model_path;
            return nullptr;
        }
        whisper_vad_reset_state(ctx);
        auto * v = new fornax_whisper_vad();
        v->ctx = ctx;
        return v;
    } catch (const std::exception & e) {
        if (ctx) whisper_vad_free(ctx);
        g_err = std::string("unable to load the VAD model: ") + model_path + ": " + e.what();
        return nullptr;
    } catch (...) {
        if (ctx) whisper_vad_free(ctx);
        g_err = std::string("unable to load the VAD model: ") + model_path;
        return nullptr;
    }
}

int32_t fornax_whisper_vad_frame_samples(fornax_whisper_vad *) { return VAD_FRAME; }

int32_t fornax_whisper_vad_probs(fornax_whisper_vad * v, const float * pcm16k, int32_t n_samples, float * out, int32_t max) {
    return fornax_failed::guarded_compute(v->failed, DEAD, THREW, fail, [&]() -> int32_t {
        // whole frames only: whisper.cpp pads a part frame with zeros, and its state would then have heard silence that
        // wasn't there; the caller keeps the rest for the next call
        if (n_samples < 0 || n_samples % VAD_FRAME != 0) {
            g_err = "the audio must be whole frames of " + std::to_string(VAD_FRAME) + " samples, not " + std::to_string(n_samples);
            return -101;
        }
        const int32_t n = n_samples / VAD_FRAME;
        if (n > max) { g_err = "room for " + std::to_string(max) + " probabilities, not " + std::to_string(n); return -101; }
        if (n == 0) return 0;
        if (!whisper_vad_detect_speech_no_reset(v->ctx, pcm16k, n_samples)) {
            g_err = "whisper_vad_detect_speech failed";
            return THREW;
        }
        if (whisper_vad_n_probs(v->ctx) != n) { g_err = "whisper.cpp's VAD gave another number of frames"; return THREW; }
        std::copy(whisper_vad_probs(v->ctx), whisper_vad_probs(v->ctx) + n, out);
        return n;
    });
}

void fornax_whisper_vad_reset(fornax_whisper_vad * v) { whisper_vad_reset_state(v->ctx); }

int32_t fornax_whisper_vad_destroy(fornax_whisper_vad * v) {
    if (!v) return 0;
    if (!fornax_failed::guarded_close(v->failed, [&] { if (v->ctx) whisper_vad_free(v->ctx); })) return fail(fornax_failed::KEPT, DEAD);
    delete v;
    return 0;
}

}  // extern "C"
