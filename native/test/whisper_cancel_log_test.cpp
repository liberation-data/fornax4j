// What a whisper transcription logs when it is cancelled, and when it really fails (fornax4j#913), through the built
// fornax_whisper shim and a real model on the CPU. See whisper_cancel_log.sh.
//   whisper_cancel_log_test <libfornax_whisper> <ggml model> <capture file>
#include "fornax_whisper.h"

#include <dlfcn.h>
#include <fcntl.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <fstream>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

namespace {
int g_failures = 0;
void check(bool ok, const std::string & what, const std::string & log) {
    printf("%s: %s\n", ok ? "ok" : "FAILED", what.c_str());
    if (!ok) { g_failures++; printf("  its log:\n%s\n", log.c_str()); }
    fflush(stdout);
}

decltype(&fornax_whisper_create) create;
decltype(&fornax_whisper_transcribe) transcribe;
decltype(&fornax_whisper_cancel) cancel;
decltype(&fornax_whisper_destroy) destroy;

const char * g_capture;
// What the shim prints to stderr while f runs.
template <class F> std::string captured(F f) {
    fflush(stderr);
    const int saved = dup(2), fd = open(g_capture, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    dup2(fd, 2);
    close(fd);
    f();
    fflush(stderr);
    dup2(saved, 2);
    close(saved);
    std::ifstream in(g_capture);
    std::stringstream s;
    s << in.rdbuf();
    return s.str();
}

bool has(const std::string & log, const char * what) { return log.find(what) != std::string::npos; }

fornax_whisper_params params(int32_t threads, const char * vad) {
    fornax_whisper_params p{};
    p.language = "en";
    p.vad_model_path = vad;
    p.n_threads = threads;
    p.temperature = -1;
    p.max_text_ctx = -1;
    p.vad_threshold = 0.5f;
    p.vad_min_speech_ms = 250;
    p.vad_min_silence_ms = 100;
    p.vad_max_speech_s = 30;
    p.vad_speech_pad_ms = 30;
    return p;
}

// Two seconds of a quiet tone, at 16 kHz.
std::vector<float> audio() {
    std::vector<float> pcm(32000);
    for (size_t i = 0; i < pcm.size(); i++) pcm[i] = 0.1f * (float) ((i / 40) % 2 ? 1 : -1);
    return pcm;
}

// The lines whisper.cpp logs as errors when it is stopped (whisper_full_with_state's), and when it can't read a model.
const char * STOPPED[] = {"encoder_begin_callback returned false", "failed to encode", "failed to decode",
                          "failed to auto-detect language"};
bool any_stop_line(const std::string & log) {
    for (const char * s : STOPPED) if (has(log, s)) return true;
    return false;
}
const char * NO_VAD = "/nonexistent/fornax-913-vad.bin";
}  // namespace

int main(int argc, char ** argv) {
    if (argc != 4) { fprintf(stderr, "usage: whisper_cancel_log_test <library> <model> <capture file>\n"); return 2; }
    void * lib = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!lib) { printf("dlopen: %s\n", dlerror()); return 2; }
    create = (decltype(create)) dlsym(lib, "fornax_whisper_create");
    transcribe = (decltype(transcribe)) dlsym(lib, "fornax_whisper_transcribe");
    cancel = (decltype(cancel)) dlsym(lib, "fornax_whisper_cancel");
    destroy = (decltype(destroy)) dlsym(lib, "fornax_whisper_destroy");
    g_capture = argv[3];
    fornax_whisper * a = create(argv[2], 0, 0, 0, 0), * b = create(argv[2], 0, 0, 0, 0);
    if (!a || !b) { printf("unable to load %s\n", argv[2]); return 2; }
    const std::vector<float> pcm = audio();

    // Cancelled before its first window is encoded: whisper.cpp logs that encoder_begin_callback returned false.
    for (int32_t threads : {1, 4}) {
        int rc = 0;
        auto p = params(threads, nullptr);
        std::string log = captured([&] {
            rc = transcribe(a, pcm.data(), (int32_t) pcm.size(), &p, [](int32_t, void * u) {
                cancel(static_cast<fornax_whisper *>(u));
            }, nullptr, a);
        });
        check(rc == -100 && !any_stop_line(log), "cancelled before the encode (" + std::to_string(threads) +
              " threads): -100 (" + std::to_string(rc) + "), and no error line", log);
    }

    // Cancelled during the encode, from another thread: whisper.cpp logs that it failed to encode (or, cancelled later,
    // to decode, or that the encoder's callback stopped the next window).
    for (int32_t threads : {1, 4}) {
        int rc = 0;
        auto p = params(threads, nullptr);
        std::thread canceller;
        std::string log = captured([&] {
            rc = transcribe(a, pcm.data(), (int32_t) pcm.size(), &p, [](int32_t pct, void * u) {
                if (pct != 0) return;
                std::thread([u] {
                    std::this_thread::sleep_for(std::chrono::milliseconds(20));
                    cancel(static_cast<fornax_whisper *>(u));
                }).detach();
            }, nullptr, a);
        });
        std::this_thread::sleep_for(std::chrono::milliseconds(50));   // the detached canceller has run
        check(rc == -100 && !any_stop_line(log), "cancelled during the encode (" + std::to_string(threads) +
              " threads): -100 (" + std::to_string(rc) + "), and no error line", log);
    }

    // A transcription that really fails (its VAD model can't be read) still logs whisper.cpp's error.
    {
        int rc = 0;
        auto p = params(2, NO_VAD);
        std::string log = captured([&] { rc = transcribe(b, pcm.data(), (int32_t) pcm.size(), &p, nullptr, nullptr, nullptr); });
        check(rc != 0 && rc != -100 && has(log, "failed to compute VAD"), "a real failure: " + std::to_string(rc) +
              ", and whisper.cpp's error logged", log);
    }

    // Both at once, in two threads: a's transcription, cancelled, waits in its progress callback while b's really fails.
    // b's error is still logged, and a's stop still isn't, once a goes on after b has finished.
    {
        std::mutex m;
        std::condition_variable cv;
        bool b_done = false;
        struct ctx { fornax_whisper * h; std::mutex * m; std::condition_variable * cv; bool * done; std::atomic<bool> waiting{false}; } c{a, &m, &cv, &b_done};
        int rc_a = 0, rc_b = 0;
        std::string log = captured([&] {
            std::thread ta([&] {
                auto p = params(2, nullptr);
                rc_a = transcribe(a, pcm.data(), (int32_t) pcm.size(), &p, [](int32_t, void * u) {
                    auto * cc = static_cast<ctx *>(u);
                    cancel(cc->h);
                    std::unique_lock<std::mutex> lk(*cc->m);
                    cc->waiting = true;
                    cc->cv->wait(lk, [cc] { return *cc->done; });
                }, nullptr, &c);
            });
            while (!c.waiting) std::this_thread::sleep_for(std::chrono::milliseconds(1));
            std::thread tb([&] {
                auto p = params(2, NO_VAD);
                rc_b = transcribe(b, pcm.data(), (int32_t) pcm.size(), &p, nullptr, nullptr, nullptr);
            });
            tb.join();
            { std::lock_guard<std::mutex> lk(m); b_done = true; }
            cv.notify_all();
            ta.join();
        });
        check(rc_a == -100 && rc_b != 0 && rc_b != -100 && has(log, "failed to compute VAD") && !any_stop_line(log),
              "at once: the cancelled one quiet (" + std::to_string(rc_a) + "), the failed one's error logged (" +
              std::to_string(rc_b) + ")", log);
    }

    destroy(a);
    destroy(b);
    printf("%s\n", g_failures ? "FAILED" : "all passed");
    return g_failures ? 1 : 0;
}
