package org.fornax4j;

import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.internal.DownloadFailures;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.PullListener;
import org.fornax4j.hub.PullPlan;
import org.fornax4j.hub.PullProgress;
import org.fornax4j.hub.PullTask;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

/**
 * Models downloaded in the background when asked for, each a {@link FornaxHub} pull: what a Fornax4j Server's
 * {@code POST /v1/models/{id}/download} and fornax-api's {@code Fornax.download} start. One download of a set at a time
 * (asking for one under way joins it), at most {@code atOnce} running (the rest wait their turn), each checked for
 * free disk before it starts, followed as it goes, and cancelled with its partial files deleted or kept. A download
 * that failed is remembered, with why, until the set's next one starts, so that a client polling for it hears why.
 * The hub does the rest: names, hashes, resuming, the cache.
 */
public final class Downloads implements AutoCloseable {
    /** The downloads that run at once unless told otherwise: more only share the same connection. */
    public static final int DEFAULT_AT_ONCE = 2;

    /**
     * A download as it stands: the bytes it has of the bytes it needs ({@code -1} where the Hub hasn't said), and, for
     * one that failed, what it failed with ({@code cause}: a {@link HubException} where the Hub or the disk refused,
     * which says why), else null.
     */
    public record Status(String id, long downloadedBytes, long totalBytes, Throwable cause) {
        /** Whether it failed: it is under way no longer, or about to stop, and {@link #cause} says why. */
        public boolean failed() { return cause != null; }

        /** How far it has got, 0 to 1, or NaN where its size isn't known. */
        public double progress() {
            return totalBytes > 0 ? Math.clamp((double) downloadedBytes / totalBytes, 0.0, 1.0) : totalBytes == 0 ? 1.0 : Double.NaN;
        }
    }

    /** One download under way: its set, its result, and who follows it. */
    public final class Download {
        private final ModelSet set;
        private final FornaxHub hub;
        private final Consumer<ModelSet> downloaded;
        private final CompletableFuture<Map<String, Path>> result = new CompletableFuture<>();
        private final List<PullListener> listeners = new CopyOnWriteArrayList<>();
        private final long planned, plannedDone;
        private volatile PullProgress last;
        private PullTask task;   // under this' lock: null until it has its turn
        private Thread thread;
        private boolean cancelled, discard;
        private volatile Status failure;   // once it has failed

        private Download(ModelSet set, FornaxHub hub, PullPlan plan, Consumer<ModelSet> downloaded) {
            this(set, hub, plan.bytesTotal(), plan.bytesTotal() - plan.bytesToDownload(), downloaded);
        }

        private Download(ModelSet set, FornaxHub hub, long planned, long plannedDone, Consumer<ModelSet> downloaded) {
            this.set = set;
            this.hub = hub;
            this.downloaded = downloaded;
            this.planned = planned;
            this.plannedDone = plannedDone;
        }

        public ModelSet set() { return set; }

        /**
         * The set's files, by role, once it is downloaded; or fails with the hub's exception, or a
         * {@link CancellationException} once cancelled (after its partial files are deleted, where they are to be).
         */
        public CompletableFuture<Map<String, Path>> result() { return result; }

        /** Tells {@code l} of each {@link PullProgress} from now on, on the pulling thread. */
        public void listen(PullListener l) { listeners.add(Objects.requireNonNull(l, "l")); }

        /** No longer tells {@code l}. */
        public void unlisten(PullListener l) { listeners.remove(l); }

        /** The last progress the hub gave, if any yet. */
        public Optional<PullProgress> last() { return Optional.ofNullable(last); }

        /** How far it has got: from the plan until the hub says more. */
        public Status status() {
            PullProgress p = last;
            if (p == null) return new Status(set.id(), plannedDone, planned, null);
            // the plan's figures until the hub's own are known: it may say -1 before it has asked for each size
            return new Status(set.id(), p.setBytesDone() >= 0 ? p.setBytesDone() : plannedDone,
                    p.setBytesTotal() >= 0 ? p.setBytesTotal() : planned, null);
        }

        private void progress(PullProgress p) {
            last = p;
            for (PullListener l : listeners) {
                try { l.progress(p); }
                catch (RuntimeException e) { listeners.remove(l); }   // one follower's failure doesn't stop the download
            }
        }

        /** Whether it was cancelled: it is stopping, and a new download of its set doesn't join it. */
        private synchronized boolean cancelled() { return cancelled; }

        private void cancel(boolean discardPartial) {
            synchronized (this) {
                if (cancelled) { discard |= discardPartial; return; }
                cancelled = true;
                discard = discardPartial;
                if (task != null) task.cancel();
                else if (thread != null) thread.interrupt();   // still waiting for its turn
            }
        }

        /** Waits its turn, pulls, and settles: the result is completed last, once the download's files are as they will stay. */
        private void run() {
            Map<String, Path> files = null;
            Throwable failure = null;
            boolean turn = false;
            try {
                slots.acquire();
                turn = true;
                PullTask t;
                synchronized (this) {
                    if (cancelled) throw new CancellationException("cancelled");
                    t = task = hub.pullAsync(set, this::progress);
                }
                files = t.result().join();
            } catch (InterruptedException e) {
                failure = new CancellationException("cancelled");
            } catch (CompletionException e) {
                failure = e.getCause() != null ? e.getCause() : e;
            } catch (Throwable t) {
                failure = t;
            } finally {
                if (turn) slots.release();
            }
            boolean wasCancelled, discarded;
            synchronized (this) { wasCancelled = cancelled; discarded = cancelled && discard; }
            if (wasCancelled && !(failure instanceof CancellationException) && files == null)
                failure = new CancellationException("cancelled");
            if (discarded) discardPartial();
            // what it leaves (the model served, or its failure) is in place before it stops being under way, so whoever
            // follows it never sees it gone in between
            if (files != null) {
                try { downloaded.accept(set); }
                catch (RuntimeException e) { /* on disk all the same */ }
            }
            stopped.run();
            // under the lock start and cancel take: neither finds it failed and still under way, to join it or to cancel
            // what has already stopped (#862)
            synchronized (active) {
                // since it looked above, a cancel found it under way: it ends as cancelled, and its partial goes where a
                // cancel asked, an earlier one having kept it or not (#871)
                boolean lateCancel, lateDiscard;
                synchronized (this) {
                    lateCancel = cancelled && !wasCancelled;
                    lateDiscard = cancelled && discard && !discarded;
                }
                if (lateCancel && files == null) failure = new CancellationException("cancelled");
                if (lateDiscard && files == null) discardPartial();
                boolean failedSo = failure != null && !(failure instanceof CancellationException);
                if (failedSo) {
                    Status at = status();
                    this.failure = new Status(set.id(), at.downloadedBytes(), at.totalBytes(), failure);
                }
                settling.run();
                if (failedSo) failed.put(set.id(), this);
                active.remove(set.id(), this);
            }
            if (files != null) result.complete(files);
            else result.completeExceptionally(failure);
        }

        /** Deletes the partial files it leaves, as a cancel asks: what is left, the next download resumes. */
        private void discardPartial() {
            try { hub.discardPartial(set); }
            catch (IOException | RuntimeException e) { /* what is left, the next download resumes */ }
        }
    }

    private final Semaphore slots;
    private final Map<String, Download> active = new ConcurrentHashMap<>();
    private final Map<String, Download> failed = new ConcurrentHashMap<>();
    private volatile boolean closed;
    /** Run as a download settles, between its failure being set and its being kept and leaving those under way: for tests. */
    volatile Runnable settling = () -> {};
    /** Run as a download has stopped, after it looked whether it was cancelled and before it settles: for tests. */
    volatile Runnable stopped = () -> {};
    /** Run as {@link #start} lists a new download, under the lock, before it is listed: for tests. */
    volatile Runnable listing = () -> {};

    /** At most {@code atOnce} downloads running; the others wait their turn. */
    public Downloads(int atOnce) {
        if (atOnce < 1) throw new IllegalArgumentException("atOnce must be 1 or more");
        this.slots = new Semaphore(atOnce, true);
    }

    /**
     * Downloads the set with {@code hub} in the background, or joins its download under way; null when every file is on
     * disk already, and nothing is downloaded. A new download is planned first (asking the Hub each missing file's
     * size), and refused if the disk hasn't room for it, before it starts; it forgets the set's last failure. A download
     * cancelled, or one that has failed and is stopping, isn't joined: a new one starts (once the failed one has stopped).
     *
     * @throws HubException ({@link HubException.Reason#DISK_SPACE}) when the disk hasn't room, and as the hub's plan
     *                      throws (a file not on the Hub, a gated repo, offline)
     * @throws IOException  as the hub's plan throws
     * @throws IllegalStateException once closed
     */
    public Download start(ModelSet set, FornaxHub hub) throws IOException { return start(set, hub, s -> {}); }

    /**
     * {@link #start(ModelSet, FornaxHub)}, telling {@code downloaded} of the set once a new download of it is on disk,
     * while it is still listed as under way: a caller that serves what is downloaded ({@link LocalRuntime#download})
     * serves it before a client following the download sees it end. A download under way that is joined keeps its own.
     */
    public Download start(ModelSet set, FornaxHub hub, Consumer<ModelSet> downloaded) throws IOException {
        Objects.requireNonNull(set, "set");
        Objects.requireNonNull(hub, "hub");
        Objects.requireNonNull(downloaded, "downloaded");
        if (closed) throw new IllegalStateException("closed");
        Download under = active.get(set.id());
        if (joinable(under)) return under;
        PullPlan plan = hub.plan(set);   // outside any lock: it asks the Hub
        if (plan.complete()) {
            synchronized (active) { failed.remove(set.id()); }   // after a download settling as failed is kept (#872)
            return null;
        }
        hub.checkDisk(plan);
        synchronized (active) {
            under = active.get(set.id());
            if (joinable(under)) return under;   // started meanwhile
            if (closed) throw new IllegalStateException("closed");
            listing.run();
            Download d = new Download(set, hub, plan, downloaded);
            // its thread before it is listed: a cancel that finds it waiting for its turn interrupts the wait
            synchronized (d) { d.thread = Thread.ofVirtual().name("fornax-download-" + set.id()).unstarted(d::run); }
            failed.remove(set.id());
            active.put(set.id(), d);   // over a cancelled one, which removes only itself as it stops
            d.thread.start();
            return d;
        }
    }

    /**
     * Whether a new download of the set joins {@code d} rather than start afresh: not one cancelled (it is stopping), nor
     * one that has failed and is settling, whose failure a joiner would get (#862).
     */
    private static boolean joinable(Download d) { return d != null && !d.cancelled() && d.failure == null; }

    /** An import's work ({@link #importing}): told the bytes it has placed so far, on its own thread. */
    @FunctionalInterface
    public interface Importing<T> { T run(java.util.function.LongConsumer placed) throws IOException; }

    /**
     * Runs an import of a file into the cache ({@link FornaxHub#importFile}) on this thread, listed as the set's download
     * while it places bytes, so that its progress and its failure are told as a download's are, by {@link #status} and
     * {@link #statuses}: once {@code work} first says how far it has got, it is under way with {@code totalBytes} to place
     * (and the set's last failure is forgotten); if it then fails, the failure is kept until the set's next download or
     * import, as a download's is. An import that finds its file in place says nothing and isn't listed at all; nor is
     * one while a download of the set is under way, which it waits for at the blob's lock, and whose progress is the
     * one told. A cancel of the set ({@link #cancel}) interrupts this thread, as it does a download waiting its turn.
     * An import takes no download's turn: it reads the disk, not the Hub.
     *
     * @throws IllegalStateException once closed
     */
    public <T> T importing(ModelSet set, FornaxHub hub, long totalBytes, Importing<T> work) throws IOException {
        Objects.requireNonNull(set, "set");
        Objects.requireNonNull(hub, "hub");
        Objects.requireNonNull(work, "work");
        if (closed) throw new IllegalStateException("closed");
        Download[] listed = {null};
        boolean[] unlisted = {false};
        java.util.function.LongConsumer placed = bytes -> {
            if (unlisted[0]) return;
            Download d = listed[0];
            if (d == null) {
                synchronized (active) {
                    if (closed) throw new CancellationException("closed");
                    if (joinable(active.get(set.id()))) { unlisted[0] = true; return; }   // a download's is the one told
                    d = new Download(set, hub, totalBytes, 0, s -> {});
                    synchronized (d) { d.thread = Thread.currentThread(); }
                    failed.remove(set.id());
                    active.put(set.id(), d);
                    listed[0] = d;
                }
            }
            d.progress(new PullProgress(set, set.parts().get(0), 0, 1, PullProgress.Phase.COPYING, bytes, totalBytes,
                    bytes, totalBytes, 0));
        };
        T out;
        try {
            out = work.run(placed);
        } catch (IOException | RuntimeException | Error e) {
            Download d = listed[0];
            if (d != null) settle(d, e);
            throw e;
        }
        Download d = listed[0];
        synchronized (active) {
            if (d != null) {
                boolean late;
                synchronized (d) { d.thread = null; late = d.cancelled; }
                if (late) Thread.interrupted();   // a cancel as it ended: done all the same, this thread not left interrupted
                active.remove(set.id(), d);
            } else if (!unlisted[0]) failed.remove(set.id());   // in place now: a failure before says nothing of it
        }
        if (d != null) d.result.complete(Map.of());
        return out;
    }

    /** An import listed under way that failed: kept as a failed download is (unless cancelled), and no longer under way. */
    private void settle(Download d, Throwable failure) {
        boolean cancelled;
        synchronized (d) { d.thread = null; cancelled = d.cancelled || failure instanceof CancellationException; }
        if (cancelled) Thread.interrupted();   // its cancel's interrupt is spent: the thread goes on to answer
        synchronized (active) {
            if (!cancelled) {
                Status at = d.status();
                d.failure = new Status(d.set.id(), at.downloadedBytes(), at.totalBytes(), failure);
                failed.put(d.set.id(), d);
            }
            active.remove(d.set.id(), d);
        }
        d.result.completeExceptionally(cancelled && !(failure instanceof CancellationException)
                ? new CancellationException("cancelled") : failure);
    }

    /** The set's download under way, by its id, if one is. */
    public Optional<Download> active(String id) { return Optional.ofNullable(active.get(id)); }

    /**
     * The set's download under way, or its last one's failure, by its id, if either: a download that has failed and is
     * stopping, as failed.
     */
    public Optional<Status> status(String id) {
        Download d = active.get(id);
        if (d != null) return Optional.of(d.failure != null ? d.failure : d.status());   // failed, about to stop: as failed
        Download f = failed.get(id);
        return f == null ? Optional.empty() : Optional.of(f.failure);
    }

    /**
     * Every download under way, then every failure remembered: one each by set, a download that has failed and is
     * stopping as failed.
     */
    public List<Status> statuses() {
        // one each: a download that fails while these are read is in both maps for a moment (failed before it stops
        // being under way), so it is taken once, as failed if it has by then (#860)
        Map<String, Status> out = new LinkedHashMap<>();
        for (Download d : active.values()) {
            Status f = d.failure;
            out.put(d.set.id(), f != null ? f : d.status());
        }
        for (Download f : failed.values()) out.putIfAbsent(f.set.id(), f.failure);
        return List.copyOf(out.values());
    }

    /**
     * Stops the set's download, if one is under way, deleting what it downloaded where {@code discardPartial} (else it
     * stays, for the next download to resume); its result fails with a {@link CancellationException} once it has
     * stopped. With none under way, forgets the set's last download's failure, if any, deleting what that one left
     * where {@code discardPartial}: one that has failed and is stopping as this is called is forgotten so, once it has
     * stopped. The download stopped or forgotten, if either.
     */
    public Optional<Download> cancel(String id, boolean discardPartial) {
        Download f;
        synchronized (active) {   // as a download settles: one that has failed is cancelled as a failure, forgotten (#862)
            Download d = active.get(id);
            if (d != null && d.failure == null) {
                d.cancel(discardPartial);
                return Optional.of(d);
            }
            f = failed.remove(id);
        }
        if (f != null && discardPartial) f.discardPartial();
        return Optional.ofNullable(f);
    }

    /**
     * Why a download failed, as fornax-api's listing says it ({@link ModelInfo#downloadError}): its {@link #code}, and
     * its message.
     */
    public static ModelInfo.DownloadError error(Throwable failure) {
        return new ModelInfo.DownloadError(code(failure),
                failure.getMessage() != null ? failure.getMessage() : failure.toString());
    }

    /**
     * What a download's failure is called, as a Fornax4j Server's refusal and its listing's {@code state.error.code}
     * name it, and fornax-api's failures read it ({@link DownloadFailures}): one mapping, so a download fails alike
     * in-process and from a server. A disk without room {@code insufficient_disk}; a file the Hub hasn't
     * {@code model_not_found}; a gated repo the token can't read {@code hub_access_denied}; {@code hub_rate_limited};
     * {@code checksum_mismatch}; {@code hub_offline} (an offline hub: {@code HF_HUB_OFFLINE}, the shared server's
     * {@code offline = true}, or the app's {@code offline(true)}); a cache that can't be written
     * {@code cache_not_writable}; the Hub not answering as it should {@code hub_error}; the Hub not reached
     * ({@link HubException.Reason#UNREACHABLE}, or another {@link IOException} that isn't the Hub's refusal)
     * {@code hub_unreachable}; anything else {@code download_failed}.
     */
    public static String code(Throwable failure) {
        if (failure instanceof org.fornax4j.api.UnknownModelException) return DownloadFailures.MODEL_NOT_FOUND;
        if (!(failure instanceof HubException h))
            return failure instanceof IOException ? "hub_unreachable" : "download_failed";
        return switch (h.reason()) {
            case DISK_SPACE -> DownloadFailures.INSUFFICIENT_DISK;
            case NOT_FOUND -> DownloadFailures.MODEL_NOT_FOUND;
            case ACCESS_DENIED -> DownloadFailures.HUB_ACCESS_DENIED;
            case RATE_LIMITED -> "hub_rate_limited";
            case CHECKSUM_MISMATCH -> "checksum_mismatch";
            case OFFLINE -> "hub_offline";
            case UNREACHABLE -> "hub_unreachable";
            case CACHE_NOT_WRITABLE -> "cache_not_writable";
            default -> "hub_error";
        };
    }

    /** Stops every download under way, keeping what each has downloaded for the next to resume; starts no more. */
    @Override public void close() {
        synchronized (active) {   // a start lists its download before this, and is stopped, or finds it closed (#870)
            closed = true;
            for (Download d : active.values()) d.cancel(false);
        }
    }

}
