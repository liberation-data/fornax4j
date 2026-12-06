package org.liberationdata.fornax.cli;

import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.PullListener;
import org.liberationdata.fornax.hub.PullProgress;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;

/**
 * {@code fornax server --progress-file}'s steps, as {@link Server#run} takes them, written to a {@link ProgressFile}: the
 * server made, each {@code -m} catalogue model downloaded if it isn't here, and each {@code -m} model loaded. While a
 * download or a load runs, the file follows its fraction, the load's where its engine reports one.
 */
final class StartupProgress {
    /** How often a load's fraction is read. */
    private static final Duration TICK = Duration.ofMillis(200);
    /** The size assumed for a model whose size isn't known until it is found or downloaded: a 4B chat model's. */
    static final long UNKNOWN_BYTES = 2_500_000_000L;

    private final ProgressFile file;
    private final List<String> specs;
    private final FornaxHub hub;
    /** The downloads planned, by set: what is here already has none. */
    private final List<ModelSet> downloads;
    private DoubleSupplier loading;
    private boolean stopped;
    private Thread ticker;

    private StartupProgress(ProgressFile file, List<String> specs, FornaxHub hub, List<ModelSet> downloads) {
        this.file = file;
        this.specs = specs;
        this.hub = hub;
        this.downloads = downloads;
    }

    /** The plan for these {@code -m} specs, and its first report written to {@code path}. */
    static StartupProgress of(Path path, List<String> specs, FornaxHub hub, Consumer<String> warn) {
        List<ProgressFile.Step> steps = new ArrayList<>();
        steps.add(new ProgressFile.Step("server", ProgressFile.BUILD_SECONDS));
        List<ModelSet> downloads = new ArrayList<>();
        for (String spec : specs) {
            ModelSet set = ModelCatalog.byName(spec).orElse(null);
            if (set != null && !hub.status(set).available()) {
                downloads.add(set);
                steps.add(new ProgressFile.Step("download " + set.id(), ProgressFile.downloadSeconds(UNKNOWN_BYTES)));
            }
        }
        for (int i = 0; i < specs.size(); i++)
            steps.add(new ProgressFile.Step("load " + i, ProgressFile.loadSeconds(bytes(specs.get(i), hub))));
        return new StartupProgress(new ProgressFile(path, jvmSeconds(), steps, warn), specs, hub, downloads);
    }

    /** The seconds since this process started, which the JVM's start took: 0 where the platform doesn't say. */
    static double jvmSeconds() {
        return ProcessHandle.current().info().startInstant()
                .map(t -> Math.max(0, Duration.between(t, Instant.now()).toNanos() / 1e9)).orElse(0.0);
    }

    /** The model's files' size, where it is known before the server finds it: a catalogue set here, or a file. */
    static long bytes(String spec, FornaxHub hub) {
        ModelSet set = ModelCatalog.byName(spec).orElse(null);
        try {
            if (set != null) {
                var status = hub.status(set);
                if (!status.available()) return UNKNOWN_BYTES;
                long n = 0;
                for (Path p : status.paths().values()) n += Files.size(p);
                return n;
            }
            Path p = Path.of(spec);
            if (Files.isRegularFile(p)) return Files.size(p);
        } catch (IOException | RuntimeException e) { /* not known */ }
        return UNKNOWN_BYTES;
    }

    /** The server is made: its keys read and its port bound. */
    void built() { file.within(1); }

    /** What follows {@code set}'s download, if it has one: its step begins with the first bytes. */
    PullListener download(ModelSet set) {
        if (!downloads.contains(set)) return PullListener.NONE;
        return new PullListener() {
            private boolean begun, sized;

            @Override public void progress(PullProgress p) {
                if (!begun) { file.begin("download " + set.id()); begun = true; }
                if (!sized && p.setBytesTotal() > 0) { file.resize(ProgressFile.downloadSeconds(p.setBytesTotal())); sized = true; }
                double f = p.fraction();
                if (f >= 0) file.within(f);
            }
        };
    }

    /** {@link org.liberationdata.fornax.server.FornaxServer.Preloading}: the {@code index}th -m model loads now. */
    void loading(String model, int index, int count, DoubleSupplier fraction) {
        // under the ticker's lock: a fraction it read of the model before isn't then taken for this one's
        synchronized (this) {
            file.begin("load " + index);
            if (index < specs.size()) file.resize(ProgressFile.loadSeconds(bytes(specs.get(index), hub)));   // downloaded now
            loading = fraction;
            if (ticker == null && !stopped) ticker = Thread.ofVirtual().name("fornax-progress-file").start(this::tick);
        }
    }

    private synchronized void tick() {
        while (!stopped) {
            if (loading != null) file.within(loading.getAsDouble());
            try { wait(TICK.toMillis()); } catch (InterruptedException e) { return; }
        }
    }

    /** The loads are over, done or failed: no more reading their fraction. */
    void stop() {
        Thread t;
        synchronized (this) { stopped = true; notifyAll(); t = ticker; }
        if (t != null) {
            try { t.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    /** Every step is done, and the URL is printed next. */
    void finish() { file.finish(); }
}
