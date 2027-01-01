package org.fornax4j.api.internal;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The one timer thread for light, quick checks: a reply body's read timeout, a live transcription's progress. One
 * daemon thread, made when a check first needs it and gone once none has needed it for a while, so a program that stops
 * using them keeps no thread. A check cancelled is taken off at once, so what it refers to isn't held until its time.
 *
 * <p>A task on it must only read state and hand work on, never block or call a caller's code: every check shares the
 * one thread.
 *
 * <p>Internal: it is public only so the other modules can share it, and may change in any release.
 */
public final class Clock {
    private static final ScheduledThreadPoolExecutor SHARED = make();

    private Clock() {}

    /** The shared timer. Not to be shut down. */
    public static ScheduledExecutorService shared() { return SHARED; }

    private static ScheduledThreadPoolExecutor make() {
        var c = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "fornax-clock");
            t.setDaemon(true);
            return t;
        });
        c.setRemoveOnCancelPolicy(true);
        c.setKeepAliveTime(10, TimeUnit.SECONDS);
        c.allowCoreThreadTimeOut(true);
        return c;
    }
}
