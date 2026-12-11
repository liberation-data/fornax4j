package org.liberationdata.fornax.hub;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.Downloads;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.hub.ModelSet.Part;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** {@link Downloads} against a Hub on localhost ({@link FakeHub}): joined, queued, refused, failed and cancelled. */
class DownloadsTest {
    static final String REPO = "test-org/Model-GGUF";

    @TempDir Path dir;
    FakeHub fake;
    Path cache;

    @BeforeEach void start() throws Exception {
        fake = new FakeHub();
        cache = dir.resolve("hub");
    }

    @AfterEach void stop() { fake.close(); }

    FornaxHub.Builder hub() {
        return FornaxHub.builder().cacheRoot(cache).endpoint(fake.endpoint()).token(fake.token).modelFolders(ModelFolders.none())
                .offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10)).catalogue(List.of());
    }

    static ModelSet set(String id, String path) {
        return ModelSet.of(id, Kind.IMAGE, id, "test", new Part("model", List.of(new ModelSet.Source(REPO, path))));
    }

    /** The partial files left in the cache, of any repo. */
    long partials() throws IOException {
        if (!Files.exists(cache)) return 0;
        try (Stream<Path> s = Files.walk(cache)) { return s.filter(p -> p.toString().endsWith(".incomplete")).count(); }
    }

    @Test void downloadsOnceJoinedAndThenHasNothingToDo() throws Exception {
        fake.add(REPO, "a.gguf", 300_000, true);
        fake.pauseMillis = 5;
        FornaxHub hub = hub().build();
        try (var downloads = new Downloads(2)) {
            var d = downloads.start(set("a", "a.gguf"), hub);
            assertNotNull(d);
            assertSame(d, downloads.start(set("a", "a.gguf"), hub), "a second ask joins the download under way");
            Downloads.Status s = downloads.status("a").orElseThrow();
            assertEquals(300_000, s.totalBytes());
            assertFalse(s.failed());
            var files = d.result().get(30, TimeUnit.SECONDS);
            assertTrue(Files.size(files.get("model")) == 300_000);
            assertEquals(1, fake.gets.values().stream().mapToInt(java.util.concurrent.atomic.AtomicInteger::get).sum());
            assertTrue(downloads.status("a").isEmpty(), "a download done is no longer listed");
            assertNull(downloads.start(set("a", "a.gguf"), hub), "on disk: nothing to download");
        }
    }

    @Test void aDiskWithoutRoomIsRefusedBeforeAnythingStarts() throws Exception {
        fake.add(REPO, "a.gguf", 1000, true);
        FornaxHub hub = hub().reserveBytes(Long.MAX_VALUE / 2).build();
        try (var downloads = new Downloads(2)) {
            var e = assertThrows(HubException.class, () -> downloads.start(set("a", "a.gguf"), hub));
            assertEquals(HubException.Reason.DISK_SPACE, e.reason());
            assertEquals("insufficient_disk", Downloads.code(e));
            assertTrue(downloads.statuses().isEmpty());
            assertEquals(0, fake.gets.size(), "nothing was fetched");
        }
    }

    /** A failure as fornax-api's listing says it (#489): its code and message, or what it is without a message. */
    @Test void aFailuresErrorHasItsCodeAndAMessage() {
        var denied = Downloads.error(
                new HubException(HubException.Reason.ACCESS_DENIED, REPO, "access denied to " + REPO));
        assertEquals(new org.liberationdata.fornax.api.ModelInfo.DownloadError("hub_access_denied",
                "access denied to " + REPO), denied);
        var unreached = Downloads.error(new IOException());
        assertEquals("hub_unreachable", unreached.code());
        assertEquals(new IOException().toString(), unreached.message(), "no message: what it is, never null");
    }

    @Test void aFailureIsKeptWithItsCauseUntilTheNextDownload() throws Exception {
        var f = fake.add(REPO, "a.gguf", 2000, true);
        fake.corrupt(f);
        FornaxHub hub = hub().build();
        try (var downloads = new Downloads(2)) {
            var d = downloads.start(set("a", "a.gguf"), hub);
            var e = assertThrows(CompletionException.class, () -> d.result().join());
            assertInstanceOf(HubException.class, e.getCause());
            Downloads.Status s = downloads.status("a").orElseThrow();
            assertTrue(s.failed());
            assertEquals("checksum_mismatch", Downloads.code(s.cause()));
            assertEquals(List.of(s), downloads.statuses());

            var again = downloads.start(set("a", "a.gguf"), hub);
            assertNotSame(d, again);
            assertFalse(downloads.status("a").orElseThrow().failed(), "the next download forgets the failure");
            assertThrows(CompletionException.class, () -> again.result().join());
            assertTrue(downloads.status("a").orElseThrow().failed(), "and its own is kept");
        }
    }

    @Test void cancellingStopsTheDownloadAndDeletesItsPartialFiles() throws Exception {
        fake.add(REPO, "a.gguf", 2_000_000, true);
        fake.pauseMillis = 20;
        FornaxHub hub = hub().build();
        try (var downloads = new Downloads(2)) {
            var d = downloads.start(set("a", "a.gguf"), hub);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (partials() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals(1, partials(), "under way");
            assertSame(d, downloads.cancel("a", true).orElseThrow());
            assertThrows(CancellationException.class, () -> d.result().join());
            assertEquals(0, partials(), "its partial file is deleted");
            assertTrue(downloads.statuses().isEmpty(), "a cancel isn't a failure");
            assertTrue(downloads.cancel("a", true).isEmpty(), "nothing left to cancel");
        }
    }

    @Test void cancellingKeepingThePartialFilesLetsTheNextResume() throws Exception {
        fake.add(REPO, "a.gguf", 2_000_000, true);
        fake.pauseMillis = 20;
        FornaxHub hub = hub().build();
        var downloads = new Downloads(2);
        var d = downloads.start(set("a", "a.gguf"), hub);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (partials() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
        downloads.close();   // as a server stops: what is downloaded stays
        assertThrows(CancellationException.class, () -> d.result().join());
        assertEquals(1, partials());
        assertThrows(IllegalStateException.class, () -> downloads.start(set("a", "a.gguf"), hub), "closed");
    }

    /** A part another pull is downloading now is its own: discarding leaves it, and deletes it once that pull stops. */
    @Test void discardingLeavesAPartAnotherPullIsDownloading() throws Exception {
        fake.add(REPO, "a.gguf", 2_000_000, true);
        fake.pauseMillis = 20;
        FornaxHub hub = hub().build();
        var set = set("a", "a.gguf");
        var holding = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        PullTask other = hub.pullAsync(set, p -> {   // holds the part's lock while it waits, as a pull under way does
            if (p.setBytesDone() <= 0) return;
            holding.countDown();
            try { release.await(30, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        try {
            assertTrue(holding.await(30, TimeUnit.SECONDS));
            assertEquals(1, partials());
            assertEquals(0, hub.discardPartial(set), "being downloaded: not ours to delete");
            assertEquals(1, partials());
        } finally {
            other.cancel();
            release.countDown();
        }
        assertThrows(CancellationException.class, () -> other.result().join());
        assertEquals(1, partials(), "a cancelled pull keeps its partial file");
        assertTrue(hub.discardPartial(set) > 0);
        assertEquals(0, partials());
    }

    @Test void aDownloadAskedForAgainRightAfterACancelStartsAfresh() throws Exception {
        fake.add(REPO, "a.gguf", 2_000_000, true);
        fake.pauseMillis = 20;
        FornaxHub hub = hub().build();
        try (var downloads = new Downloads(2)) {
            var d = downloads.start(set("a", "a.gguf"), hub);
            var heard = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            d.listen(p -> {   // holds the pull, so the download is still stopping when it is asked for again
                heard.countDown();
                boolean interrupted = false;
                while (true) {
                    try { release.await(); break; }
                    catch (InterruptedException e) { interrupted = true; }
                }
                if (interrupted) Thread.currentThread().interrupt();
            });
            assertTrue(heard.await(30, TimeUnit.SECONDS));
            downloads.cancel("a", false);
            var again = downloads.start(set("a", "a.gguf"), hub);
            release.countDown();
            assertNotSame(d, again, "not joined to the download stopping, which would end it cancelled too");
            assertThrows(CancellationException.class, () -> d.result().join());
            fake.pauseMillis = 0;
            assertEquals(2_000_000, Files.size(again.result().get(30, TimeUnit.SECONDS).get("model")));
            assertTrue(downloads.status("a").isEmpty(), "the stopped one, ending, didn't take the new one's place");
        }
    }

    @Test void whatADownloadLeavesIsInPlaceBeforeItStopsBeingUnderWay() throws Exception {
        fake.add(REPO, "a.gguf", 1000, true);
        FornaxHub hub = hub().build();
        var seen = new java.util.concurrent.atomic.AtomicReference<java.util.Optional<Downloads.Status>>();
        try (var downloads = new Downloads(2)) {
            var d = downloads.start(set("a", "a.gguf"), hub, s -> seen.set(downloads.status(s.id())));
            d.result().get(30, TimeUnit.SECONDS);
            assertTrue(seen.get().isPresent(), "told while still under way, so a follower never sees it gone");
            assertFalse(seen.get().get().failed());
            assertTrue(downloads.status("a").isEmpty());
        }
    }

    @Test void beyondItsLimitADownloadWaitsItsTurnAndCanBeCancelledMeanwhile() throws Exception {
        fake.add(REPO, "a.gguf", 2_000_000, true);
        var bFile = fake.add(REPO, "b.gguf", 1000, true);
        fake.pauseMillis = 20;
        FornaxHub hub = hub().build();
        try (var downloads = new Downloads(1)) {
            var a = downloads.start(set("a", "a.gguf"), hub);
            var b = downloads.start(set("b", "b.gguf"), hub);
            Thread.sleep(200);
            assertFalse(b.result().isDone(), "waiting for a's turn to end");
            assertEquals(0, downloads.status("b").orElseThrow().downloadedBytes());
            assertEquals(1000, downloads.status("b").orElseThrow().totalBytes(), "its size, from its plan");
            downloads.cancel("b", true);
            assertThrows(CancellationException.class, () -> b.result().join());
            assertEquals(0, fake.gets(bFile), "never fetched");
            downloads.cancel("a", true);
            assertThrows(CancellationException.class, () -> a.result().join());
        }
    }

    @Test void cancellingAFailedDownloadForgetsItAndDeletesWhatItLeft() throws Exception {
        fake.add(REPO, "a.gguf", 2_000_000, true);
        fake.pauseMillis = 20;
        fake.dropEveryAfter = 100_000;   // the transfer breaks, and its retry finds the repo gated: a failure that keeps its part
        FornaxHub hub = hub().token(null).build();
        try (var downloads = new Downloads(2)) {
            var d = downloads.start(set("a", "a.gguf"), hub);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (partials() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
            fake.gate(REPO);
            assertThrows(CompletionException.class, () -> d.result().join());
            assertEquals("hub_access_denied", Downloads.code(downloads.status("a").orElseThrow().cause()));
            assertEquals(1, partials());
            assertTrue(downloads.cancel("a", true).isPresent());
            assertTrue(downloads.status("a").isEmpty());
            assertEquals(0, partials());
        }
    }

    /**
     * A token that changes as the hub is used, as an app's settings change it ({@link FornaxHub.Builder#token(
     * java.util.function.Supplier, String)}): a gated repo is refused while there is none, and fetched with the one set
     * after, by the same hub; the refusal names where a token comes from, and {@code sendsToken} follows it.
     */
    @Test void aTokenThatChangesIsUsedFromTheNextRequestOn() throws Exception {
        fake.add(REPO, "a.gguf", 1_000, true);
        fake.gate(REPO);
        var now = new java.util.concurrent.atomic.AtomicReference<String>();
        FornaxHub hub = hub().token(now::get, "the app's settings").build();
        assertFalse(hub.sendsToken());
        try (var downloads = new Downloads(2)) {
            HubException refused = refusal(() -> downloads.start(set("a", "a.gguf"), hub).result().join());
            assertEquals(HubException.Reason.ACCESS_DENIED, refused.reason());
            assertTrue(refused.getMessage().contains("set HF_TOKEN"), refused.getMessage());
            downloads.cancel("a", true);
            now.set("wrong");
            assertTrue(hub.sendsToken());
            HubException wrong = refusal(() -> downloads.start(set("a", "a.gguf"), hub).result().join());
            assertTrue(wrong.getMessage().contains("The token from the app's settings was sent"), wrong.getMessage());
            downloads.cancel("a", true);
            now.set(" " + fake.token + " ");
            downloads.start(set("a", "a.gguf"), hub).result().join();
        }
    }

    /** The HubException {@code call} fails with, as it is thrown or as the cause of the download's failure. */
    static HubException refusal(org.junit.jupiter.api.function.Executable call) {
        Throwable t = assertThrows(Exception.class, call);
        while (t != null && !(t instanceof HubException)) t = t.getCause();
        assertNotNull(t, "no HubException");
        return (HubException) t;
    }

    @Test void progressIsHeardAndAFailingListenerDoesntStopTheDownload() throws Exception {
        fake.add(REPO, "a.gguf", 300_000, true);
        fake.pauseMillis = 5;
        FornaxHub hub = hub().build();
        try (var downloads = new Downloads(2)) {
            var d = downloads.start(set("a", "a.gguf"), hub);
            var heard = new java.util.concurrent.atomic.AtomicLong();
            d.listen(p -> heard.set(p.setBytesDone()));
            d.listen(p -> { throw new IllegalStateException("a listener's fault"); });
            d.result().get(30, TimeUnit.SECONDS);
            assertEquals(300_000, heard.get());
            assertEquals(300_000, d.status().downloadedBytes());
            assertEquals(1.0, d.status().progress());
        }
    }

    @Test void codesNameTheFailuresAsAServerDoes() {
        assertEquals("model_not_found", Downloads.code(new HubException(HubException.Reason.NOT_FOUND, null, "no")));
        assertEquals("model_not_found", Downloads.code(new org.liberationdata.fornax.api.UnknownModelException("no")));
        assertEquals("hub_access_denied", Downloads.code(new HubException(HubException.Reason.ACCESS_DENIED, null, "gated")));
        assertEquals("hub_rate_limited", Downloads.code(new HubException(HubException.Reason.RATE_LIMITED, null, "429")));
        assertEquals("hub_offline", Downloads.code(new HubException(HubException.Reason.OFFLINE, null, "off")));
        assertEquals("cache_not_writable", Downloads.code(new HubException(HubException.Reason.CACHE_NOT_WRITABLE, null, "ro")));
        assertEquals("hub_error", Downloads.code(new HubException(HubException.Reason.PROTOCOL, null, "odd")));
        assertEquals("hub_unreachable", Downloads.code(new java.net.ConnectException("refused")));
        assertEquals("download_failed", Downloads.code(new IllegalStateException("?")));
    }
}
