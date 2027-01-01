package org.fornax4j;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.InProcessProviderTest.Echo;
import org.fornax4j.api.Download;
import org.fornax4j.api.DownloadProgress;
import org.fornax4j.api.HubAccessDeniedException;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.NoDiskSpaceException;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.hub.FakeHub;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.PullListener;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelFolders;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An in-process provider's {@link InProcessProvider#download} through its runtime ({@link LocalRuntime#download}),
 * against a Hub on localhost ({@link FakeHub}), downloads not allowed: a reference downloaded, listed as downloading
 * meanwhile and served after; refused before it starts; failed; and cancelled.
 */
class InProcessDownloadTest {
    static final String REPO = "test-org/Tiny-GGUF", REF = REPO + ":Q4_K_M";
    /** A listener that hears nothing. */
    static final java.util.function.Consumer<DownloadProgress> NONE = p -> {};

    @TempDir Path dir;
    final SharedState shared = new SharedState();
    FakeHub fake;

    @BeforeEach void start() throws IOException { fake = new FakeHub(); }

    @AfterEach void stop() {
        shared.close();
        fake.close();
    }

    FornaxHub.Builder hub() {
        return FornaxHub.builder().cacheRoot(dir.resolve("hf")).endpoint(fake.endpoint()).token(fake.token)
                .modelFolders(ModelFolders.none()).offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10));
    }

    /** A provider over a runtime that doesn't allow downloads, over {@code hub}. */
    Echo provider(FornaxHub hub) {
        shared.get(LocalRuntime.class, () -> new LocalRuntime(InProcessProviderTest.settings(hub, false)));
        return new Echo(shared, hub);
    }

    /** A chat GGUF of {@code size} bytes, its header first. */
    static byte[] chatGguf(int size) {
        byte[] header = GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
        return Arrays.copyOf(header, Math.max(size, header.length));
    }

    Optional<ModelInfo> listed(Echo p, String id) { return p.models().stream().filter(m -> m.id().equals(id)).findFirst(); }

    long partials() throws IOException {
        if (!Files.exists(dir.resolve("hf"))) return 0;
        try (Stream<Path> s = Files.walk(dir.resolve("hf"))) { return s.filter(f -> f.toString().endsWith(".incomplete")).count(); }
    }

    @Test void aReferenceIsListedAsDownloadingMeanwhileAndServedAfter() throws Exception {
        fake.add(REPO, "tiny-Q4_K_M.gguf", chatGguf(600_000), true);
        fake.pauseMillis = 5;
        List<DownloadProgress> heard = new CopyOnWriteArrayList<>();
        try (var p = provider(hub().build())) {
            assertTrue(listed(p, REF).isEmpty(), "not served: downloads aren't allowed");
            Download d = p.download(REF, heard::add);
            assertEquals(REF, d.id());
            ModelInfo downloading = listed(p, REF).orElseThrow();
            assertEquals(ModelInfo.State.DOWNLOADING, downloading.state());
            assertEquals(List.of(-1L, -1L), List.of(downloading.sizeBytes(), downloading.diskBytes()), "not all here: no sizes");
            Download joined = p.download(REF, NONE);
            assertEquals(REF, joined.id());

            ModelInfo m = d.result().get(30, TimeUnit.SECONDS);
            assertEquals(REF, m.id());
            assertEquals(ModelInfo.State.NOT_LOADED, m.state());
            assertEquals(List.of(600_000L, 600_000L), List.of(m.sizeBytes(), m.diskBytes()), "on disk: its file");
            assertEquals(m, joined.result().get(30, TimeUnit.SECONDS), "one download, two followers");
            assertEquals(1.0, heard.getLast().fraction());
            assertEquals(REF, heard.getLast().id());
            assertEquals(ModelInfo.State.NOT_LOADED, listed(p, REF).orElseThrow().state(), "served after, so listed");
            assertNotNull(p.open(REF), "and a call may name it");

            Download again = p.download(REF, NONE);
            assertTrue(again.result().isDone(), "on disk: nothing to download");
            assertEquals(REF, again.result().get().id());
        }
    }

    /** An embedding model known by name is downloaded as the file its reference names, and goes by its name. */
    @Test void anEmbeddingModelKnownByNameIsDownloadedByItsReference() throws Exception {
        fake.add("org/tiny-embedding-GGUF", "tiny.gguf", chatGguf(1000), true);
        try (var p = provider(hub().build())) {
            Download d = p.download("Tiny-Embedding", NONE);
            assertEquals("tiny-embedding", d.id());
            ModelInfo m = d.result().get(30, TimeUnit.SECONDS);
            assertEquals(new ModelInfo("tiny-embedding", java.util.Set.of(org.fornax4j.api.Capability.EMBEDDING),
                    ModelInfo.State.NOT_LOADED, 0, 1000, 1000, false, null, 8192, -1, "embedding"), m, "on disk, so sized and of the default context");
            assertEquals(m, listed(p, "tiny-embedding").orElseThrow(), "listed once on disk");
        }
    }

    /** A reference whose name doesn't say what it is is what its file's header says, once that is on disk. */
    @Test void aDownloadedReferenceIsWhatItsFileSays() throws Exception {
        String repo = "test-org/Tiny-Bge-GGUF", ref = repo + ":Q8_0";
        byte[] header = GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L);
        fake.add(repo, "tiny-bge-Q8_0.gguf", Arrays.copyOf(header, 1000), true);
        try (var p = provider(hub().build())) {
            ModelInfo m = p.download(ref, NONE).result().get(30, TimeUnit.SECONDS);
            assertEquals(new ModelInfo(ref, java.util.Set.of(org.fornax4j.api.Capability.EMBEDDING),
                    ModelInfo.State.NOT_LOADED, 0, 1000, 1000, false, null, 8192, -1, "embedding"), m);
            assertEquals(m, listed(p, ref).orElseThrow(), "as listed");
        }
    }

    @Test void refusedBeforeAnythingStarts() throws Exception {
        fake.add(REPO, "tiny-Q4_K_M.gguf", chatGguf(1000), true);
        Path file = Files.write(dir.resolve("m.gguf"), chatGguf(100));
        try (var p = provider(hub().build())) {
            var path = assertThrows(IllegalArgumentException.class, () -> p.download(file.toString(), NONE));
            assertFalse(path instanceof org.fornax4j.api.UnknownModelException, "a path, refused as one");
            var url = assertThrows(IllegalArgumentException.class, () -> p.download("https://huggingface.co/" + REPO + "/blob/main/tiny-Q4_K_M.gguf", NONE));
            assertTrue(url.getMessage().contains(REPO), "names the reference to use: " + url.getMessage());
            assertThrows(org.fornax4j.api.UnknownModelException.class, () -> p.download("nothing-by-this-name", NONE));
            assertThrows(org.fornax4j.api.UnknownModelException.class, () -> p.download("test-org/Missing-GGUF:Q4_K_M", NONE));
            assertNull(p.download("flux2-klein", NONE), "an image model: another provider's");
        }
    }

    @Test void aDiskWithoutRoomIsANoDiskSpaceException() throws Exception {
        fake.add(REPO, "tiny-Q4_K_M.gguf", chatGguf(1000), true);
        try (var p = provider(hub().reserveBytes(Long.MAX_VALUE / 2).build())) {
            var e = assertThrows(NoDiskSpaceException.class, () -> p.download(REF, NONE));
            assertEquals(REF, e.model());
            assertTrue(listed(p, REF).isEmpty());
        }
    }

    /** With a gate set and the Hub out of reach, a download fails as fornax-api's failure, as it does without a gate. */
    @Test void aDownloadUnderAGateWithTheHubOutOfReachIsTheHubsFailure() throws Exception {
        try (var p = provider(hub().build())) {
            LocalRuntime.in(shared).gate((model, kind) -> {});
            fake.stopHub();
            var e = assertThrows(RuntimeException.class, () -> p.download("qwen3-0.6b", NONE));
            assertFalse(e instanceof java.io.UncheckedIOException, e.toString());
            assertTrue(e.getMessage().contains("hub_unreachable"), e.getMessage());
        }
    }

    /** A gated repo the token can't read is a {@link HubAccessDeniedException}, as a server's hub_access_denied is. */
    @Test void aGatedRepoTheTokenCantReadIsAHubAccessDeniedException() throws Exception {
        fake.add(REPO, "tiny-Q4_K_M.gguf", chatGguf(1000), true);
        fake.gate(REPO);
        try (var p = provider(hub().token(null).build())) {
            var e = assertThrows(HubAccessDeniedException.class, () -> p.download(REF, NONE));
            assertEquals(REF, e.model());
            assertTrue(e.getMessage().contains("access denied"), e.getMessage());
        }
    }

    @Test void aFailureAfterItStartedFailsItsResultWithTheServersCode() throws Exception {
        fake.corrupt(fake.add(REPO, "tiny-Q4_K_M.gguf", chatGguf(2000), true));
        try (var p = provider(hub().build())) {
            var e = assertThrows(ExecutionException.class, () -> p.download(REF, NONE).result().get(30, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, e.getCause());
            assertTrue(e.getCause().getMessage().contains("checksum_mismatch"), e.getCause().getMessage());
            // not on disk, so not served, but listed with why, for whoever lists, as a server's state.error (#489)
            ModelInfo failed = listed(p, REF).orElseThrow();
            assertEquals(ModelInfo.State.NOT_LOADED, failed.state());
            assertEquals("checksum_mismatch", failed.downloadError().code());
            assertEquals(e.getCause().getMessage(), failed.downloadError().failure(REF).getMessage(), "what it failed with");
            assertThrows(Exception.class, () -> p.open(REF), "and not served");
        }
    }

    /** A failed download's error is gone once the next download of its model starts, and stays gone when it is done. */
    @Test void aFailuresErrorClearsWhenTheNextDownloadStarts() throws Exception {
        fake.corrupt(fake.add(REPO, "tiny-Q4_K_M.gguf", chatGguf(600_000), true));
        try (var p = provider(hub().build())) {
            assertThrows(ExecutionException.class, () -> p.download(REF, NONE).result().get(30, TimeUnit.SECONDS));
            assertNotNull(listed(p, REF).orElseThrow().downloadError());
            fake.add(REPO, "tiny-Q4_K_M.gguf", chatGguf(600_001), true);   // the Hub's file now as it should be (a new etag)
            fake.pauseMillis = 5;
            Download again = p.download(REF, NONE);
            ModelInfo downloading = listed(p, REF).orElseThrow();
            assertEquals(ModelInfo.State.DOWNLOADING, downloading.state());
            assertNull(downloading.downloadError(), "a new download: the last one's failure no longer stands");
            assertNull(again.result().get(30, TimeUnit.SECONDS).downloadError());
            assertNull(listed(p, REF).orElseThrow().downloadError());
        }
    }

    /** A failed download's error is gone once its model is on disk some other way: it no longer says anything of it. */
    @Test void aFailuresErrorClearsOnceItsModelIsOnDisk() throws Exception {
        fake.corrupt(fake.add(REPO, "tiny-Q4_K_M.gguf", chatGguf(2000), true));
        try (var p = provider(hub().build())) {
            assertThrows(ExecutionException.class, () -> p.download(REF, NONE).result().get(30, TimeUnit.SECONDS));
            assertNotNull(listed(p, REF).orElseThrow().downloadError());
            fake.add(REPO, "tiny-Q4_K_M.gguf", chatGguf(2001), true);   // the Hub's file now as it should be (a new etag)
            FornaxHub other = hub().build();   // another route to the same cache: fornax pull, say
            other.pull(other.resolve(ModelRef.parse(REF)), PullListener.NONE);
            // a reference this runtime doesn't serve isn't listed once it is on disk: its failure went with it
            assertTrue(listed(p, REF).isEmpty(), "on disk, so no failure to list: " + p.models());
        }
    }

    /** A cancelled download isn't a failure: its model is listed as it was before, with no error. */
    @Test void aCancelledDownloadLeavesNoError() throws Exception {
        fake.add(REPO, "tiny-Q4_K_M.gguf", chatGguf(2_000_000), true);
        fake.pauseMillis = 20;
        try (var p = provider(hub().build())) {
            Download d = p.download(REF, NONE);
            d.cancel();
            assertThrows(CancellationException.class, () -> d.result().get(30, TimeUnit.SECONDS));
            assertTrue(listed(p, REF).isEmpty(), "absent, as before it started");
        }
    }

    @Test void cancellingDeletesItsPartialFilesAndTheNextStartsAfresh() throws Exception {
        fake.add(REPO, "tiny-Q4_K_M.gguf", chatGguf(2_000_000), true);
        fake.pauseMillis = 20;
        try (var p = provider(hub().build())) {
            Download d = p.download(REF, NONE);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (partials() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
            d.cancel();
            Download again = p.download(REF, NONE);   // at once: not joined to the one stopping
            assertThrows(CancellationException.class, () -> d.result().get(30, TimeUnit.SECONDS));
            fake.pauseMillis = 0;
            assertEquals(ModelInfo.State.NOT_LOADED, again.result().get(30, TimeUnit.SECONDS).state());
            assertEquals(0, partials());
        }
    }

    /**
     * A call that downloads its model first doesn't count the download as the model's own time ({@code ran()}): its
     * timing starts once the model is on disk.
     */
    @Test void aCallsDownloadIsntTheModelsOwnTime() throws Exception {
        fake.add(REPO, "tiny-Q4_K_M.gguf", chatGguf(200_000), true);
        fake.pauseMillis = 20;   // 13 pieces of 16 KB: about a quarter of a second
        shared.get(LocalRuntime.class, () -> new LocalRuntime(InProcessProviderTest.settings(hub().build(), true)));
        try (var p = new Echo(shared, hub().build())) {
            var timing = new org.fornax4j.internal.LoadListener.Timing();
            long began = System.nanoTime();
            p.call(REF, org.fornax4j.api.Capability.CHAT, timing, (InProcessProviderTest.Engine e) -> null);
            Duration call = Duration.ofNanos(System.nanoTime() - began);
            assertTrue(call.compareTo(Duration.ofMillis(200)) >= 0, "downloaded: " + call);
            assertTrue(timing.get().ran().compareTo(Duration.ofMillis(100)) < 0, "the download isn't the model's: "
                    + timing.get());
        }
    }

    @Test void aDownloadsIdIsItsSetsWithoutTheHub() {
        try (var p = provider(hub().offline(true).build())) {
            LocalRuntime runtime = shared.get(LocalRuntime.class, () -> { throw new AssertionError("made already"); });
            assertEquals("qwen3-4b", runtime.downloadId("QWEN3-4B"), "an alias, as its set's id");
            assertEquals("tiny-embedding", runtime.downloadId("Tiny-Embedding"), "an embedding model known by name");
            assertEquals(REF, runtime.downloadId(" " + REF + " "), "a reference, as written");
            assertEquals("whatever", runtime.downloadId("whatever"));
            assertNotNull(p);
        }
    }
}
