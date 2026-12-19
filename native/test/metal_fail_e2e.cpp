// End to end, for patch 0019 and each shim's check (fornax_failed.h), on a Mac and a test build only: a library built with
// GGML_METAL_TEST_FAIL_NTH=n, whose nth Metal command buffer counts as failed. Makes repeated calls on a small model, and
// expects the calls before the first failure to succeed, that one to fail with the engine's GPU code, and every call after
// it to fail with the same code at once (the model's breaker, fornax_failed.h): never 0 with stale output, nor another code.
//
//   metal_fail_e2e <engine> <library> <model files...>     (run by native/test/metal_fail_e2e.sh)
//
//   llama   <lib> <model.gguf>                       code 17
//   whisper <lib> <ggml-*.bin>                       code -104
//   tts     <lib> <model.gguf> <mmproj.gguf>         code 17
//   demucs  <lib> <htdemucs.gguf>                    code 1002
//   acestep <lib> <text_encoder> <dit> <vae>         code 1002
//   yue2    <lib> <model> <vae>                      code 1002
//
// Env: CALLS (default per engine below). Exit 0 when as expected, 1 when not, 2 on a setup error.
#include <dlfcn.h>

#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <string>
#include <vector>

namespace {
void * lib;

template <class F>
F sym(const char * name) {
    void * p = dlsym(lib, name);
    if (!p) { fprintf(stderr, "no %s: %s\n", name, dlerror()); exit(2); }
    return (F) p;
}

int calls(int dflt) { const char * c = getenv("CALLS"); return c && atoi(c) > 0 ? atoi(c) : dflt; }

// Runs call n times, prints each code, and judges: the calls before the first GPU code succeed, and every call from it on
// fails with the GPU code (the model's breaker), none with another code or 0.
int judge(const char * engine, int code, int n, const std::function<int(std::string &)> & call) {
    int first = 0, bad_before = 0, bad_after = 0;
    for (int i = 1; i <= n; i++) {
        std::string err;
        const int rc = call(err);
        printf("%s call %d: rc %d%s%s\n", engine, i, rc, rc ? ": " : "", rc ? err.c_str() : "");
        fflush(stdout);
        if (!first && rc == code) first = i;
        else if (!first && rc != 0) bad_before++;
        else if (first && rc != code) bad_after++;
    }
    if (first && first < n && bad_before == 0 && bad_after == 0) {
        printf("ok: %s: calls 1 to %d succeeded, %d to %d failed with %d\n", engine, first - 1, first, n, code);
        return 0;
    }
    if (!first && bad_before == 0) printf("NOT AS EXPECTED: %s: no call failed with %d (n past these calls' buffers? lower it, or raise CALLS)\n", engine, code);
    else if (first == n && bad_before == 0) printf("NOT AS EXPECTED: %s: only the last call failed, so no call after it shows the breaker: raise CALLS or lower n\n", engine);
    else printf("NOT AS EXPECTED: %s: first GPU failure at call %d, %d other failure(s) before it, %d call(s) after it not %d\n", engine, first, bad_before, bad_after, code);
    return 1;
}

// Audio that isn't silence: a few tones and a little noise, the same every run.
std::vector<float> sound(int64_t frames, int rate, int channels) {
    std::vector<float> s((size_t) frames * channels);
    uint32_t x = 12345;
    for (int c = 0; c < channels; c++)
        for (int64_t i = 0; i < frames; i++) {
            x = x * 1664525u + 1013904223u;
            const double t = (double) i / rate;
            s[(size_t) c * frames + i] = (float) (0.3 * sin(2 * M_PI * 220 * t) + 0.2 * sin(2 * M_PI * (330 + 110 * c) * t)
                                                  + 0.05 * ((x >> 8) / 16777216.0 - 0.5));
        }
    return s;
}

int llama(char ** f) {
    typedef void * H;
    auto create = sym<H (*)(const char *, int, int, int)>("fornax_llama_create");
    auto complete = sym<int (*)(H, const char *, int, float, float, float, uint32_t, void *, void *, char **, int *, int *)>("fornax_llama_complete");
    auto err = sym<const char * (*)()>("fornax_llama_last_error");
    auto ffree = sym<void (*)(void *)>("fornax_llama_free");
    auto destroy = sym<void (*)(H)>("fornax_llama_destroy");
    H h = create(f[0], -1, 512, 1);
    if (!h) { printf("create: %s\n", err()); return 2; }
    int r = judge("llama", 17, calls(12), [&](std::string & e) {
        char unset = 0, * text = &unset;  // the call sets it, a refused one too
        int np = 0, ng = 0;
        int rc = complete(h, "The sky is", 4, 0.0f, 1.0f, 0.0f, 1, nullptr, nullptr, &text, &np, &ng);
        if (text == &unset) { e = "out_text left unset"; return -1; }
        if (rc) e = err();
        if (text) ffree(text);
        return rc;
    });
    destroy(h);
    return r;
}

int whisper(char ** f) {
    // fornax_whisper.h's fornax_whisper_params, checked against the library's own layout below
    struct params {
        const char * language, * initial_prompt, * vad_model_path;
        int32_t translate, n_threads, beam_size;
        float temperature, temperature_inc, entropy_thold, logprob_thold, no_speech_thold;
        int32_t max_text_ctx, suppress_nst;
        float vad_threshold; int32_t vad_min_speech_ms, vad_min_silence_ms; float vad_max_speech_s;
        int32_t vad_speech_pad_ms; float vad_samples_overlap;
    };
    typedef void * H;
    auto layout = sym<int32_t (*)(int64_t *, int64_t *, int32_t)>("fornax_whisper_params_layout");
    int64_t size = 0;
    layout(&size, nullptr, 0);
    if (size != (int64_t) sizeof(params)) { printf("fornax_whisper_params is %lld bytes, this driver's %zu\n", (long long) size, sizeof(params)); return 2; }
    auto create = sym<H (*)(const char *, int32_t, int32_t, int32_t, int32_t)>("fornax_whisper_create");
    auto transcribe = sym<int32_t (*)(H, const float *, int32_t, const params *, void *, void *, void *)>("fornax_whisper_transcribe");
    auto err = sym<const char * (*)()>("fornax_whisper_last_error");
    auto destroy = sym<void (*)(H)>("fornax_whisper_destroy");
    H h = create(f[0], 1, 0, 1, 0);
    if (!h) { printf("create: %s\n", err()); return 2; }
    // whisper.cpp's defaults (as Fornax's Java passes them), greedy, no fallback, 3 s of tones
    params p{};
    p.language = "en"; p.beam_size = 1; p.temperature = 0; p.temperature_inc = 0;
    p.entropy_thold = 2.4f; p.logprob_thold = -1; p.no_speech_thold = 0.6f; p.max_text_ctx = -1;
    std::vector<float> pcm = sound(3 * 16000, 16000, 1);
    int r = judge("whisper", -104, calls(8), [&](std::string & e) {
        int rc = transcribe(h, pcm.data(), (int32_t) pcm.size(), &p, nullptr, nullptr, nullptr);
        if (rc) e = err();
        return rc;
    });
    destroy(h);
    return r;
}

int tts(char ** f) {
    typedef void * H;
    auto create = sym<H (*)(const char *, const char *, int, int)>("fornax_tts_create");
    auto speak = sym<int (*)(H, const char *, const char *, const char *, float, uint32_t, float, int32_t, void *, void *,
                             float **, int64_t *, int32_t *)>("fornax_tts_speak");
    auto err = sym<const char * (*)()>("fornax_tts_last_error");
    auto ffree = sym<void (*)(void *)>("fornax_tts_free");
    auto destroy = sym<void (*)(H)>("fornax_tts_destroy");
    H h = create(f[0], f[1], -1, 0);
    if (!h) { printf("create: %s\n", err()); return 2; }
    int r = judge("tts", 17, calls(8), [&](std::string & e) {
        float * pcm = nullptr; int64_t n = 0; int32_t gen = 0;
        int rc = speak(h, "Hello there.", nullptr, nullptr, 0.0f, 1, 0.0f, 0, nullptr, nullptr, &pcm, &n, &gen);
        if (rc) e = err();
        if (pcm) ffree(pcm);
        if (rc == 17 && (pcm || n || gen)) { e = "a GPU failure left output set"; return -1; }  // dropped, all of it
        return rc;
    });
    destroy(h);
    return r;
}

// fornax_engine.h's single-model contract
struct engine_input { const float * samples; int64_t frames; int32_t channels; int32_t sample_rate; };
struct engine_output { char * json; float * samples; int64_t frames; int32_t channels; int32_t sample_rate; };

int single(const char * engine, const char * prefix, int code, int dflt_calls, const std::string & config,
           const std::string & request, const engine_input * in) {
    typedef void * H;
    auto p = [&](const char * s) { return std::string(prefix) + s; };
    auto open = sym<H (*)(const char *)>(p("_open").c_str());
    auto run = sym<int (*)(H, const char *, const engine_input *, engine_output *, void *, void *)>(p("_run").c_str());
    auto err = sym<const char * (*)()>(p("_last_error").c_str());
    auto ffree = sym<void (*)(void *)>(p("_free").c_str());
    auto close = sym<void (*)(H)>(p("_close").c_str());
    H h = open(config.c_str());
    if (!h) { printf("open: %s\n", err()); return 2; }
    int r = judge(engine, code, calls(dflt_calls), [&](std::string & e) {
        engine_output out{};
        int rc = run(h, request.c_str(), in, &out, nullptr, nullptr);
        if (rc) e = err();
        ffree(out.json);
        ffree(out.samples);
        return rc;
    });
    close(h);
    return r;
}

std::string q(const char * s) { return std::string("\"") + s + "\""; }   // paths without quotes or backslashes
}  // namespace

int main(int argc, char ** argv) {
    if (argc < 4) { fprintf(stderr, "usage: metal_fail_e2e <engine> <library> <model files...>\n"); return 2; }
    const std::string e = argv[1];
    lib = dlopen(argv[2], RTLD_NOW | RTLD_LOCAL);
    if (!lib) { printf("dlopen: %s\n", dlerror()); return 2; }
    char ** f = argv + 3;
    const int nf = argc - 3;
    if (e == "llama" && nf >= 1) return llama(f);
    if (e == "whisper" && nf >= 1) return whisper(f);
    if (e == "tts" && nf >= 2) return tts(f);
    if (e == "demucs" && nf >= 1) {
        std::vector<float> s = sound(3 * 44100, 44100, 2);
        engine_input in{s.data(), 3 * 44100, 2, 44100};
        return single("demucs", "fornax_demucs", 1002, 4, "{\"model\": " + q(f[0]) + "}", "{}", &in);
    }
    if (e == "acestep" && nf >= 3)
        return single("acestep", "fornax_acestep", 1002, 4,
                      "{\"text_encoder\": " + q(f[0]) + ", \"dit\": " + q(f[1]) + ", \"vae\": " + q(f[2]) + "}",
                      "{\"caption\": \"solo piano\", \"lyrics\": \"[Instrumental]\", \"inference_steps\": 1, \"duration\": 1, \"seed\": 1}",
                      nullptr);
    if (e == "yue2" && nf >= 2) {
        const char * req = getenv("YUE2_REQUEST");
        return single("yue2", "fornax_yue2", 1002, 3, "{\"model\": " + q(f[0]) + ", \"vae\": " + q(f[1]) + "}",
                      req ? req : "{\"style\": \"piano\", \"lyrics\": \"[verse]\\nla la la\", \"duration\": 2, \"steps\": 1, \"seed\": 1, \"lm_seed\": 1}",
                      nullptr);
    }
    fprintf(stderr, "unknown engine or too few model files: %s\n", e.c_str());
    return 2;
}
