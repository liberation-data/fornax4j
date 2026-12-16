// Tests native/fornax_poll.h, each song shim's cancel poll, on its own: no engine, no model. See poll.sh.
#include "fornax_poll.h"

#include <cstdio>
#include <utility>
#include <vector>

namespace {
int g_failures = 0;

void check(bool ok, const char * what) {
    printf("%s: %s\n", ok ? "ok" : "FAILED", what);
    if (!ok) g_failures++;
}

// What the run's progress callback heard, and what it does when it hears it
struct heard {
    std::vector<std::pair<int32_t, int32_t>> calls;
    fornax_poll::poll * cancel_from_callback = nullptr;  // set: the tick cancels the run, as a cancel while parked does
};

void progress(int32_t done, int32_t total, void * user) {
    auto * h = static_cast<heard *>(user);
    h->calls.emplace_back(done, total);
    if (h->cancel_from_callback) h->cancel_from_callback->cancel.store(true);
}

// An engine's stage as acestep.cpp's and yue2.cpp's are: polls its cancel callback before each of n steps, and stops at
// the first that says the run is cancelled. Returns the steps it ran.
int stage(bool (*cancelled)(void *), void * data, int n) {
    for (int i = 0; i < n; i++)
        if (cancelled && cancelled(data)) return i;
    return n;
}
}  // namespace

int main() {
    fornax_poll::poll p;
    heard h;
    {
        const auto run = p.run(progress, &h);
        p.stage = 1;
        check(stage(fornax_poll::poll::cancelled, &p, 2) == 2, "a stage runs every step");
        p.stage = 3;
        check(stage(fornax_poll::poll::cancelled, &p, 1) == 1, "and the next");
    }
    check(h.calls == std::vector<std::pair<int32_t, int32_t>>{{-1, 1}, {-1, 1}, {-1, 3}},
          "each poll ticks the callback once, as done -1 with the stage the shim set as total");
    check(p.stage == 0, "the run's end clears the stage");

    // The run ended: its callback, which its caller frees then, isn't ticked again
    check(!p.tick() && h.calls.size() == 3, "a poll after the run ticks nothing");

    // A run with no callback (a caller that passes NULL, or a CPU build) polls the flag alone
    {
        const auto run = p.run(nullptr, nullptr);
        p.stage = 2;
        check(stage(fornax_poll::poll::cancelled, &p, 4) == 4, "a NULL callback: every step runs");
        p.cancel.store(true);
        check(stage(fornax_poll::poll::cancelled, &p, 4) == 0, "a NULL callback: a cancel still stops the run");
        p.cancel.store(false);
    }
    check(h.calls.size() == 3, "and nothing is ticked");

    // A cancel that comes while the caller holds the run in a tick stops it at that poll, before its next step
    {
        heard c;
        c.cancel_from_callback = &p;
        const auto run = p.run(progress, &c);
        p.stage = 2;
        check(stage(fornax_poll::poll::cancelled, &p, 5) == 0, "a cancel during the tick is seen by that poll");
        check(c.calls.size() == 1 && c.calls[0] == std::make_pair(-1, 2), "after one tick");
    }
    p.cancel.store(false);

    // The engines' callback type takes it as it is
    bool (*as_engines)(void *) = fornax_poll::poll::cancelled;
    check(!as_engines(&p), "poll::cancelled is an engine's cancel callback");

    printf("%s\n", g_failures ? "FAILED" : "all passed");
    return g_failures ? 1 : 0;
}
