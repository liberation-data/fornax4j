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

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A start or a cancel in the moment a download that failed is settling: kept as failed, not yet gone from those under
 * way (#862). Each waits for it to settle, and then acts on the failure, not on the download that has stopped.
 */
class DownloadSettlingTest {
    static final String REPO = "test-org/Bad-GGUF";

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
}
