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
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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
 * <p><b>Linux only, for now.</b> On macOS and Windows the worker isn't confined yet, so a decoder refuses there: its
 * first call throws an IllegalStateException saying so, whatever its {@link Confinement}.
 *
 * <p>Each decoder keeps one worker, started on first use and reused: after the first call a decode costs the IPC and
 * the decoding. Calls on one decoder run one at a time; open several decoders to decode in parallel. The worker:
 * <ul>
 *   <li>is Fornax's child-JVM {@link Worker}: a trimmed environment, no core files, a heartbeat, and a restart (after a
 *   backoff) once it crashes. A crash fails what the worker was decoding, as {@link AvException.Reason#DECODER_CRASHED}:
 *   the input, and any stream open in it (streams decode in their decoder's worker, beside its calls); the next one
 *   goes to a new worker. Give inputs that shouldn't fail together decoders of their own;</li>
 *   <li>has a small heap ({@code -Xmx256m}, unless the options give an {@code -Xmx}), no crash report (it could hold
 *   bytes of the input), and ffmpeg's allocation cap and the OS's memory limits;</li>
 *   <li>is confined by Landlock from its first instruction, as {@code fornax-av-sandbox} starts its JVM (no files but
 *   what it runs from, no writes but its own shared-memory folder, nothing run, no network: {@link Confinement}), and
 *   starts no process;</li>
 *   <li>reads the input only through a callback, the bytes this process hands it: files are read here and passed as
 *   bytes, and the ffmpeg build has no protocols (no file or network access) anyway;</li>
 *   <li>holds at most {@link #streamBudget()} bytes for its streams, across all of them: input fed and not yet read,
 *   and PCM decoded and not yet pulled (an eighth of its heap unless the {@link Confinement} says otherwise). A stream's
 *   decoding pauses until a pull makes room; a feed past it is refused, the stream living on
 *   ({@link AvException.Reason#BACKLOGGED});</li>
 *   <li>stops a decode at its {@link Decode#timeLimit()} through ffmpeg's interrupt callback, and is killed when a
 *   decoder doesn't stop within two seconds of it ({@link AvException.Reason#TIMED_OUT}). The deadline kills the
 *   worker serving that call, and only while the call runs: one that fires as its call returns kills nothing.</li>
 * </ul>
 * The formats it reads: {@link Formats#build()}. ffmpeg's libraries come from the {@code org.fornax4j:fornax-ffmpeg-<os>-<arch>}
 * jar, or your own build ({@code -Dfornax.ffmpeg.library.path}, see the guide).
 */
public final class AudioDecoder implements AutoCloseable {
    /**
     * The worker starts no process: given as a launch mechanism no JDK has, this makes ProcessBuilder.start and
     * Runtime.exec fail there with an Error, whatever calls them. The worker checks it is set ({@link Sandbox}).
     */
    static final String NO_PROCESSES = "jdk.lang.Process.launchMechanism=FORNAX_AV_WORKER_STARTS_NO_PROCESSES";
    /** How long past its time limit a call may run before its worker is killed, from here. */
    static final Duration KILL_AFTER = Duration.ofMillis(2_500);
    private static final ScheduledExecutorService KILLER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "fornax-av-deadline");
        t.setDaemon(true);
        return t;
    });

    private final Worker.Options options;
    private final Confinement confinement;
    private Worker worker;              // guarded by this: made on first use, when how it is confined is worked out
    private SandboxLauncher launcher;   // guarded by this: on Linux, what starts it confined
    private byte[] serviceConfig;       // guarded by this
    private boolean closed;             // guarded by this
    private Worker.Instance instance;   // guarded by this
    private final java.util.concurrent.locks.ReentrantLock calls = new java.util.concurrent.locks.ReentrantLock();

    private AudioDecoder(Worker.Options options, Confinement confinement) {
        this.confinement = Objects.requireNonNull(confinement);
        this.options = hardened(Objects.requireNonNull(options));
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
     * The most bytes this decoder's worker holds for its streams, across all of them: input fed and not yet read by its
     * decoder, and PCM decoded and not yet pulled. It is the {@link Confinement#streamBudget()}, or an eighth of the
     * worker's heap (its {@code -Xmx}, 256 MiB unless the options give one) when that is 0. Unread input alone may take
     * half of it, so the rest is always room for decoded PCM. While the budget is full a stream's decoding pauses, until
     * a pull (of any stream) makes room, and the worker refuses a feed that doesn't fit
     * ({@link AvException.Reason#BACKLOGGED}). An eighth, not more: a feed is copied into the worker's heap twice before
     * it can be checked, beside what the streams hold.
     */
    public long streamBudget() {
        return confinement.streamBudget() > 0 ? confinement.streamBudget() : heapBytes(options.jvmArgs()) / 8;
    }

    /** The heap the worker's JVM is given: the last -Xmx or -XX:MaxHeapSize of {@code args}, as the JVM reads them. */
    static long heapBytes(List<String> args) {
        long heap = HEAP;
        for (String a : args) {
            String size = a.startsWith("-Xmx") ? a.substring(4) : a.startsWith("-XX:MaxHeapSize=") ? a.substring(16) : null;
            if (size == null) continue;
            long b = bytes(size);
            if (b > 0) heap = b;
        }
        return heap;
    }

    /** {@code 256m} and the like in bytes, as the JVM reads a size (k, m, g or t, either case), or -1. */
    private static long bytes(String size) {
        if (size.isEmpty()) return -1;
        int shift = switch (Character.toLowerCase(size.charAt(size.length() - 1))) {
            case 'k' -> 10;
            case 'm' -> 20;
            case 'g' -> 30;
            case 't' -> 40;
            default -> 0;
        };
        String digits = shift == 0 ? size : size.substring(0, size.length() - 1);
        try {
            long n = Long.parseLong(digits);
            return n < 0 || n > Long.MAX_VALUE >> shift ? -1 : n << shift;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** The worker's heap unless its options give one. */
    static final long HEAP = 256L << 20;

    /**
     * The worker's options with fornax-av's own: a small heap and the serial collector unless the options say
     * otherwise, no crash report (it holds memory near the crash, which may be the input's), and glibc's malloc held to
     * two arenas, so that the address-space limit isn't spent on arenas.
     */
    static Worker.Options hardened(Worker.Options o) {
        // (and the guard below: the worker starts no process, ProcessBuilder and Runtime.exec fail in it)
        List<String> args = new ArrayList<>();
        if (o.jvmArgs().stream().noneMatch(a -> a.startsWith("-Xmx") || a.startsWith("-XX:MaxHeapSize"))) args.add("-Xmx" + (HEAP >> 20) + "m");
        if (o.jvmArgs().stream().noneMatch(a -> a.matches("-XX:\\+Use\\w*GC"))) args.add("-XX:+UseSerialGC");
        args.addAll(o.jvmArgs());
        args.add("-XX:+SuppressFatalErrorMessage");
        args.add("-D" + NO_PROCESSES);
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
        byte[] r;
        int starts;
        calls.lock();   // no other call between the open and the count: the stream is the worker's the open ran in (it may start one)
        try {
            r = call("stream.open", args(options).toBytes(), options.timeLimit(), e -> {});
            starts = worker().starts();
        } finally {
            calls.unlock();
        }
        Wire.In in = new Wire.In(r);
        Result.read(in).check();
        return new PushDecoder(this, in.longValue(), options, starts);
    }

    // ---- the worker ----

    /** The worker, starting it with fornax-av's service in it if it isn't running. */
    private synchronized Worker.Instance instance() {
        if (instance == null) {
            try {
                instance = worker().open(AvService.class.getName(), serviceConfig);
            } catch (WorkerCrashedException e) {
                throw launcherRefused(e).orElseThrow(() -> e);
            }
        }
        return instance;
    }

    /**
     * Why {@link SandboxLauncher#PROGRAM} wouldn't run the worker, when that is what {@code e} is: it exited with one of
     * its own codes (1 to 6), having said why in its one line ("fornax-av-sandbox: ..."), before any JVM ran. Then that
     * line is the decoder's refusal (an IllegalStateException), as Landlock missing is, rather than a crash.
     */
    static Optional<IllegalStateException> launcherRefused(WorkerCrashedException e) {
        List<String> out = e.lastOutput();
        if (e.exitCode() < 1 || e.exitCode() > 6 || out.size() != 1 || !out.get(0).startsWith(SandboxLauncher.PROGRAM + ": "))
            return Optional.empty();
        return Optional.of(new IllegalStateException(out.get(0)));
    }

    /** The worker's starts once the service is in it: a stream's worker is gone when this changes. */
    int instanceStarts() {
        instance();
        return worker().starts();
    }

    /**
     * The worker, made on first use, once it is known how it will be confined. On Linux it is started through
     * {@link SandboxLauncher} where the kernel's Landlock has ABI 4 or later; where it hasn't, it isn't started at all
     * ({@link Confinement.Unconfined#REFUSE}), or is started without it, warning ({@link Confinement.Unconfined#WARN}).
     * Also for tests: to open a probe service in it beside the decoder's.
     */
    synchronized Worker worker() {
        if (worker != null) return worker;
        if (closed) throw new IllegalStateException("worker fornax-av is closed");
        Start s = start();
        // the folder the worker loads ffmpeg from, worked out here and given to it: what the rules let it read
        Worker.Options o = options.withJvmArgs(with(options.jvmArgs(), "-Dfornax.ffmpeg.library.path=" + s.folder().toAbsolutePath(), "-XX:-UsePerfData"));
        int abi = -1;
        String unconfined = "";
        if (s.found().abi() >= 4) {
            abi = s.found().abi();
            launcher = SandboxLauncher.of(s.folder(), s.program(), abi, o.classPath() != null ? o.classPath() : System.getProperty("java.class.path"));
        } else {
            unconfined = Sandbox.unconfined(true, s.found());   // start() refused already unless told to warn
        }
        serviceConfig = new Wire.Out().bytes(confinement.encode()).integer(abi).string(unconfined).longValue(streamBudget()).toBytes();
        worker = new Worker("fornax-av", o, launcher);
        return worker;
    }

    /**
     * Why this decoder can't decode here, found without starting its worker: an OS where the worker isn't confined
     * yet, no ffmpeg libraries, or a kernel whose Landlock can't confine the worker while its {@link Confinement}
     * refuses to decode without it. Empty when it can, so a host can say whether it offers decoding before anything is
     * decoded. It finds the libraries (extracting the jar's) and asks the sandbox program for the Landlock ABI, as the
     * first decode does; a settled answer to that is kept, so the decode doesn't ask again.
     */
    public Optional<Unavailable> unavailable() {
        try {
            start();
            return Optional.empty();
        } catch (Unsettled e) {
            return Optional.of(new Unavailable(e.getMessage(), false));
        } catch (IllegalStateException | UnsatisfiedLinkError e) {
            return Optional.of(new Unavailable(e.getMessage(), true));
        }
    }

    /**
     * Why a decoder can't decode here ({@link #unavailable()}).
     *
     * @param reason  why, to show
     * @param settled whether asking again would answer the same: false when the Landlock check was interrupted or got
     *                no answer in time, which the next ask (or decode) checks again
     */
    public record Unavailable(String reason, boolean settled) {}

    /** {@link #start()}'s refusal when the Landlock check had no answer (interrupted, or none in time): ask again later. */
    private static final class Unsettled extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        Unsettled(String message) { super(message); }
    }

    /** What starting the worker takes: the ffmpeg folder, the sandbox program in it, and the Landlock ABI it found. */
    private record Start(Path folder, Path program, SandboxLauncher.Abi found) {}

    /**
     * The one check both {@link #worker()} and {@link #unavailable()} make, so they can't disagree: the OS, the ffmpeg
     * libraries, and Landlock, refused without it unless the {@link Confinement} says to warn. A Landlock check with no
     * answer is refused whatever the Confinement says: no worker starts unconfined for want of an answer.
     *
     * @throws IllegalStateException on an OS where the worker isn't confined yet, without Landlock when it refuses, or
     *                               with no answer from the Landlock check (then the next call checks again)
     * @throws UnsatisfiedLinkError  when no ffmpeg libraries are found
     */
    private Start start() {
        String refused = refusal(System.getProperty("os.name"));
        if (refused != null) throw new IllegalStateException(refused);
        Path folder = FfmpegNatives.folder(ownFolder(options));
        Path program = SandboxLauncher.program(folder);
        SandboxLauncher.Abi found = confinement.pretendNoLandlock() ? new SandboxLauncher.Abi(-1, null) : SandboxLauncher.abi(program);
        if (!found.settled()) throw new Unsettled("fornax-av didn't start its worker: " + found.why() + "; it checks again next time");
        if (found.abi() < 4 && confinement.whenUnconfined() != Confinement.Unconfined.WARN) Sandbox.unconfined(false, found);   // throws, saying why
        return new Start(folder, program, found);
    }

    /** Where the guide says why fornax-av decodes on Linux only, for now. */
    static final String WHERE_IT_DECODES = "https://fornax4j.org/docs/guides/audio-decoding/#the-worker-and-how-it-is-confined";

    /**
     * Why fornax-av won't decode on the OS named {@code osName}, or null on Linux. On macOS and Windows its worker isn't
     * confined yet (that comes in a later release), so it refuses there, whatever the {@link Confinement}.
     */
    static String refusal(String osName) {
        String os = osName.toLowerCase(Locale.ROOT);
        if (os.contains("linux")) return null;
        return "fornax-av decodes only on Linux for now: on " + (os.contains("mac") ? "macOS" : os.contains("win") ? "Windows" : osName)
                + " its worker isn't confined yet, so it refuses (see " + WHERE_IT_DECODES + ")";
    }

    /** For tests: the worker, if one has been made, without making one. */
    synchronized Worker workerIfStarted() { return worker; }

    /** For tests: what started the worker's JVM confined (Linux), or null. */
    synchronized SandboxLauncher launcher() {
        worker();
        return launcher;
    }

    /** The last -Dfornax.ffmpeg.library.path the worker's options give, or this JVM's, or null. */
    private static String ownFolder(Worker.Options o) {
        String own = System.getProperty(FfmpegNatives.PROPERTY);
        String key = "-D" + FfmpegNatives.PROPERTY + "=";
        for (String a : o.jvmArgs()) if (a.startsWith(key)) own = a.substring(key.length());
        return own;
    }

    private static String[] with(List<String> args, String... more) {
        List<String> all = new ArrayList<>(args);
        all.addAll(List.of(more));
        return all.toArray(String[]::new);
    }

    /** For tests: what the worker did to confine itself. */
    String confinementApplied() { return new Wire.In(call("confinement", new byte[0], null, e -> {})).string(); }

    /** For tests: how many streams the worker holds. */
    int streamsInWorker() { return new Wire.In(call("streams", new byte[0], null, e -> {})).integer(); }

    /** For tests: what the worker's streams hold against its budget, across all of them. */
    record Held(int streams, long unread, long pcm, int paused, long budget) {
        long total() { return unread + pcm; }
    }

    /** For tests: what the worker's streams hold now. */
    Held heldInWorker() {
        Wire.In in = new Wire.In(call("streams", new byte[0], null, e -> {}));
        return new Held(in.integer(), in.longValue(), in.longValue(), in.integer(), in.longValue());
    }

    /**
     * For tests: how many of the worker's streams are decoding now, not waiting for input or for room, nor ended. A
     * closed stream counts until its decoding thread ends.
     */
    int workingInWorker() { return new Wire.In(call("streams.working", new byte[0], null, e -> {})).integer(); }

    /**
     * Runs a call in the worker, one at a time (as the worker would anyway), so that a call's deadline is timed from when
     * it starts, not from when it was queued behind another's. With a time limit, the worker is killed when the call runs
     * {@link #KILL_AFTER} past it (the worker's own guard ends it at two seconds); a call that ends with the worker gone
     * is TIMED_OUT then, and DECODER_CRASHED otherwise.
     *
     * <p>The deadline kills the worker serving this call, and only while this call runs: it holds no pid. When it fires
     * it takes its call's {@link Deadline} lock, and kills ({@link Worker#kill}, through the process, never by pid) the
     * worker running then, unless the call has ended; the call marks itself ended under that lock before it lets the
     * next call in. So a deadline that fires as its call returns finds it ended and kills nothing, and the worker it
     * kills can only be this call's: no other call starts, nor starts a worker, while this one runs.
     */
    byte[] call(String method, byte[] args, Duration limit, Consumer<byte[]> events) {
        calls.lock();
        try {
            Worker.Instance i = instance();
            Deadline deadline = null;
            try {
                if (limit != null) {
                    // after a crash the next worker starts with the next call: started first (with the service open in it,
                    // before any input), so that the deadline times this call's decoding, not a JVM's start
                    if (worker().pid() < 0) i.invoke("confinement", new byte[0], null, e -> {});
                    long ms = saturatedMillis(limit) > Long.MAX_VALUE - KILL_AFTER.toMillis() ? -1 : saturatedMillis(limit) + KILL_AFTER.toMillis();
                    if (ms > 0) {
                        deadline = new Deadline(worker());
                        deadline.arm(timer.schedule(deadline, ms));
                    }
                }
                return i.invoke(method, args, null, events);
            } catch (WorkerCrashedException e) {
                var refused = launcherRefused(e);   // a new worker, after a crash, that the launcher wouldn't start
                if (refused.isPresent()) throw refused.get();
                if ((deadline != null && deadline.killed()) || e.exitCode() == AvService.STUCK)
                    throw new AvException(AvException.Reason.TIMED_OUT, "decoding took longer than its time limit of " + (limit == null ? "?" : limit.toMillis())
                            + " ms and didn't stop, so its worker was ended: the next decode starts a new one");
                // not e's message, nor e as the cause: the worker's last output may be a crash's, and hold bytes of the input
                throw new AvException(AvException.Reason.DECODER_CRASHED, "the decoder crashed its worker process on this input (exit code " + e.exitCode()
                        + e.signal().stream().mapToObj(s -> ", signal " + s).findFirst().orElse("") + "); the next decode starts a new worker");
            } finally {
                if (deadline != null) deadline.end();   // before the next call can start: from here it kills nothing
            }
        } finally {
            calls.unlock();
        }
    }

    /** Schedules a call's deadline: {@link #KILLER}, or for tests a timer they fire themselves. */
    interface Timer {
        Future<?> schedule(Runnable task, long millis);
    }

    /** For tests: what schedules calls' deadlines. */
    volatile Timer timer = (task, ms) -> KILLER.schedule(task, ms, TimeUnit.MILLISECONDS);

    /**
     * One call's deadline: when it fires, it kills the worker running then, if its call hasn't ended. Its lock orders
     * the two: once {@link #end} has returned, {@link #run} kills nothing.
     */
    static final class Deadline implements Runnable {
        private final Worker worker;
        private boolean ended, killed;   // guarded by this
        private Future<?> scheduled;     // guarded by this

        Deadline(Worker worker) { this.worker = worker; }

        synchronized void arm(Future<?> f) {
            scheduled = f;
            if (ended) f.cancel(false);
        }

        @Override public synchronized void run() {
            if (ended) return;
            killed = true;
            worker.kill();   // the process running now, which is this call's: none other runs while it does
        }

        synchronized void end() {
            ended = true;
            if (scheduled != null) scheduled.cancel(false);
        }

        synchronized boolean killed() { return killed; }
    }

    private static long saturatedMillis(Duration d) {
        try { return d.toMillis(); } catch (ArithmeticException tooLong) { return Long.MAX_VALUE; }
    }

    /** Stops the worker. Idempotent. */
    @Override public void close() {
        Worker w;
        synchronized (this) {
            closed = true;
            w = worker;
        }
        if (w != null) w.close();
    }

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
        private float[] pcm;
        private int n;

        Collector(Decode options) {
            this.options = options;
            this.pcm = new float[(int) Math.min(1 << 16, limit())];
        }

        /**
         * The most floats a decode may give: {@link Decode#maxDecodedBytes()}, and no more than an array holds. The buffer
         * never grows past it, so a decode holds about twice the limit at most, never more (#937): while the buffer grows,
         * the old one and the new (each at most the limit), and as {@link #audio} splits it, the buffer and the result.
         */
        private long limit() { return Math.min(options.maxDecodedBytes() / Float.BYTES, Integer.MAX_VALUE - 8); }

        @Override public void accept(byte[] e) {
            if (e[0] == AvService.INFO) {
                Wire.In in = new Wire.In(java.util.Arrays.copyOfRange(e, 1, e.length));
                rate = in.integer();
                channels = in.integer();
                info = readInfo(in);
                return;
            }
            int floats = (e.length - 1) / Float.BYTES;
            if ((long) n + floats > limit())   // the worker holds to maxDecodedBytes too
                throw new AvException(AvException.Reason.TOO_LARGE, "its decoded audio is over the limit of " + (limit() < options.maxDecodedBytes() / Float.BYTES
                        ? limit() * Float.BYTES + " bytes, what one array holds" : options.maxDecodedBytes() + " bytes"));
            // doubling, as a buffer does, but never past the limit, which the check above holds n + floats to
            if (n + floats > pcm.length) pcm = java.util.Arrays.copyOf(pcm, (int) Math.min(Math.max(n + floats, 2L * pcm.length), limit()));
            ByteBuffer.wrap(e, 1, floats * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(pcm, n, floats);
            n += floats;
        }

        /** For tests: the floats the buffer holds room for now. */
        int capacity() { return pcm.length; }

        /** What was gathered, and forgets it (the buffer too, so only the result is held): an empty Audio when nothing was. */
        Audio audio() {
            int r = rate != 0 ? rate : options.sampleRate();
            Audio a;
            if (channels == 2) {
                float[] left = new float[n / 2], right = new float[n / 2];
                for (int i = 0; i < left.length; i++) { left[i] = pcm[2 * i]; right[i] = pcm[2 * i + 1]; }
                a = new Audio(left, right, r);
            } else {
                float[] mono = java.util.Arrays.copyOf(pcm, n);
                pcm = new float[0];   // before ofMono's copy, so the buffer and two copies are never held at once
                a = Audio.ofMono(mono, r);
            }
            n = 0;
            pcm = new float[0];
            return a;
        }
    }

    @Override public String toString() {
        Worker w;
        synchronized (this) { w = worker; }
        return "AudioDecoder[" + confinement + ", worker " + (w != null && w.isRunning() ? "pid " + w.pid() : "not running") + "]";
    }
}
