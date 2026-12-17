package org.fornax4j;

import org.fornax4j.hub.FakeHub;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A start or a cancel in the moment a download that failed is settling: kept as failed, not yet gone from those under
 * way (#862). Each waits for it to settle, and then acts on the failure, not on the download that has stopped.
 */
class DownloadSettlingTest {
    static final String REPO = "test-org/Bad-GGUF", STALLED = "test-org/Stalled-GGUF";

    @TempDir Path dir;
    FakeHub fake;
    FornaxHub hub;
    Downloads downloads;
    ModelSet set;
    Downloads.Download first;   // the download that fails and settles
    final AtomicBoolean waited = new AtomicBoolean();   // the call waited for it to settle

    @BeforeEach void start() throws Exception {
        fake = new FakeHub();
        fake.corrupt(fake.add(REPO, "bad-Q4_K_M.gguf", 64, true));
        fake.add(STALLED, "stalled-Q4_K_M.gguf", 100_000, true);
        hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).endpoint(fake.endpoint()).token(fake.token)
                .modelFolders(ModelFolders.none()).offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(1))
                .catalogue(List.of()).build();
        downloads = new Downloads(1);
        set = ModelSet.of("bad", Kind.CHAT, "bad", "test", Part.of("model", REPO, "bad-Q4_K_M.gguf"));
    }

    @AfterEach void stop() { fake.close(); }

    /**
     * Runs {@code call} on another thread while the first download settles, and gives what it returned once it has;
     * {@link #waited} says whether it was still waiting when the download left those under way.
     */
    <T> T asItSettles(Supplier<T> call) throws Exception {
        var once = new AtomicBoolean();
        var result = new CompletableFuture<T>();
        downloads.settling = () -> {
            if (!once.compareAndSet(false, true)) return;
            Thread t = Thread.ofPlatform().start(() -> {
                try { result.complete(call.get()); } catch (Throwable e) { result.completeExceptionally(e); }
            });
            try { waited.set(!result.isDone() && !t.join(Duration.ofMillis(200))); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        };
        first = downloads.start(set, hub);
        assertThrows(Exception.class, () -> first.result().get(30, TimeUnit.SECONDS));
        return result.get(30, TimeUnit.SECONDS);
    }

    /** A set whose download fails with its partial file left: the CDN never sends past its first bytes. */
    ModelSet stalled() {
        fake.stallAt = 10_000;
        return ModelSet.of("stalled", Kind.CHAT, "stalled", "test", Part.of("model", STALLED, "stalled-Q4_K_M.gguf"));
    }

    /** A set whose download is slow enough to cancel or close as it runs: the CDN pauses after each 16 KB. */
    ModelSet slow() {
        fake.pauseMillis = 150;
        return ModelSet.of("stalled", Kind.CHAT, "stalled", "test", Part.of("model", STALLED, "stalled-Q4_K_M.gguf"));
    }

    long partials() throws IOException {
        if (!Files.exists(dir.resolve("hf"))) return 0;
        try (Stream<Path> s = Files.walk(dir.resolve("hf"))) { return s.filter(f -> f.toString().endsWith(".incomplete")).count(); }
    }

    @Test void aStartAsAFailedDownloadSettlesStartsAfresh() throws Exception {
        Downloads.Download again = asItSettles(() -> {
            try { return downloads.start(set, hub); } catch (Exception e) { throw new RuntimeException(e); }
        });
        assertNotNull(again);
        assertNotSame(first, again, "not joined to the one that failed, whose failure it would get");
        assertThrows(Exception.class, () -> again.result().get(30, TimeUnit.SECONDS), "a download of its own, failing too");
        assertTrue(waited.get(), "it waited for the download to settle");
    }

    @Test void aCancelAsAFailedDownloadSettlesForgetsItsFailure() throws Exception {
        Optional<Downloads.Download> cancelled = asItSettles(() -> downloads.cancel("bad", false));
        assertTrue(cancelled.isPresent(), "the failure it forgot");
        assertEquals(List.of(), downloads.statuses(), "nothing left listed: the failure is forgotten");
        assertTrue(waited.get(), "it waited for the download to settle");
    }

    @Test void aCancelDiscardingAsAFailedDownloadSettlesDeletesItsPartial() throws Exception {
        set = stalled();
        Optional<Downloads.Download> cancelled = asItSettles(() -> downloads.cancel("stalled", true));
        assertTrue(cancelled.isPresent(), "the failure it forgot");
        assertEquals(List.of(), downloads.statuses());
        assertEquals(0, partials(), "what the failed download left is deleted");
    }

    /** A cancel after the download stopped and looked whether it was cancelled, before it settles: it ends as cancelled. */
    @Test void aCancelAsADownloadStopsEndsItAsCancelled() throws Exception {
        set = stalled();
        var left = new AtomicReference<Long>();
        var cancelled = new AtomicReference<Optional<Downloads.Download>>();
        downloads.stopped = () -> {
            try { left.set(partials()); } catch (IOException e) { throw new RuntimeException(e); }
            cancelled.set(downloads.cancel("stalled", true));
        };
        first = downloads.start(set, hub);
        assertThrows(CancellationException.class, () -> first.result().get(30, TimeUnit.SECONDS), "cancelled, not failed");
        assertSame(first, cancelled.get().orElseThrow(), "the cancel found it under way");
        assertEquals(List.of(), downloads.statuses(), "a cancel isn't a failure");
        assertEquals(1L, left.get(), "it had a partial file");
        assertEquals(0, partials(), "which the cancel deleted");
    }

    /** A close as a download is being listed: it waits for it, and stops it (#870). */
    @Test void aCloseAsADownloadStartsStopsIt() throws Exception {
        set = slow();
        var closer = new AtomicReference<Thread>();
        downloads.listing = () -> {
            Thread t = Thread.ofPlatform().start(downloads::close);
            closer.set(t);
            try { waited.set(!t.join(Duration.ofMillis(200))); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        };
        first = downloads.start(set, hub);
        closer.get().join();
        assertThrows(CancellationException.class, () -> first.result().get(30, TimeUnit.SECONDS), "stopped by the close");
        assertThrows(IllegalStateException.class, () -> downloads.start(set, hub), "closed: starts no more");
        assertTrue(waited.get(), "the close waited for it to be listed");
    }

    /**
     * A cancel that discards after one that kept the partial, once the download has looked what to do as it stops: the
     * partial goes all the same (#871).
     */
    @Test void aDiscardingCancelAfterAKeepingOneDeletesThePartial() throws Exception {
        set = slow();
        var cancelled = new AtomicReference<Optional<Downloads.Download>>();
        var left = new AtomicReference<Long>();
        downloads.stopped = () -> {
            try { left.set(partials()); } catch (IOException e) { throw new RuntimeException(e); }
            cancelled.set(downloads.cancel("stalled", true));
        };
        first = downloads.start(set, hub);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (downloads.status("stalled").map(s -> s.downloadedBytes()).orElse(0L) == 0) {
            assertTrue(System.nanoTime() < deadline, "it got under way");
            Thread.sleep(5);
        }
        assertSame(first, downloads.cancel("stalled", false).orElseThrow());
        assertThrows(CancellationException.class, () -> first.result().get(30, TimeUnit.SECONDS));
        assertSame(first, cancelled.get().orElseThrow(), "the second cancel found it under way");
        assertEquals(1L, left.get(), "the first cancel kept its partial");
        assertEquals(0, partials(), "which the second deleted");
    }

    /**
     * A start of a set already on disk as its failed download settles: the failure is forgotten, not listed after the
     * start found the set complete (#872).
     */
    @Test void aStartOfACompleteSetAsAFailedDownloadSettlesForgetsItsFailure() throws Exception {
        // the same set, whole, from a Hub that serves it intact
        try (FakeHub good = new FakeHub()) {
            good.add(REPO, "bad-Q4_K_M.gguf", 64, true);
            FornaxHub whole = FornaxHub.builder().cacheRoot(dir.resolve("whole")).endpoint(good.endpoint())
                    .token(good.token).modelFolders(ModelFolders.none()).offline(false).reserveBytes(0)
                    .retryDelay(Duration.ofMillis(1)).catalogue(List.of()).build();
            whole.pullAsync(set, p -> {}).result().join();
            Downloads.Download again = asItSettles(() -> {
                try { return downloads.start(set, whole); } catch (Exception e) { throw new RuntimeException(e); }
            });
            assertNull(again, "the set is on disk: nothing to download");
            assertEquals(List.of(), downloads.statuses(), "its failure forgotten");
            assertTrue(waited.get(), "it waited for the download to settle");
        }
    }
}
