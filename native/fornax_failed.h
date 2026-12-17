// A model whose computation failed part-way: every shim's one guard for it. Header-only, compiled into each shim; nothing
// here is exported.
//
// The pattern is a circuit breaker that, once open, stays open. Each model handle holds a breaker. Two things open it:
//   - an exception left a compute, a copy or a wait, or a compute returned GGML_STATUS_FAILED. Fornax's patch to
//     ggml-backend.cpp (0024) sets a flag on the thread for it, even where the engine goes on to catch the one or ignore
//     the other, and until the call ends that thread's ggml frees nothing of the device's, waits for nothing and starts
//     nothing, as what unwinds would otherwise do all three;
//   - a Metal command buffer failed, which its backend reports only once the buffer completes, after the call that
//     submitted it may have returned: ggml_metal_failures() (patch 0019 to each engine's ggml) counts them.
// After either, the GPU may still be at work on the model's memory, and its backend holds half-recorded work that the next
// graph or wait would submit. So the model runs nothing again: every later call fails at once, with the same code and
// message, before anything is recorded. Closing it never waits through the backend in the ordinary way, which would submit
// that work: the Vulkan backend drops it and waits for the device as the work fails, and again in its own free (0023).
#pragma once
#include <atomic>
#include <cstdint>
#include <exception>
#include <string>

// ggml-backend.cpp's, by Fornax's patch to it (0024): a shim doesn't link without it. mark() clears this thread's flag and
// gives what it was, so a call made inside another's callback, on the same thread, neither clears nor sets the outer one's;
// restore() puts it back.
extern "C" bool fornax_compute_mark(void);
extern "C" void fornax_compute_restore(bool outer);
extern "C" bool fornax_compute_threw(void);
// Why, when a backend noted it (0025: a lost device's "restart the application"): the engine may have caught the exception
// and returned a code, so its message wouldn't reach the shim. Empty if nothing was noted since the call's mark.
extern "C" const char * fornax_compute_cause(void);
// Whether a device of the library's was found lost (0025): the library's, not a call's, and never cleared. From then on
// its backend's waits, frees and synchronous copies do nothing (a read gives zeros), so that an engine's destructors
// don't end the process: a call may then return 0 with a result made of zeros, or of what an earlier call left (a read
// still pending is dropped), which only this flag tells.
extern "C" bool fornax_compute_lost(void);

#if defined(FORNAX_GPU_TEST_COUNTER)
// a test build's: the count is the test's (native/test/failed_test.cpp, or a shim's test section, moved by hand)
extern "C" uint64_t fornax_gpu_test_failures(void);
#elif defined(__APPLE__)
// Defined by ggml's Metal backend, so linked in on a Metal build only: elsewhere the weak reference is null. Hidden, so it is
// bound when the library is linked, to its own ggml's, and never at load time to another library's. Apple only: a weak
// undefined symbol isn't portable to Windows (PE) builds.
extern "C" __attribute__((weak, visibility("hidden"))) uint64_t ggml_metal_failures(void);
#endif

namespace fornax_failed {

// Every engine's message for a call refused this way, the one it failed in and every later one; the code is the engine's.
inline const char * const MESSAGE =
        "a computation in this model failed part-way, so its result isn't used and the model can't be used any more: load it again";
// What a cause says when nothing but a restart helps: the words of 0025's lost-device message, which the breaker then
// passes on alone (breaker::message).
inline const char * const RESTART = "restart the application";
// The message of every call and load refused because the library's device was lost (fornax_compute_lost): 0025's own
// words for it, so a call refused by the flag reads as one refused by the backend. It holds RESTART.
inline const char * const LOST =
        "ggml_vulkan: the GPU device was lost; restart the application (an isolation worker restarts itself)";
// close's message when it couldn't wait for the device (it was lost) and so freed nothing: what it held is kept.
inline const char * const KEPT =
        "a computation in this model failed part-way and its device couldn't be waited for, so its memory is kept until the process ends";

// Internal (an unnamed namespace), so each library calls its own: an inline function is a weak definition that a macOS
// dylib exports (no export list there), and dyld coalesces weak definitions across images, so every shim would read the
// first loaded library's ggml.
namespace {
#if defined(FORNAX_GPU_TEST_COUNTER)
inline uint64_t gpu_failures() noexcept { return fornax_gpu_test_failures(); }
#elif defined(__APPLE__)
inline uint64_t gpu_failures() noexcept { return ggml_metal_failures ? ggml_metal_failures() : 0; }
#else
inline uint64_t gpu_failures() noexcept { return 0; }
#endif

inline bool flag_mark() noexcept { return fornax_compute_mark(); }
inline void flag_restore(bool outer) noexcept { fornax_compute_restore(outer); }
inline bool flag_threw() noexcept { return fornax_compute_threw(); }
inline std::string flag_cause() { const char * c = fornax_compute_cause(); return c ? c : ""; }
// The library's device was lost (fornax_compute_lost): a shim that hands results out within a call reads it too.
inline bool lost() noexcept { return fornax_compute_lost(); }
}  // namespace

// One model's breaker: open once a call of it has failed part-way, and never closed (a model is closed and loaded again).
// Kept, too, once a close of it threw part-way: what is left is kept until the process ends, and a later close, which would
// free some of it twice, does nothing (guarded_close checks kept() first).
// It remembers what opened it, when that said anything (a lost device's "restart the application", say), and every refusal
// passes that on (message()). The cause is written once, before the breaker is seen open, by the call that opens it: a
// model's calls are made one at a time (each shim's caller serializes them).
class breaker {
public:
    bool open() const noexcept { return open_.load(std::memory_order_acquire); }
    void trip(const std::string & cause = {}) noexcept {
        if (!open()) {
            try { cause_ = cause; } catch (...) {}
        }
        open_.store(true, std::memory_order_release);
    }
    bool kept() const noexcept { return kept_.load(std::memory_order_acquire); }
    void keep() noexcept { trip(); kept_.store(true, std::memory_order_release); }
    // The refusal's message: MESSAGE, and what opened the breaker, if it said. A cause that asks for a restart (0025's
    // lost device) is the whole message: loading the model again can't work until then, so MESSAGE's advice would mislead.
    std::string message() const {
        if (cause_.empty()) return MESSAGE;
        if (cause_.find(RESTART) != std::string::npos) return cause_;
        return std::string(MESSAGE) + " (the cause: " + cause_ + ")";
    }

private:
    std::atomic<bool> open_{false}, kept_{false};
    std::string cause_;
};

// The scopes are internal (an unnamed namespace) for gpu_failures' reason: each reads its own library's ggml's flag, and
// load_scope's count is the library's own.
namespace {
// The thread's flag, marked for one call and put back when it ends, however it ends.
class scope {
public:
    scope() noexcept : outer_(flag_mark()) {}
    ~scope() { flag_restore(outer_); }
    // Whether a computation has failed part-way on this thread since the innermost scope began.
    static bool threw() noexcept { return flag_threw(); }
    scope(const scope &) = delete;
    scope & operator=(const scope &) = delete;

private:
    const bool outer_;
};

// What a call refused on an open breaker says: LOST once the library's device was lost, whatever opened the breaker
// before (its message may say to load the model again, which a load would refuse: load_scope), and the breaker's message
// otherwise. guarded_compute's refusal, and a shim's that refuses outside it (llama's batch add and step).
inline std::string dead_message(const breaker & model) { return lost() ? std::string(LOST) : model.message(); }
}  // namespace

// The one way a shim runs a call that may compute (fornax_engine_support.h's guarded is for what isn't a compute). On an
// open breaker it fails at once (fail(model.message(), dead), returned), and call isn't run; so it does on a library
// whose device was lost (fornax_compute_lost), with LOST, tripping the breaker with it. The loss is checked first: a
// breaker opened earlier for another cause would say to load the model again, which a lost device refuses (load_scope).
// Otherwise call runs, and:
//   - the library's device was found lost meanwhile: the breaker trips with LOST, and the call fails with
//     fail(LOST, dead), whatever call returned and whether or not anything threw: the device's waits and copies did
//     nothing once it was marked, so what the call made may be zeros, and none of it may be handed out;
//   - its computation failed part-way (the flag or the Metal count): the breaker trips, and the call fails with
//     fail(model.message(), dead), whatever call returned: MESSAGE, with the exception's own message as the cause if it had one;
//   - any other exception (a request it couldn't parse, memory it couldn't have) fails the call with fail(what, error),
//     and the model goes on: nothing of the GPU's was left;
//   - otherwise call's own return code.
// No exception leaves it, so none crosses into Java. call must have waited for its last graph before it returns
// (ggml_backend_graph_compute and ggml_backend_sched_graph_compute do; a synchronize does, and that waits for Metal's
// completion handlers), so a Metal failure of its work is never missed. The Metal count is the process's, not the model's:
// with two models in one process, a failure in one may fail a call of the other that ran at the same time, and trip its
// breaker too. That is accepted: it errs towards refusing, and only when a GPU fails.
template <class Fail, class F>
int guarded_compute(breaker & model, int dead, int error, Fail && fail, F && call) noexcept {
    if (lost()) model.trip(LOST);
    if (model.open()) return fail(dead_message(model), dead);
    int rc = 0;
    bool failed, threw = false;
    std::string other;
    {
        scope s;
        const uint64_t before = gpu_failures();
        try {
            rc = call();
        } catch (const std::exception & e) {
            threw = true;
            try { other = e.what(); } catch (...) {}
        } catch (...) {
            threw = true;
        }
        const bool device_lost = lost();
        failed = device_lost || scope::threw() || gpu_failures() != before;
        if (device_lost) {
            try { other = LOST; } catch (...) {}
        } else if (failed && other.empty()) {
            try { other = flag_cause(); } catch (...) {}
        }
    }
    if (failed) {
        model.trip(other);
        return fail(model.message(), dead);
    }
    if (threw) return fail(other.empty() ? std::string("an engine call failed") : other, error);
    return rc;
}

// The one way a shim closes a model: true when release freed what it holds, and the handle may be deleted. release runs in
// a scope of its own, so a model whose call failed is freed too: its Vulkan backend dropped the work it had half recorded and
// waited for the device to be idle when that work failed, so an engine that frees its weights before its backend (whisper,
// stems) frees nothing the GPU is using, and its free waits again (patch 0023); that work is never submitted. Should a wait fail
// (a lost device), or anything else throw, ggml frees nothing more (0024): the model is kept (breaker::keep), what is left
// lasts until the process ends, and it returns false. So does every later close of it, freeing nothing: some of it is
// freed already. On a device already marked lost (0025) the waits and frees return without a throw, so the close returns
// true and the handle goes, though the device's memory is kept by ggml, not freed: nothing can use it again anyway.
// A load that fails calls its release itself, in the load's scope, which keeps what a failed compute leaves.
template <class F>
bool guarded_close(breaker & model, F && release) noexcept {
    if (model.kept()) return false;
    bool kept = false;
    {
        scope s;
        try {
            release();
        } catch (...) {
            kept = true;
        }
        kept = kept || scope::threw();
    }
    if (kept) model.keep();
    return !kept;
}

// A load, which has no handle yet: what fails in it mustn't be taken for a later call's, or a later load's. One that failed
// in a compute or a copy has freed nothing of the device's, so a few of those are all a process gets (of each library's: the
// count is the library's own). A load that fails any other way frees what it took, and isn't counted. A library whose
// device was lost loads nothing more: what a load copies to the device would be dropped, and its first graph refused.
namespace {
class load_scope {
public:
    load_scope() noexcept : outer_(flag_mark()) {}
    ~load_scope() {
        if (flag_threw()) leaked()++;
        flag_restore(outer_);
    }
    load_scope(const load_scope &) = delete;
    load_scope & operator=(const load_scope &) = delete;

    // Why the next load is refused, checked at the start of each open or create: LOST once the library's device was
    // lost, ERROR once there have been too many to try another; null when it may be tried.
    static const char * refusal() noexcept {
        if (lost()) return LOST;
        return leaked() >= 3 ? ERROR : nullptr;
    }
    static constexpr const char * ERROR =
        "loads that failed part-way hold memory that isn't given back until the process ends: restart it to load another model";

private:
    static std::atomic<int> & leaked() noexcept { static std::atomic<int> n{0}; return n; }
    const bool outer_;
};
}  // namespace

}  // namespace fornax_failed
