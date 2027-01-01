// Follows llama.cpp's tools/tts/tts.cpp (the reference loop) and the server's process_tts_slots() (streaming).
#include <algorithm>
#include <cctype>
#include <cmath>
#include <fstream>
#include <iterator>
#include "fornax_tts.h"
#include "fornax_log.h"
#include "fornax_failed.h"
#include "chat.h"
#include "common.h"
#include "llama.h"
#include "log.h"
#include "fornax_llama_load.h"
#include "fornax_llama_vocab.h"
#include "mtmd.h"
#include "mtmd-helper.h"
#include "sampling.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

namespace {
thread_local std::string g_err;
// What mtmd may do with a media file: decode it itself. Left to itself, it hands whatever it can't decode to ffprobe and
// ffmpeg, and a playlist or a manifest has those open the files and URLs it names. Fornax builds mtmd without them
// (MTMD_VIDEO=OFF, which alone covers WebP); in a build that has them, a decoder that refuses everything is asked instead.
mtmd_helper_init_opt no_video() {
    static const mtmd_helper_video_decoder refuses = [] {
        mtmd_helper_video_decoder d = {};
        d.open = [](void *, const char *, const unsigned char *, size_t, mtmd_helper_video_stream_info *) -> void * { return nullptr; };
        d.read_frame = [](void *, unsigned char *, uint32_t, uint32_t) { return false; };
        d.close = [](void *) {};
        return d;
    }();
    mtmd_helper_init_opt opt = mtmd_helper_init_opt_default();
    opt.video_params.decoder = &refuses;
    return opt;
}

int fail(const std::string & e, int rc) { g_err = e; return rc; }

// Runs what a call does apart from computing (reading the clip, the prompt, allocating): an exception there fails the
// call, where crossing the C boundary would end the process. failed is what the function returns for one.
template <class R, class F>
R guarded(const char * what, R failed, F && body) noexcept {
    try {
        return body();
    } catch (const std::exception & e) {
        try { g_err = std::string(what) + ": " + e.what(); } catch (...) { g_err.clear(); }
    }
    return failed;
}
}  // namespace

namespace {
const char * const NONFINITE = "the model made audio that isn't numbers";
// A call whose computation failed part-way, and every later one (fornax_failed.h): llama's code too.
const int DEAD = 17;
}  // namespace

struct fornax_tts {
    fornax_failed::breaker failed;  // open once a call failed part-way: every later one is refused (fornax_failed.h)
    common_params params;
    common_init_result_ptr init;
    llama_model *   model = nullptr;
    llama_context * lctx  = nullptr;
    mtmd_context *  mctx  = nullptr;
    mtmd_helper_gen_audio * gen = nullptr;
    common_chat_templates_ptr tmpls;
    mtmd_gen_audio_info info{};
};

namespace {
// Frees what a handle holds, for a load that failed (in its scope: what a failed compute leaves is kept) or a close. A wait
// may throw here, another model having lost the device: what is left is kept then.
void release(fornax_tts * h) {
    if (h->lctx) try { llama_synchronize(h->lctx); } catch (...) {}
    if (fornax_failed::scope::threw()) return;
    if (h->gen) mtmd_helper_gen_audio_free(h->gen);
    h->tmpls.reset();
    if (h->mctx && !fornax_failed::scope::threw()) mtmd_free(h->mctx);
    if (!fornax_failed::scope::threw()) h->init.reset();
}

// A load that failed.
void discard(fornax_tts * h) {
    release(h);
    delete h;
}
}  // namespace

extern "C" {

const char * fornax_tts_last_error(void) { return g_err.c_str(); }

fornax_tts * fornax_tts_create(const char * model_path, const char * mmproj_path, int n_gpu_layers, int n_ctx) {
    if (const char * why = fornax_failed::load_scope::refusal()) { g_err = why; return nullptr; }
    fornax_failed::load_scope loading;
    static bool inited = false;
    if (!inited) {
        // Quiet by default: only errors, unless FORNAX_VERBOSE is set; made printable either way (fornax_log.h).
        llama_log_set([](ggml_log_level level, const char * text, void *) {
            fornax_load::note(level >= GGML_LOG_LEVEL_ERROR, text);   // why a load fails (fornax_llama_load.h)
            if (level >= GGML_LOG_LEVEL_ERROR || fornax_log::verbose()) fornax_log::print(text);
        }, nullptr);
        // mtmd's: with FORNAX_VERBOSE, through common's logger, which prints them made printable (patch 0015 to
        // llama.cpp), in its colours, in order with its own lines.
        if (fornax_log::verbose()) {
            mtmd_helper_log_set(common_log_default_callback, nullptr);
        } else {
            mtmd_helper_log_set([](ggml_log_level level, const char * text, void *) {
                if (level >= GGML_LOG_LEVEL_ERROR) fornax_log::print(text);
            }, nullptr);
            common_log_set_verbosity_thold(-1);
        }
        llama_backend_init();
        inited = true;
    }
    auto * h = new fornax_tts();
    common_params & p = h->params;
    p.model.path  = model_path;
    p.mmproj.path = mmproj_path;
    p.n_gpu_layers = n_gpu_layers < 0 ? -2 : n_gpu_layers;  // <= -2 is all
    if (n_ctx > 0) p.n_ctx = n_ctx;
    p.embedding = true;  // the audio pipeline reads the backbone's hidden states
    p.warmup = false;
    if (!getenv("FORNAX_VERBOSE")) p.load_progress_callback = [](float, void *) { return true; };  // no loading dots
    // llama-tts's defaults (common/arg.cpp, LLAMA_EXAMPLE_TTS)
    p.sampling.penalty_repeat = 1.05f;
    p.sampling.penalty_last_n = -1;
    // what common_params_parse() finishes off after the arguments: thread counts from the hardware
    postprocess_cpu_params(p.cpuparams, nullptr);
    postprocess_cpu_params(p.cpuparams_batch, &p.cpuparams);

    // A model whose vocabulary would end the process is refused (fornax_llama_vocab.h): before llama.cpp loads it, when
    // its header says so, or after.
    if (std::string why = fornax_vocab::header_refusal(model_path); !why.empty()) { g_err = why; delete h; return nullptr; }
    fornax_load::scope noting;   // llama.cpp's reason, for a model it can't load (fornax_llama_load.h)
    try {
        h->init = common_init_from_params(p);
    } catch (const std::exception & e) {
        g_err = std::string("load: ") + e.what();
        delete h;
        return nullptr;
    }
    h->model = h->init ? h->init->model() : nullptr;
    h->lctx  = h->init ? h->init->context() : nullptr;
    if (!h->model) { g_err = fornax_load::refusal(noting.errors(), model_path); discard(h); return nullptr; }
    if (!h->lctx) { g_err = std::string("unable to load model: ") + model_path; discard(h); return nullptr; }
    if (std::string why = fornax_vocab::loaded_refusal(llama_model_get_vocab(h->model), model_path); !why.empty()) {
        g_err = why;
        discard(h);
        return nullptr;
    }

    mtmd_context_params mp = mtmd_context_params_default();
    mp.use_gpu   = p.mmproj_use_gpu;
    mp.n_threads = p.cpuparams.n_threads;
    mp.warmup    = false;
    h->mctx = mtmd_init_from_file(mmproj_path, h->model, mp);
    if (!h->mctx) { g_err = std::string("unable to load mmproj: ") + mmproj_path; discard(h); return nullptr; }
    h->info = mtmd_gen_audio_get_info(h->mctx);
    if (h->info.type == MTMD_GEN_AUDIO_TYPE_NONE) {
        g_err = std::string("the mmproj does not generate audio: ") + mmproj_path;
        discard(h);
        return nullptr;
    }
    // Chatterbox starts its speech with the backbone's BOS, whether or not its tokenizer adds one (mtmd-helper-gen.cpp),
    // so a backbone without one is refused here as loaded_refusal refuses the others.
    if (const llama_vocab * v = llama_model_get_vocab(h->model); h->info.type == MTMD_GEN_AUDIO_TYPE_CHATTERBOX
            && (llama_vocab_bos(v) < 0 || llama_vocab_bos(v) >= llama_vocab_n_tokens(v))) {
        g_err = std::string("the model has no start-of-speech token (a BOS, or one out of its range), which Chatterbox "
                            "speech starts with: ") + model_path;
        fornax_tts_destroy(h);
        return nullptr;
    }
    h->gen = mtmd_helper_gen_audio_init(h->lctx, h->mctx);
    if (!h->gen) { g_err = "the context cannot run this model's audio pipeline (context too small?)"; discard(h); return nullptr; }
    try {
        h->tmpls = common_chat_templates_init(h->model, "");
    } catch (const std::exception & e) {
        g_err = std::string("chat template: ") + e.what();
        discard(h);
        return nullptr;
    }
    return h;
}

void fornax_tts_info(fornax_tts * h, int32_t * sample_rate, int32_t * n_channels, int32_t * n_voices) {
    if (sample_rate) *sample_rate = h->info.sample_rate;
    if (n_channels) *n_channels = h->info.n_channels;
    if (n_voices) *n_voices = h->info.n_voices;
}

const char * fornax_tts_voice_name(fornax_tts * h, int32_t idx) { return mtmd_gen_audio_voice_name(h->mctx, idx); }

int fornax_tts_speak(fornax_tts * h, const char * text, const char * voice_c, const char * lang_c, float temperature,
                   uint32_t seed, float speed, int32_t max_frames, fornax_tts_audio_cb cb, void * user,
                   float ** out_pcm, int64_t * out_n_frames, int32_t * out_n_generated) {
    *out_pcm = nullptr;
    *out_n_frames = 0;
    if (out_n_generated) *out_n_generated = 0;
    // A computation that fails part-way fails the call (DEAD, fornax_failed.h) whatever it returns, its audio dropped.
    // Audio already streamed to cb is the caller's to drop.
    const int rc = fornax_failed::guarded_compute(h->failed, DEAD, 13, fail, [&] {
    const int spoken = guarded("speech", 13, [&]() -> int {
    if (!text || !*text) return fail("no text to speak", 1);
    std::string voice = voice_c ? voice_c : "", lang = lang_c ? lang_c : "";

    // A voice of "@<file>" is a reference clip to speak like (wav or mp3; VoxCPM2 and Qwen3-TTS clone it). A
    // "<file>.txt" beside it, holding what the clip says, lets the model continue that speaker rather than only
    // imitate the sound, which keeps an accent much steadier. Otherwise a model with predefined voices speaks with
    // one (the first by default); others name the voice in the prompt.
    mtmd::bitmap_ptr speaker;
    std::string speaker_text;
    if (!voice.empty() && voice[0] == '@') {
        if (std::ifstream said(voice.substr(1) + ".txt"); said) {
            speaker_text.assign(std::istreambuf_iterator<char>(said), {});
            while (!speaker_text.empty() && std::isspace((unsigned char) speaker_text.back())) speaker_text.pop_back();
        }
        auto wrapper = mtmd_helper_bitmap_init_from_file(h->mctx, voice.c_str() + 1, false, no_video());
        speaker.reset(wrapper.bitmap);
        mtmd_helper::video_ptr video(wrapper.video_ctx);   // freed here: a clip is sound
        if (!speaker || video) return fail("failed to load the reference clip " + voice.substr(1), 2);
        if (!mtmd_bitmap_is_audio(wrapper.bitmap)) return fail("the reference clip " + voice.substr(1) + " is not audio", 2);
        // Encoding the clip asserts that it holds more than one sample (at the model's rate), which aborts the process
        if (mtmd_bitmap_get_n_bytes(wrapper.bitmap) < 2 * sizeof(float))
            return fail("the reference clip " + voice.substr(1) + " is too short", 2);
        // Samples that aren't numbers, or whose powers aren't, crash a speaker encoder or the sampling after it. 2^32 is past
        // any integer sample taken for a float, and, by arithmetic rather than by test, safe (as in fornax_llama.cpp).
        const float * first = (const float *) mtmd_bitmap_get_data(speaker.get());
        if (!std::all_of(first, first + mtmd_bitmap_get_n_bytes(speaker.get()) / sizeof(float),
                         [](float f) { return std::isfinite(f) && std::fabs(f) <= 4294967296.f; }))
            return fail("the reference clip " + voice.substr(1) + " has samples that aren't numbers, or are far too large: they should be from -1 to 1", 2);
        // A very short clip gets silence up to a tenth of a second: a speaker encoder has a minimum of its own, which
        // it may assert instead of failing.
        const int rate = mtmd_get_audio_sample_rate(h->mctx);
        const size_t n = mtmd_bitmap_get_n_bytes(speaker.get()) / sizeof(float), least = rate > 0 ? (size_t) rate / 10 : 0;
        if (n < least) {
            const float * clip = (const float *) mtmd_bitmap_get_data(speaker.get());
            std::vector<float> padded(least, 0.0f);
            std::copy(clip, clip + n, padded.begin());
            speaker.reset(mtmd_bitmap_init_from_audio(padded.size(), padded.data()));
        }
        voice.clear();
    } else if (h->info.n_voices > 0) {
        if (voice.empty()) voice = mtmd_gen_audio_voice_name(h->mctx, 0);
        speaker.reset(mtmd_gen_audio_get_voice(h->mctx, voice.c_str()));
        if (!speaker) {
            std::string names;
            for (int32_t i = 0; const char * n = mtmd_gen_audio_voice_name(h->mctx, i); i++) names += std::string(i ? ", " : "") + n;
            return fail("unknown voice \"" + voice + "\", the model has: " + names, 2);
        }
    }

    std::string prompt;
    try {
        prompt = common_chat_get_tts_prompt(h->tmpls.get(), text, lang, voice, [&](const std::string & word) {
            char buf[512];
            return mtmd_gen_audio_g2p(h->mctx, word.c_str(), buf, sizeof(buf)) > 0 ? std::string(buf) : std::string();
        });
    } catch (const std::exception & e) {
        return fail(std::string("failed to prepare the text to speak: ") + e.what(), 3);
    }
    if (prompt.empty()) prompt = text;

    llama_memory_clear(llama_get_memory(h->lctx), true);
    mtmd_helper_gen_audio_reset(h->gen);
    llama_set_embeddings(h->lctx, true);

    const bool stream = cb != nullptr;
    mtmd_helper_gen_audio_inp inp = mtmd_helper_gen_audio_inp_default();
    inp.stream      = stream;
    inp.seq_id      = 0;
    inp.prompt      = prompt.c_str();
    inp.prompt_len  = prompt.size();
    inp.speaker_ref = speaker.get();
    inp.speaker_ref_text = speaker_text.empty() ? nullptr : speaker_text.c_str();
    inp.lang        = lang.empty() ? nullptr : lang.c_str();
    inp.top_k       = h->params.sampling.top_k;
    inp.top_p       = h->params.sampling.top_p;
    inp.seed        = seed;
    if (temperature >= 0) inp.temp = temperature;
    if (speed > 0) inp.speed = speed;
    inp.out_type    = MTMD_HELPER_GEN_AUDIO_OUTTYPE_PCM;
    if (int r = (mtmd_helper_gen_audio_set_input(h->gen, &inp)); r != 0)
        return fail(r == 2 ? "the model does not take these settings (speed?)" : "set_input failed", 4);

    common_params_sampling sp = h->params.sampling;
    sp.seed = seed;
    if (temperature >= 0) sp.temp = temperature;
    common_sampler_ptr smpl(common_sampler_init(h->model, sp));
    if (!smpl) return fail("failed to initialise the sampler", 5);

    for (;;) {
        int32_t r = (mtmd_helper_gen_audio_step_prompt(h->gen, llama_n_batch(h->lctx)));
        if (r < 0) return fail("prompt processing failed", 6);
        if (r == 0) break;
    }

    std::vector<float> pcm;
    const int32_t ch = h->info.n_channels > 0 ? h->info.n_channels : 1;
    bool cancelled = false, nonfinite = false;
    // Appends the audio decoded since the last call; in stream mode also hands it to cb.
    auto take = [&]() -> int {
        int32_t rate = 0;
        const char * data = nullptr;
        size_t len = 0;
        if ((mtmd_helper_gen_audio_get_output(h->gen, &rate, &data, &len, nullptr)) != 0) return 1;
        if (len == 0) return 0;
        const float * f = (const float *) data;
        const size_t n = len / sizeof(float);
        if (!std::all_of(f, f + n, [](float x) { return std::isfinite(x); })) { nonfinite = true; return 1; }  // before cb hears it
        if (stream && !cancelled && cb(f, (int64_t) (n / ch), ch, user) != 0) cancelled = true;
        pcm.insert(pcm.end(), f, f + n);
        return 0;
    };

    auto sample = [&]() {
        llama_token t = ((llama_synchronize(h->lctx), 0), common_sampler_sample(smpl.get(), h->lctx, -1));
        common_sampler_accept(smpl.get(), t, true);
        return t;
    };
    const int32_t n_model = mtmd_helper_gen_audio_max_frames(h->gen);
    const int32_t limit = max_frames > 0 ? max_frames : n_model > 0 ? n_model : INT32_MAX;
    llama_token sampled = sample();
    // h_state is only valid until the next decode, the next step_gen() reads it after we sample
    const float * e = (llama_get_embeddings_ith(h->lctx, -1));
    if (!e) return fail("the backbone gave no hidden state for the prompt", 11);
    std::vector<float> h_prompt(e, e + llama_model_n_embd(h->model));
    const float * h_state = h_prompt.data();
    int n_frames = 0;
    bool stop = false;
    while (!stop && !cancelled && n_frames < limit) {
        const float * h_next = nullptr;
        if ((mtmd_helper_gen_audio_step_gen(h->gen, sampled, h_state, &h_next, &stop)) != 0)
            return fail("step_gen failed at frame " + std::to_string(n_frames), 7);
        if (!h_next) break;  // stopped without a new frame
        n_frames++;
        h_state = h_next;
        if (!stop) sampled = sample();
        if (stream && take() != 0) return nonfinite ? fail(NONFINITE, 14) : fail("streaming output failed", 8);
    }
    if (stream && (mtmd_helper_gen_audio_flush(h->gen)) != 0) return fail("flush failed", 9);
    if (take() != 0) return nonfinite ? fail(NONFINITE, 14) : fail("get_output failed", 10);

    if (out_n_generated) *out_n_generated = n_frames;
    *out_n_frames = (int64_t) (pcm.size() / ch);
    *out_pcm = (float *) malloc(std::max<size_t>(1, pcm.size()) * sizeof(float));
    if (!*out_pcm) { *out_n_frames = 0; return fail("out of memory for the audio", 12); }
    if (!pcm.empty()) memcpy(*out_pcm, pcm.data(), pcm.size() * sizeof(float));
    return 0;
    });
    // The backbone's last decode may not have been waited for: a step_gen that stops, or one that fails, can leave a
    // decode whose hidden state nobody reads (llama_get_embeddings_ith would have waited). Waited for here, before the
    // breaker's check, so a Metal failure of it is seen; not after a throw, which would submit what is half recorded.
    // mtmd's own graphs and contexts are waited for as they run (ggml_backend_sched_graph_compute, and
    // llama_get_embeddings after each of their decodes).
    if (!fornax_failed::scope::threw()) llama_synchronize(h->lctx);
    return spoken;
    });
    if (rc == DEAD) {
        free(*out_pcm);
        *out_pcm = nullptr;
        *out_n_frames = 0;
        if (out_n_generated) *out_n_generated = 0;
    }
    return rc;
}

void fornax_tts_free(void * p) { free(p); }

#ifdef FORNAX_TEST_THROW  // a test build's alone: see ggml-backend.cpp's patch
void fornax_test_throw_at(int n);
void fornax_test_fail_at(int n);
void fornax_test_any_at(int n);
int fornax_test_count(int what);
void fornax_tts_test_throw_at(int n) { fornax_test_throw_at(n); }
void fornax_tts_test_fail_at(int n) { fornax_test_fail_at(n); }
void fornax_tts_test_any_at(int n) { fornax_test_any_at(n); }
int fornax_tts_test_count(int what) { return fornax_test_count(what); }
#endif
#ifdef FORNAX_GPU_TEST_COUNTER  // a test build's alone: the Metal failure count, moved by hand (fornax_failed.h)
static std::atomic<uint64_t> g_gpu_test_failures{0};
uint64_t fornax_gpu_test_failures(void) { return g_gpu_test_failures.load(); }
void fornax_tts_test_gpu_fail(void) { g_gpu_test_failures++; }
#endif

int fornax_tts_failed(fornax_tts * h) { return h->failed.open() ? 1 : 0; }

int fornax_tts_destroy(fornax_tts * h) {
    if (!h) return 0;
    // A failed model is freed too, unless its free fails part-way (fornax_failed.h's guarded_close).
    if (!fornax_failed::guarded_close(h->failed, [&] { release(h); })) return fail(fornax_failed::KEPT, DEAD);
    delete h;
    return 0;
}

}  // extern "C"
