// A single-model engine's cancel poll, made its yield point too (native/fornax_engine.h's ticks). acestep.cpp and yue2.cpp
// ask a cancel callback at each LM token, diffusion step and VAE tile, between graphs and on the run's thread, and a
// progress callback nowhere: so the poll ticks the run's progress callback, then says whether the run was cancelled. No
// engine changes for it, and the caller (Fornax's SingleModelEngine) gets a place to park a batch run while more urgent
// work has the GPU. C++, header-only, compiled into each shim; nothing here is exported.
#pragma once
#include "fornax_engine.h"

#include <atomic>
#include <cstdint>

namespace fornax_poll {

/** One handle's poll: the cancel flag P_cancel sets, and the run in progress's callback and stage. */
class poll {
public:
    /** P_cancel's flag: set from any thread, read at each poll. */
    std::atomic<bool> cancel{false};

    /**
     * The stage the run is in, ticked as the callback's total: the shim sets it before each of the engine's calls, on the
     * run's thread, which is the only one that reads it.
     */
    int32_t stage = 0;

    /** Clears the run's callback when the run ends, however it ends: the caller frees what it pointed to then. */
    class run_scope {
    public:
        explicit run_scope(poll & p) : p_(p) {}
        ~run_scope() { p_.progress_ = nullptr; p_.user_ = nullptr; p_.stage = 0; }
        run_scope(const run_scope &) = delete;
        run_scope & operator=(const run_scope &) = delete;

    private:
        poll & p_;
    };

    /** Starts a run: P_run's progress (may be NULL) and user, ticked from each poll until the returned scope ends. */
    [[nodiscard]] run_scope run(fornax_engine_progress_cb progress, void * user) {
        progress_ = progress;
        user_ = user;
        stage = 0;
        return run_scope(*this);
    }

    /**
     * The poll: ticks the run's callback with its stage, then reads the flag, so a cancel that came while the caller held
     * the run in the tick stops it here, before its next graph.
     */
    bool tick() {
        if (progress_) progress_(-1, stage, user_);
        return cancel.load(std::memory_order_relaxed);
    }

    /** tick() as the engines' cancel callback, bool (*)(void *), with the poll as its data. */
    static bool cancelled(void * p) { return static_cast<poll *>(p)->tick(); }

private:
    fornax_engine_progress_cb progress_ = nullptr;
    void * user_ = nullptr;
};

}  // namespace fornax_poll
