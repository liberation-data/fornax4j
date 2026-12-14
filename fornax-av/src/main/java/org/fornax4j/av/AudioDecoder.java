package org.fornax4j.av;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.fornax4j.Audio;
import org.fornax4j.Wire;
import org.fornax4j.Worker;
import org.fornax4j.WorkerCrashedException;

/**
 * Decodes audio files and streams (MP3, Ogg Opus and Vorbis, FLAC, WebM/Matroska Opus, WAV PCM, μ-law and A-law) to
 * fornax-core's {@link Audio}, with ffmpeg's LGPL libraries, in a worker process of its own: never in this one. There is
 * no in-process mode. A crash, a hang or an exploit in a decoder ends that process, not the application.
 *
 * <p>Each decoder keeps one worker, started on first use and reused: after the first call a decode costs the IPC and
 * the decoding. Calls on one decoder run one at a time; open several decoders to decode in parallel. The worker:
 * <ul>
 *   <li>is Fornax's child-JVM {@link Worker}: a trimmed environment, no core files, a heartbeat, and a restart (after a
 *   backoff) once it crashes. A crash fails only the input it was decoding, as {@link AvException.Reason#DECODER_CRASHED};
 *   the next one goes to a new worker;</li>
 *   <li>has a small heap ({@code -Xmx256m}, unless the options give an {@code -Xmx}), no crash report (it could hold
 *   bytes of the input), and ffmpeg's allocation cap and the OS's memory limits;</li>
 *   <li>confines itself before its first input: on Linux with Landlock (no files but what it runs from, no writes but
 *   its own IPC folder, no network); on macOS and Windows with what each allows ({@link Confinement});</li>
 *   <li>reads the input only through a callback, the bytes this process hands it: files are read here and passed as
 *   bytes, and the ffmpeg build has no protocols (no file or network access) anyway;</li>
 *   <li>stops a decode at its {@link Decode#timeLimit()} through ffmpeg's interrupt callback, and is killed when a
 *   decoder doesn't stop within two seconds of it ({@link AvException.Reason#TIMED_OUT}).</li>
 * </ul>
 * The formats it reads: {@link Formats#build()}. ffmpeg's libraries come from the {@code org.fornax4j:fornax-ffmpeg-<os>-<arch>}
 * jar, or your own build ({@code -Dfornax.ffmpeg.library.path}, see the guide).
 */
public final class AudioDecoder implements AutoCloseable {
    /** How long past its time limit a call may run before its worker is killed, from here. */
    static final Duration KILL_AFTER = Duration.ofMillis(2_500);
    private static final ScheduledExecutorService KILLER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "fornax-av-deadline");
        t.setDaemon(true);
        return t;
    });

    private final Worker worker;
    private final Confinement confinement;
    private Worker.Instance instance;   // guarded by this

    private AudioDecoder(Worker.Options options, Confinement confinement) {
        this.confinement = Objects.requireNonNull(confinement);
        this.worker = new Worker("fornax-av", hardened(Objects.requireNonNull(options)));
    }

    /** A decoder with Fornax's default worker options and {@link Confinement#DEFAULT}. Its worker starts on first use. */
    public static AudioDecoder open() { return open(Worker.Options.DEFAULT); }

    /** A decoder whose worker is launched with {@code options} (its JVM arguments, heartbeat, environment...). */
    public static AudioDecoder open(Worker.Options options) { return open(options, Confinement.DEFAULT); }

    /** A decoder whose worker is launched with {@code options} and confines itself as {@code confinement} says. */
    public static AudioDecoder open(Worker.Options options, Confinement confinement) { return new AudioDecoder(options, confinement); }

    /** What the ffmpeg build reads. */
    public static Formats formats() { return Formats.build(); }

    /**
     * The worker's options with fornax-av's own: a small heap and the serial collector unless the options say
     * otherwise, no crash report (it holds memory near the crash, which may be the input's), and glibc's malloc held to
     * two arenas, so that the address-space limit isn't spent on arenas.
     */
    static Worker.Options hardened(Worker.Options o) {
        List<String> args = new ArrayList<>();
        if (o.jvmArgs().stream().noneMatch(a -> a.startsWith("-Xmx") || a.startsWith("-XX:MaxHeapSize"))) args.add("-Xmx256m");
        if (o.jvmArgs().stream().noneMatch(a -> a.matches("-XX:\\+Use\\w*GC"))) args.add("-XX:+UseSerialGC");
        args.addAll(o.jvmArgs());
        args.add("-XX:+SuppressFatalErrorMessage");
        Map<String, String> env = new HashMap<>(o.environment());
        env.putIfAbsent("MALLOC_ARENA_MAX", "2");
        return o.withJvmArgs(args.toArray(String[]::new)).withEnvironment(env);
    }

    // ---- one input, whole ----

    /** Decodes {@code input}. */
    public Audio decode(byte[] input, Decode options) {
        Objects.requireNonNull(input);
        Objects.requireNonNull(options);
        if (input.length > options.maxInputBytes()) throw tooLarge(input.length, options);
        Collector c = new Collector(options);
        Result r = Result.read(call("decode", args(options).bytes(input).toBytes(), options.timeLimit(), c));
        r.check();
        return c.audio();
    }

    /** Decodes the file at {@code file}, read here and handed to the worker as bytes. */
    public Audio decode(Path file, Decode options) { return decode(read(file, options), options); }

    /** Decodes what {@code in} gives until its end (it isn't closed). */
    public Audio decode(InputStream in, Decode options) { return decode(read(in, options), options); }

    /** What {@code input} is, from its headers, without decoding it. */
    public AudioInfo probe(byte[] input) { return probe(input, Decode.DEFAULT); }

    public AudioInfo probe(Path file) { return probe(file, Decode.DEFAULT); }

    public AudioInfo probe(InputStream in) { return probe(in, Decode.DEFAULT); }

    /** What {@code input} is, within {@code options}' formats and limits (its input size, time and duration). */
    public AudioInfo probe(byte[] input, Decode options) {
        Objects.requireNonNull(input);
        if (input.length > options.maxInputBytes()) throw tooLarge(input.length, options);
        byte[] result = call("probe", args(options).bytes(input).toBytes(), options.timeLimit(), e -> {});
        Wire.In in = new Wire.In(result);
        Result.read(in).check();
        return readInfo(in);
    }

    public AudioInfo probe(Path file, Decode options) { return probe(read(file, options), options); }

    public AudioInfo probe(InputStream in, Decode options) { return probe(read(in, options), options); }

    /**
     * A push decoder for a live stream (WebM/Opus chunks from a browser's MediaRecorder, say): feed it chunks as they
     * come, pull the PCM decoded so far, finish at the end. It decodes in this decoder's worker, as the chunks arrive.
     */
    public PushDecoder stream(Decode options) {
        Objects.requireNonNull(options);
        int starts = instanceStarts();
        byte[] r = call("stream.open", args(options).toBytes(), null, e -> {});
        Wire.In in = new Wire.In(r);
        Result.read(in).check();
        return new PushDecoder(this, in.longValue(), options, starts);
    }

    // ---- the worker ----

    /** The worker, starting it with fornax-av's service in it if it isn't running. */
    private synchronized Worker.Instance instance() {
        if (instance == null) instance = worker.open(AvService.class.getName(), confinement.encode());
        return instance;
    }

    /** The worker's starts once the service is in it: a stream's worker is gone when this changes. */
    int instanceStarts() {
        instance();
        return worker.starts();
    }

    /** For tests: the worker, to open a probe service in it beside the decoder's. */
    Worker worker() { return worker; }

    /** For tests: what the worker did to confine itself. */
    String confinementApplied() { return new Wire.In(call("confinement", new byte[0], null, e -> {})).string(); }

    /**
     * Runs a call in the worker. With a time limit, the worker is killed when the call runs {@link #KILL_AFTER} past
     * it (the worker's own guard ends it at two seconds); a call that ends with the worker gone is TIMED_OUT then, and
     * DECODER_CRASHED otherwise.
     */
    byte[] call(String method, byte[] args, Duration limit, Consumer<byte[]> events) {
        Worker.Instance i = instance();
        AtomicBoolean killed = new AtomicBoolean();
        ScheduledFuture<?> kill = null;
        if (limit != null) {
            long pid = worker.pid();
            long ms = saturatedMillis(limit) > Long.MAX_VALUE - KILL_AFTER.toMillis() ? -1 : saturatedMillis(limit) + KILL_AFTER.toMillis();
            if (ms > 0) kill = KILLER.schedule(() -> {
                killed.set(true);
                ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
            }, ms, TimeUnit.MILLISECONDS);
        }
        try {
            return i.invoke(method, args, null, events);
        } catch (WorkerCrashedException e) {
            if (killed.get() || e.exitCode() == AvService.STUCK)
                throw new AvException(AvException.Reason.TIMED_OUT, "decoding took longer than its time limit of " + (limit == null ? "?" : limit.toMillis())
                        + " ms and didn't stop, so its worker was ended: the next decode starts a new one");
            // not e's message, nor e as the cause: the worker's last output may be a crash's, and hold bytes of the input
            throw new AvException(AvException.Reason.DECODER_CRASHED, "the decoder crashed its worker process on this input (exit code " + e.exitCode()
                    + e.signal().stream().mapToObj(s -> ", signal " + s).findFirst().orElse("") + "); the next decode starts a new worker");
        } finally {
            if (kill != null) kill.cancel(false);
        }
    }

    private static long saturatedMillis(Duration d) {
        try { return d.toMillis(); } catch (ArithmeticException tooLong) { return Long.MAX_VALUE; }
    }

    /** Stops the worker. Idempotent. */
    @Override public void close() { worker.close(); }

    // ---- what goes in and comes back ----

    static Wire.Out args(Decode options) {
        Wire.Out out = new Wire.Out();
        options.write(out);
        return out;
    }

    private static AvException tooLarge(long bytes, Decode options) {
        return new AvException(AvException.Reason.TOO_LARGE, "the input is " + bytes + " bytes, over its limit of " + options.maxInputBytes());
    }

    private static byte[] read(Path file, Decode options) {
        try {
            long size = Files.size(file);
            if (size > options.maxInputBytes()) throw tooLarge(size, options);
            byte[] b = Files.readAllBytes(file);
            if (b.length > options.maxInputBytes()) throw tooLarge(b.length, options);   // it grew meanwhile
            return b;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] read(InputStream in, Decode options) {
        try {
            byte[] b = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, options.maxInputBytes() + 1));
            if (b.length > options.maxInputBytes()) throw new AvException(AvException.Reason.TOO_LARGE, "the input is over its limit of " + options.maxInputBytes() + " bytes");
            return b;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static AudioInfo readInfo(Wire.In in) {
        return new AudioInfo(in.string(), in.string(), in.integer(), in.integer(), in.longValue());
    }

    /** A call's status: 0, or a reason's ordinal + 1 and why. */
    record Result(int status, String message, long frames) {
        static Result read(Wire.In in) { return new Result(in.integer(), in.string(), in.longValue()); }

        static Result read(byte[] b) { return read(new Wire.In(b)); }

        void check() {
            if (status == 0) return;
            AvException.Reason reason = AvException.Reason.values()[status - 1];
            String m = reason == AvException.Reason.UNSUPPORTED_FORMAT ? message + "; " + Formats.build().describe() : message;
            throw new AvException(reason, m);
        }
    }

    /** Gathers a call's events: the output's rate, channels and what the input is, then its PCM. */
    static final class Collector implements Consumer<byte[]> {
        private final Decode options;
        int rate, channels;
        AudioInfo info;
        private float[] pcm = new float[1 << 16];
        private int n;

        Collector(Decode options) { this.options = options; }

        @Override public void accept(byte[] e) {
            if (e[0] == AvService.INFO) {
                Wire.In in = new Wire.In(java.util.Arrays.copyOfRange(e, 1, e.length));
                rate = in.integer();
                channels = in.integer();
                info = readInfo(in);
                return;
            }
            int floats = (e.length - 1) / Float.BYTES;
            if ((long) (n + floats) * Float.BYTES > options.maxDecodedBytes())   // the worker holds to it too
                throw new AvException(AvException.Reason.TOO_LARGE, "its decoded audio is over the limit of " + options.maxDecodedBytes() + " bytes");
            if (n + floats > pcm.length) pcm = java.util.Arrays.copyOf(pcm, Math.max(n + floats, (int) Math.min(Integer.MAX_VALUE - 8, 2L * pcm.length)));
            ByteBuffer.wrap(e, 1, floats * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(pcm, n, floats);
            n += floats;
        }

        /** What was gathered, and forgets it: an empty Audio when nothing was. */
        Audio audio() {
            int r = rate != 0 ? rate : options.sampleRate();
            Audio a;
            if (channels == 2) {
                float[] left = new float[n / 2], right = new float[n / 2];
                for (int i = 0; i < left.length; i++) { left[i] = pcm[2 * i]; right[i] = pcm[2 * i + 1]; }
                a = new Audio(left, right, r);
            } else {
                a = Audio.ofMono(java.util.Arrays.copyOf(pcm, n), r);
            }
            n = 0;
            return a;
        }
    }

    @Override public String toString() {
        return "AudioDecoder[" + confinement + ", worker " + (worker.isRunning() ? "pid " + worker.pid() : "not running") + "]";
    }

    static boolean windows() { return System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows"); }
}
