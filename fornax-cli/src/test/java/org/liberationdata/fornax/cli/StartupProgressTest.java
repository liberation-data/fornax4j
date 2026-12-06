package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelFolders;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** {@code fornax server --progress-file}'s steps as the server takes them, with its ticker reading a load's fraction. */
class StartupProgressTest {
    @TempDir Path tmp;

    StartupProgress progress(Path file, List<String> warned, String... specs) {
        FornaxHub hub = FornaxHub.builder().cacheRoot(tmp.resolve("hub")).modelFolders(ModelFolders.none()).offline(true).build();
        return StartupProgress.of(file, List.of(specs), hub, warned::add);
    }

    /**
     * A download's step begins with its first event, is resized once the Hub says how big the set is, and follows its
     * bytes; a set with no download planned gets no listener.
     */
    @Test void aDownloadFollowsItsSizeAndItsBytes() throws Exception {
        Path file = tmp.resolve("p.json");
        List<String> warned = new CopyOnWriteArrayList<>();
        var p = progress(file, warned, "qwen3-0.6b");   // not in the empty cache: a download planned
        p.built();
        double start = ProgressFileTest.read(file)[0];
        var set = org.liberationdata.fornax.hub.ModelCatalog.byName("qwen3-0.6b").orElseThrow();
        assertSame(org.liberationdata.fornax.hub.PullListener.NONE,
                p.download(org.liberationdata.fornax.hub.ModelCatalog.byName("qwen3-4b").orElseThrow()));
        var listener = p.download(set);
        var part = set.parts().get(0);
        listener.progress(new org.liberationdata.fornax.hub.PullProgress(set, part, 0, 1,
                org.liberationdata.fornax.hub.PullProgress.Phase.CHECKING, 0, -1, 0, -1, 0));
        assertEquals(start, ProgressFileTest.read(file)[0], 1e-4);   // begun, nothing of it done
        listener.progress(new org.liberationdata.fornax.hub.PullProgress(set, part, 0, 1,
                org.liberationdata.fornax.hub.PullProgress.Phase.DOWNLOADING, 2_500_000_000L, 5_000_000_000L, 2_500_000_000L, 5_000_000_000L, 0));
        double[] r = ProgressFileTest.read(file);
        // 5 GB, more than the size assumed (next never goes back), ahead of the load of a size not known
        double download = ProgressFile.downloadSeconds(5_000_000_000L);
        double end = start + (1 - start) * download / (download + ProgressFile.loadSeconds(StartupProgress.UNKNOWN_BYTES));
        assertEquals(end, r[1], 1e-3);
        assertEquals((start + end) / 2, r[0], 1e-3);
        assertEquals(List.of(), warned);
    }

    /** stop() while the ticker reads a load's fraction: it ends, and the last report (done = next = 1) is written. */
    @Test void stoppingTheTickerAsItReadsLeavesTheLastReportToBeWritten() throws Exception {
        Path file = tmp.resolve("p.json");
        List<String> warned = new CopyOnWriteArrayList<>();
        var p = progress(file, warned, "/no/a.gguf");
        p.built();
        var reading = new CountDownLatch(1);
        var release = new java.util.concurrent.atomic.AtomicBoolean();
        p.loading("a", 0, 1, () -> {
            reading.countDown();
            while (!release.get()) Thread.onSpinWait();   // an engine's read that takes a while, not interruptible
            return 0.5;
        });
        assertTrue(reading.await(10, TimeUnit.SECONDS));
        var stopper = Thread.ofPlatform().start(p::stop);
        Thread.sleep(100);   // stop() under way as the fraction is read
        release.set(true);
        stopper.join(10_000);
        assertFalse(stopper.isAlive());
        p.finish();
        assertEquals(List.of(), warned);
        assertArrayEquals(new double[] {1, 1}, ProgressFileTest.read(file), 0);
    }

    /**
     * The ticker reads the model before's fraction, nearly 1, as the next model's load begins: that isn't taken for
     * the next one's, whose step would otherwise jump almost to its end and stay there.
     */
    @Test void aFractionReadOfTheModelBeforeIsntTakenForTheNextOnes() throws Exception {
        Path file = tmp.resolve("p.json");
        List<String> warned = new CopyOnWriteArrayList<>();
        var p = progress(file, warned, "/no/a.gguf", "/no/b.gguf");
        p.built();
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        p.loading("a", 0, 2, () -> {
            reading.countDown();
            try { release.await(); } catch (InterruptedException e) { throw new RuntimeException(e); }
            return 0.99;
        });
        assertTrue(reading.await(10, TimeUnit.SECONDS));
        double endOfA = ProgressFileTest.read(file)[1];
        var second = Thread.ofPlatform().start(() -> p.loading("b", 1, 2, () -> Double.NaN));
        Thread.sleep(200);   // the second load begins (or waits to) while the first's fraction is read
        release.countDown();
        second.join(10_000);
        long deadline = System.nanoTime() + 1_000_000_000L;   // time for the ticker to write what it read
        while (ProgressFileTest.read(file)[0] == endOfA && System.nanoTime() < deadline) Thread.sleep(10);
        double[] r = ProgressFileTest.read(file);
        assertArrayEquals(new double[] {endOfA, 1}, r, 1e-4, "a's load done, nothing of b's");
        p.stop();
        assertEquals(List.of(), warned);
    }
}
