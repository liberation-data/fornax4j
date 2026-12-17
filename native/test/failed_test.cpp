// Tests native/fornax_failed.h's logic on the CPU: stubs for the Metal failure count (FORNAX_GPU_TEST_COUNTER), for the
// thread flag that patch 0024 gives ggml-backend.cpp, and for the library's lost-device flag that 0025 gives it.
#include "fornax_failed.h"

#include <cstdio>
#include <cstring>
#include <stdexcept>
#include <string>

namespace {
uint64_t g_count = 0;
int g_failures = 0;

void check(bool ok, const char * what) {
    printf("%s: %s\n", ok ? "ok" : "FAILED", what);
    if (!ok) g_failures++;
}
}  // namespace

extern "C" uint64_t fornax_gpu_test_failures(void) { return g_count; }

// The patch's three, as it defines them.
static thread_local bool g_threw = false;
static thread_local std::string g_cause;
extern "C" bool fornax_compute_mark(void) { const bool outer = g_threw; g_threw = false; g_cause.clear(); return outer; }
extern "C" void fornax_compute_restore(bool outer) { g_threw = outer; }
extern "C" bool fornax_compute_threw(void) { return g_threw; }
extern "C" const char * fornax_compute_cause(void) { return g_cause.c_str(); }
// What the patch does when an exception leaves a compute (or a compute returns GGML_STATUS_FAILED).
static void compute_failed() { g_threw = true; }
// 0025's library flag, as it defines them; the patch's is never cleared, the test's is (g_lost = false) between cases.
static bool g_lost = false;
extern "C" bool fornax_compute_lost(void) { return g_lost; }
extern "C" void fornax_compute_set_lost(void) { g_lost = true; }

int main() {
    using fornax_failed::breaker;
    using fornax_failed::guarded_compute;
    const int DEAD = 17, ERROR = 7;
    std::string last;
    int last_code = 0;
    auto fail = [&](const std::string & e, int rc) { last = e; last_code = rc; return rc; };
    int runs = 0;

    {
        breaker b;
        int rc = guarded_compute(b, DEAD, ERROR, fail, [&] { runs++; return 3; });
        check(rc == 3 && runs == 1 && !b.open(), "a call that doesn't fail returns its own code, and the breaker stays shut");
    }
    {
        breaker b;
        runs = 0;
        int rc = guarded_compute(b, DEAD, ERROR, fail, [&] { runs++; g_count++; return 0; });
        check(rc == DEAD && b.open() && last == fornax_failed::MESSAGE, "a Metal failure during the call fails it, whatever it returned, and opens the breaker");
        rc = guarded_compute(b, DEAD, ERROR, fail, [&] { runs++; return 0; });
        check(rc == DEAD && runs == 1 && last_code == DEAD, "an open breaker refuses the next call before running it");
    }
    {
        breaker b;
        check(!b.kept(), "a new breaker isn't kept");
        b.keep();
        check(b.kept() && b.open(), "a kept model's breaker is open too, so its calls are refused");
        runs = 0;
        int rc = guarded_compute(b, DEAD, ERROR, fail, [&] { runs++; return 0; });
        check(rc == DEAD && runs == 0, "and a call on it doesn't run");
    }
    {
        breaker b;
        int rc = guarded_compute(b, DEAD, ERROR, fail, [&] { compute_failed(); return 0; });
        check(rc == DEAD && b.open(), "a compute that failed, though the engine caught it and went on, fails the call and opens the breaker");
    }
    {
        breaker b;
        int rc = guarded_compute(b, DEAD, ERROR, fail, [&]() -> int { compute_failed(); throw std::runtime_error("vk::OutOfDeviceMemoryError"); });
        check(rc == DEAD && b.open() && last.find(fornax_failed::MESSAGE) == 0 && last.find("vk::OutOfDeviceMemoryError") != std::string::npos,
              "a compute's exception fails the call with the breaker's code, and opens it");
    }
    {
        breaker b;
        int rc = guarded_compute(b, DEAD, ERROR, fail, [&]() -> int { compute_failed(); throw std::runtime_error("ggml_vulkan: the GPU device was lost; restart the application"); });
        check(rc == DEAD && last == "ggml_vulkan: the GPU device was lost; restart the application",
              "a cause that asks for a restart is the whole message: loading again can't help");
        rc = guarded_compute(b, DEAD, ERROR, fail, [&] { return 0; });
        check(rc == DEAD && last.find("restart the application") != std::string::npos, "and every later refusal says it too");
        breaker caught;   // the engine caught the backend's exception and returned a code: the noted cause is used
        int rc2 = guarded_compute(caught, DEAD, ERROR, fail, [&] { compute_failed(); g_cause = "the GPU device was lost; restart the application"; return 3; });
        check(rc2 == DEAD && last.find("restart the application") != std::string::npos, "a cause the backend noted is passed on when the engine caught its exception");
        breaker quiet;
        guarded_compute(quiet, DEAD, ERROR, fail, [&] { compute_failed(); return 0; });
        check(last == fornax_failed::MESSAGE, "a failure that said nothing gives the message alone");
    }
    {
        breaker b;
        runs = 0;
        // Only this test guards these two rules (an exception that isn't a compute's leaves the breaker shut, and gets the
        // call's own code): the engine driver throws no such exception, and mutating either rule passed it. Keep it.
        int rc = guarded_compute(b, DEAD, ERROR, fail, [&]() -> int { throw std::runtime_error("bad JSON"); });
        check(rc == ERROR && last == "bad JSON" && !b.open(), "any other exception fails the call with its message, and the model goes on");
        rc = guarded_compute(b, DEAD, ERROR, fail, [&] { runs++; return 0; });
        check(rc == 0 && runs == 1, "and the next call runs");
        rc = guarded_compute(b, DEAD, ERROR, fail, [&]() -> int { throw 42; });
        check(rc == ERROR && last == "an engine call failed" && !b.open(), "an exception that isn't a std::exception fails the call too");
    }
    {
        breaker outer_model, inner_model;
        int inner_rc = 0;
        int rc = guarded_compute(outer_model, DEAD, ERROR, fail, [&] {
            compute_failed();  // the outer call's compute fails first
            inner_rc = guarded_compute(inner_model, DEAD, ERROR, fail, [&] { return 0; });  // a call made in its callback
            return 0;
        });
        check(inner_rc == 0 && !inner_model.open(), "a call made inside another's isn't failed by the outer one's flag");
        check(rc == DEAD && outer_model.open(), "and the outer one's flag is put back after it");
    }
    {
        breaker b;
        int rc = guarded_compute(b, DEAD, ERROR, fail, [&] { return 0; });
        check(rc == 0 && !fornax_compute_threw(), "the thread's flag is put back after a call");
    }
    {
        using fornax_failed::guarded_close;
        breaker b;
        b.trip();
        compute_failed();  // left on the thread by an earlier call that failed
        int freed = 0;
        check(guarded_close(b, [&] { freed++; }) && freed == 1 && !b.kept(),
              "a model whose call failed is freed: its close runs in a scope of its own");
        check(fornax_compute_threw(), "and the thread's flag is put back after it");
        g_threw = false;
    }
    {
        using fornax_failed::guarded_close;
        breaker b;
        int freed = 0;
        check(!guarded_close(b, [&] { freed++; compute_failed(); }) && b.kept() && b.open(),
              "a close whose free failed part-way keeps the model");
        check(!fornax_compute_threw(), "and doesn't leave the thread's flag set");
        check(!guarded_close(b, [&] { freed++; }) && freed == 1, "and a later close frees nothing again");
        breaker c;
        check(!guarded_close(c, []() { throw std::runtime_error("vk::DeviceLostError"); }) && c.kept(),
              "a close that threw keeps the model, and nothing crosses");
    }
    {
        // 0025: a library whose device was lost refuses at once, before the call runs, with the lost device's message
        breaker b;
        runs = 0;
        g_lost = true;
        int rc = guarded_compute(b, DEAD, ERROR, fail, [&] { runs++; return 0; });
        check(rc == DEAD && runs == 0 && b.open() && last == fornax_failed::LOST,
              "a call on a library whose device was lost is refused before it runs, with LOST, and opens the breaker");
        check(last.find(fornax_failed::RESTART) != std::string::npos, "LOST asks for a restart, so it is the whole message");
        g_lost = false;
        rc = guarded_compute(b, DEAD, ERROR, fail, [&] { runs++; return 0; });
        check(rc == DEAD && runs == 0 && last == fornax_failed::LOST, "and the model refuses with LOST from then on");
    }
    {
        // a model that failed earlier for another cause, its breaker saying to load it again: once the device is lost,
        // it refuses with LOST instead, as a load would be refused with it too
        breaker b;
        guarded_compute(b, DEAD, ERROR, fail, [&] { compute_failed(); return 0; });
        check(b.open() && last == fornax_failed::MESSAGE, "a model that failed earlier says to load it again");
        runs = 0;
        g_lost = true;
        int rc = guarded_compute(b, DEAD, ERROR, fail, [&] { runs++; return 0; });
        check(rc == DEAD && runs == 0 && last == fornax_failed::LOST,
              "and once the device is lost, LOST, not advice to load again that a load would refuse");
        // and so does a shim's own refusal outside guarded_compute (llama's fail_dead)
        breaker e;
        e.trip("bad JSON");
        check(fornax_failed::dead_message(e) == fornax_failed::LOST, "a shim's own refusal says LOST once the device is lost");
        g_lost = false;
        check(fornax_failed::dead_message(e).find("load it again") != std::string::npos
                      && fornax_failed::dead_message(e).find("bad JSON") != std::string::npos,
              "and the breaker's message, with its cause, while it isn't");
    }
    {
        // a device found lost during a call whose waits and copies then did nothing: the call returned 0, nothing threw,
        // and its result may be zeros
        breaker b;
        int rc = guarded_compute(b, DEAD, ERROR, fail, [&] { fornax_compute_set_lost(); return 0; });
        check(rc == DEAD && b.open() && last == fornax_failed::LOST,
              "a call during which the device was found lost is DEAD with LOST, though it returned 0 and nothing threw");
        breaker c;
        g_lost = false;
        rc = guarded_compute(c, DEAD, ERROR, fail, [&]() -> int { fornax_compute_set_lost(); throw std::runtime_error("bad JSON"); });
        check(rc == DEAD && c.open() && last == fornax_failed::LOST,
              "and so is one that threw an exception of its own meanwhile: the loss is what it reports");
        breaker d;
        g_lost = false;
        rc = guarded_compute(d, DEAD, ERROR, fail, [&] { compute_failed(); g_cause = "vk::DeviceLostError"; fornax_compute_set_lost(); return 3; });
        check(rc == DEAD && last == fornax_failed::LOST, "the loss's message replaces a cause the backend noted");
        g_lost = false;
    }
    {
        // a load is refused while the library's device is lost, with LOST; ERROR is for loads that leaked (below)
        check(fornax_failed::load_scope::refusal() == nullptr, "a load is tried on a library whose device wasn't lost");
        g_lost = true;
        const char * why = fornax_failed::load_scope::refusal();
        check(why && strcmp(why, fornax_failed::LOST) == 0, "a load on a library whose device was lost is refused with LOST");
        g_lost = false;
    }
    {
        // a load that fails any other way isn't counted, and one inside another (create_mm's create) counts once
        { fornax_failed::load_scope loading; }
        {
            fornax_failed::load_scope outer;
            {
                fornax_failed::load_scope inner;
                compute_failed();
            }
            check(!fornax_compute_threw(), "a load inside another's puts the outer one's flag back, so it isn't counted twice");
        }
        check(!fornax_compute_threw(), "and the thread's flag is put back after a load");
        check(!fornax_failed::load_scope::refusal(), "one has leaked, so the next is tried");
        // a load that fails in a compute counts; the fourth is refused
        for (int i = 1; i < 3; i++) {
            check(!fornax_failed::load_scope::refusal(), "a load is tried while fewer than three have leaked");
            fornax_failed::load_scope loading;
            compute_failed();
        }
        const char * why = fornax_failed::load_scope::refusal();
        check(why && strcmp(why, fornax_failed::load_scope::ERROR) == 0, "after three loads that failed part-way, the next is refused");
        g_lost = true;
        why = fornax_failed::load_scope::refusal();
        check(why && strcmp(why, fornax_failed::LOST) == 0, "and with LOST, rather, once the device was lost too: only a restart helps");
        g_lost = false;
    }
    printf(g_failures ? "%d FAILED\n" : "all ok\n", g_failures);
    return g_failures ? 1 : 0;
}
