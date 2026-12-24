package org.fornax4j.server;

import org.fornax4j.llama.Devices;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * {@code /health}'s devices, listed off the request path (#1280). Listing them loads the engine library the first time
 * (most of a second, and seconds when first requests overlap), and a GPU driver that hangs could keep a listing from
 * ever returning: so {@code /health} answers from the last listing, and starts the next in the background, one at a
 * time, as a model's load or unload does. One asked for while a listing runs is listed once that one ends: however
 * many are asked for meanwhile, one more, so a load during a listing is still seen without a later request. Listings
 * run on a daemon thread, never on a request's, and nothing waits for one but {@link FornaxServer#start}, for at most
 * its time ({@link #awaitFirst}); a close ends that wait, starts no more, and leaves one under way to end when it
 * ends.
 */
final class DeviceListing {
    /** The devices a listing found, and when it returned: what {@code /health}'s {@code memory_checked_at} says. */
    record Listed(List<Devices.Device> devices, Instant at) {}

    private final Supplier<List<Devices.Device>> lister;
    private final InstantSource clock;
    /** The first listing's devices: empty where it failed. Done once it returns, or fails, or the listing closes. */
    private final CompletableFuture<List<Devices.Device>> first = new CompletableFuture<>();
    /** The last listing that returned; null before the first, and while none has (each failed, or one still runs). */
    private volatile Listed last;
    /** Whether a listing runs now; guarded by this. */
    private boolean listing;
    /** Whether one was asked for while {@link #listing}: listed once it ends. Guarded by this. */
    private boolean pending;
    /** Whether the first listing has been started; guarded by this. */
    private boolean started;
    /** Set once the server closes: no listing starts after. Guarded by this. */
    private boolean closed;

    /**
     * @param lister lists the devices ({@link Engines#devices}): one that throws a RuntimeException, or a
     *               {@link LinkageError} (the engine library can't be loaded), lists none
     * @param clock  what {@link Listed#at} is read from
     */
    DeviceListing(Supplier<List<Devices.Device>> lister, InstantSource clock) {
        this.lister = Objects.requireNonNull(lister, "lister");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Starts the first listing in the background, once; a second call does nothing. */
    void start() {
        synchronized (this) {
            if (started) return;
            started = true;
        }
        refresh();
    }

    /**
     * Starts a listing in the background, what the next {@link #last} gives; while one runs, one more once it ends
     * (however often this is called meanwhile). Nothing before the first has been started, or once the server has
     * closed. Never blocks.
     */
    void refresh() {
        synchronized (this) {
            if (!started || closed) return;
            if (listing) { pending = true; return; }
            listing = true;
        }
        // a platform thread: listing is a native call, which would pin a virtual thread's carrier throughout
        Thread.ofPlatform().daemon().name("fornax-server-devices").start(this::list);
    }

    /** Lists, then again while one was asked for meanwhile ({@link #pending}). */
    private void list() {
        boolean again;
        do {
            List<Devices.Device> found = null;
            boolean returned = false;   // not for another Error, thrown on: no listing follows it
            try {
                found = List.copyOf(lister.get());
                last = new Listed(found, clock.instant().truncatedTo(ChronoUnit.MILLIS));
                returned = true;
            } catch (RuntimeException | LinkageError e) {
                returned = true;   // none listed: the last that was stays, and before any, there are none
            } finally {
                first.complete(found != null ? found : List.of());   // the first's; done already for the rest
                synchronized (this) {
                    again = returned && pending && !closed;
                    pending = false;
                    listing = again;
                }
            }
        } while (again);
    }

    /** The first listing's devices, once it returns: empty where it failed. */
    CompletableFuture<List<Devices.Device>> first() { return first; }

    /**
     * Waits at most {@code wait} for the first listing to return. An interrupt ends the wait, and is kept.
     *
     * @return whether it has
     */
    boolean awaitFirst(Duration wait) {
        try {
            first.get(Math.max(0, wait.toNanos()), TimeUnit.NANOSECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return first.isDone();
        } catch (ExecutionException e) {
            return true;
        } catch (TimeoutException e) {
            return false;
        }
    }

    /** The last listing that returned; null while none has. */
    Listed last() { return last; }

    /**
     * Starts no listing from now on; one under way ends when it ends, on its daemon thread. Ends {@link #awaitFirst}'s
     * wait, the first then of no devices if it hadn't returned: a start the close comes during announces nothing, and
     * needn't wait on a listing stuck in a driver.
     */
    void close() {
        synchronized (this) { closed = true; }
        first.complete(List.of());
    }
}
