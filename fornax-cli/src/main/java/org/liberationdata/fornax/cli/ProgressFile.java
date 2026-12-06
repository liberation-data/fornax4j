package org.liberationdata.fornax.cli;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code fornax server --progress-file PATH}: how far the server's startup has got, for an app that starts it and shows
 * a bar until it prints its URL. Each report replaces the file whole (a temporary file beside it, then a rename), so a
 * reader never sees half of one: {@code {"schema":1,"done":D,"next":N}}, where {@code done} is the fraction of the
 * startup finished and {@code next} where the step under way ends, {@code 0 <= done <= next <= 1}. Neither ever goes
 * down. The last report, written just before the URL is printed, is {@code done = next = 1}; a startup that fails leaves
 * the last report it wrote. This is the protocol Embabel Worlds' own backend uses for its startup bar.
 *
 * <p>The steps are the JVM's start (as long as it took), the server made (keys read, port bound), each model
 * downloaded if it isn't here, and each model loaded, each weighted by the seconds it is expected to take ({@link
 * Step#seconds}). Each step's end is placed in what is left of the bar in proportion to its seconds among the steps still
 * to run, so a step whose estimate changes (a download, once its size is known) moves only what is ahead.
 */
final class ProgressFile {
    /**
     * Seconds each step is expected to take, measured on a Ryzen AI Max+ 395 (Radeon 8060S, Vulkan, NVMe), three starts
     * each, the files in the page cache: making the server (from {@code main} to its port bound: reading the keys, and
     * the classes that loads) took 0.2 s; loading Qwen3 0.6B (0.64 GB) took 0.4 to 0.8 s and Qwen3 4B (2.5 GB) 0.8 to
     * 1.8 s, which 0.4 s plus 0.3 s a GB fits. A download's seconds are its size over a nominal 50 MB/s: there is
     * nothing to measure there before the pull starts.
     */
    static final double BUILD_SECONDS = 0.2;
    static final double LOAD_SECONDS = 0.4;
    static final double LOAD_SECONDS_PER_GB = 0.3;
    static final double DOWNLOAD_SECONDS_PER_GB = 1 / 0.05;

    /** A step, and the seconds it is expected to take. */
    static final class Step {
        final String name;
        double seconds;

        Step(String name, double seconds) { this.name = name; this.seconds = Math.max(seconds, 1e-3); }

        @Override public String toString() { return name + " " + seconds + "s"; }
    }

    private final Path file;
    private final List<Step> steps;
    private final java.util.function.Consumer<String> warn;
    /** A report after the first failed: the server runs on, without reports. */
    private boolean broken;
    private int current = -1;
    private double start, done, next;
    /** The report in the file: one the same isn't written again. */
    private String written;

    /**
     * Writes the first report: the JVM's start, which took {@code jvmSeconds}, done, and {@code steps[0]} under way.
     * Fails, as a startup mistake, when the file can't be written; a later report that can't be is said once to
     * {@code warn}, and none follows: the server starts all the same.
     */
    ProgressFile(Path file, double jvmSeconds, List<Step> steps, java.util.function.Consumer<String> warn) {
        this.warn = warn;
        if (steps.isEmpty()) throw new IllegalArgumentException("no steps");
        this.file = file.toAbsolutePath();
        this.steps = new ArrayList<>(steps);
        double total = Math.max(jvmSeconds, 0);
        for (Step s : steps) total += s.seconds;
        done = Math.max(jvmSeconds, 0) / total;
        begin(steps.get(0).name);
    }

    /** The seconds a model of {@code bytes} is expected to take to load. */
    static double loadSeconds(long bytes) { return LOAD_SECONDS + LOAD_SECONDS_PER_GB * bytes / 1e9; }

    /** The seconds a download of {@code bytes} is expected to take. */
    static double downloadSeconds(long bytes) { return DOWNLOAD_SECONDS_PER_GB * bytes / 1e9; }

    /**
     * Step {@code name}, the next one, starts: the one before is done. Its end is placed in what is left in proportion
     * to its seconds among the steps still to run. Steps planned before it that didn't run (a download found not needed
     * after all: the model came meanwhile, or was named twice) are skipped.
     */
    synchronized void begin(String name) {
        int i = current + 1;
        while (i < steps.size() && !steps.get(i).name.equals(name)) i++;
        if (i >= steps.size())
            throw new IllegalStateException("step " + name + " isn't ahead: " + steps.subList(Math.min(current + 1, steps.size()), steps.size()));
        if (current >= 0) done = Math.max(done, next);
        current = i;
        start = done;
        place();
    }

    /** The step under way is now expected to take {@code seconds} in all: a download, once its size is known. */
    synchronized void resize(double seconds) {
        steps.get(current).seconds = Math.max(seconds, 1e-3);
        place();
    }

    /** The step under way is {@code fraction} done, from 0 to 1; NaN (not known) changes nothing. */
    synchronized void within(double fraction) {
        if (Double.isNaN(fraction)) return;
        double f = Math.clamp(fraction, 0.0, 1.0);
        write(Math.max(done, start + f * (next - start)), next);
    }

    /** Every step is done: {@code done = next = 1}. */
    synchronized void finish() { write(1, 1); }

    private void place() {
        double left = 0;
        for (int i = current; i < steps.size(); i++) left += steps.get(i).seconds;
        double end = current == steps.size() - 1 ? 1 : start + (1 - start) * steps.get(current).seconds / left;
        write(done, Math.max(next, end));
    }

    private void write(double done, double next) {
        if (broken) return;
        done = Math.max(this.done, done);
        next = Math.min(1, Math.max(Math.max(this.next, next), done));
        String json = String.format(Locale.ROOT, "{\"schema\":1,\"done\":%.4f,\"next\":%.4f}", done, next);
        if (json.equals(written)) { this.done = done; this.next = next; return; }
        try {
            Path dir = file.getParent();
            Path tmp = Files.createTempFile(dir, "." + file.getFileName() + ".", ".tmp");
            try {
                Files.writeString(tmp, json, StandardCharsets.UTF_8);
                replace(tmp);
            } finally { Files.deleteIfExists(tmp); }
        } catch (IOException e) {
            String why = "--progress-file " + file + ": " + e.getMessage();
            if (current <= 0 && this.next == 0) throw new UncheckedIOException(why, e);   // the first report
            broken = true;
            warn.accept(why + "; no more progress reports");
            return;
        }
        this.done = done;
        this.next = next;
        written = json;
    }

    /**
     * Renames {@code tmp} over the file. On Windows a reader that has the file open without sharing its deletion (as
     * most do) makes the rename fail for as long as it reads: tried again a few times, so that isn't taken for a file
     * that can't be written.
     */
    private void replace(Path tmp) throws IOException {
        for (int tries = 1; ; tries++) {
            try {
                try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException e) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
                return;
            } catch (AccessDeniedException e) {
                if (tries == 10) throw e;
                try { Thread.sleep(20); }
                catch (InterruptedException i) { Thread.currentThread().interrupt(); throw e; }
            }
        }
    }
}
