package org.fornax4j.server;

import org.fornax4j.api.Priority;
import org.fornax4j.api.Video;
import org.fornax4j.api.VideoProgress;
import org.fornax4j.internal.Stopper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * The jobs of {@code POST /v1/videos} ({@link FornaxServer}): a clip takes minutes, longer than a request should be held
 * open, so it is made as a job its client polls by id, and its mp4 is kept to be fetched. A job isn't tied to the
 * connection that asked for it: a client that leaves doesn't stop it; only {@link #delete} does, or expiry.
 *
 * <ul>
 *   <li>One clip is made at a time, by one thread of its own, in the order asked; up to {@link #MAX_WAITING} more
 *       wait their turn, and one more is a 429 ({@code video_queue_full}) with a {@code Retry-After}. One thread rather
 *       than a semaphore the jobs' own threads wait on, as the server's other gates are: a semaphore lets in whichever
 *       thread reaches it first, which needn't be the one asked for first, and a job's place in the line is what it is
 *       told. The line is the jobs themselves: the thread takes the oldest queued job ({@link #next}), so a job
 *       deleted while it waits is simply gone, and nothing else holds it.</li>
 *   <li>Jobs live in memory, and are lost when the server stops. Their files are in a folder of this server's own,
 *       {@code <dataDir>/videos/run-*}, locked while it runs, or in a temporary directory where there is no data
 *       directory, made at the first clip and deleted on close. Servers may share a data directory: at start, only
 *       the folders of servers no longer running (their lock free) are deleted. A file lock rather than a pid in the
 *       folder's name: the system lets go of a lock however its process ends, and a lock is seen across containers
 *       sharing a volume, where a pid may be another process's, or none, though its server runs. Servers in one process
 *       share its locks, so each knows the others' folders by {@link #HELD} and never opens them.</li>
 *   <li>A finished or failed job is kept for {@link #KEPT}, then deleted with its file (looked for every minute, and at
 *       each call). While the files kept take {@code maxStoredBytes} or more, a new job is a 429
 *       ({@code video_storage_full}), with a {@code Retry-After} of when the first of them expires; and so, while
 *       {@link #MAX_JOBS} are kept, is one more ({@code video_jobs_full}), with one of when the first job done expires.
 *       A 429 rather than dropping the oldest early: a job's hour is what its client is told, and another's flood
 *       shouldn't take it.</li>
 *   <li>A job leaves the map in one place, {@link #retire}, whether deleted, expired or closed: it is stopped there and
 *       its file deleted, so a job's bytes, file and slot go together.</li>
 *   <li>Every key sees every job, as every key may do everything on this server; with an allowed-models file, a
 *       caller sees only its own ({@link #sees}).</li>
 * </ul>
 */
final class VideoJobs implements AutoCloseable {
    /** How many jobs may wait their turn beside the one being made. */
    static final int MAX_WAITING = 4;
    /**
     * How many jobs are kept at once, queued, in progress and done: a job that fails at once has no file, so the storage
     * cap doesn't count it, and the line no longer does, yet it is kept its hour.
     */
    static final int MAX_JOBS = 100;
    /** How long a finished or failed job, and its file, is kept. */
    static final Duration KEPT = Duration.ofHours(1);
    /** The most the kept clips may take on disk, by default: 2 GB. */
    static final long MAX_STORED_BYTES = 2L << 30;
    /** The {@code Retry-After} of a job refused for a full line: a clip takes minutes. */
    static final long QUEUE_RETRY_SECONDS = 60;
    /** The folders ({@link #run}) the servers in this process hold, by their real paths. */
    private static final Set<Path> HELD = ConcurrentHashMap.newKeySet();
    /** The prefix of a server's own folder in {@code <dataDir>/videos}. */
    static final String RUN = "run-";
    /** The file in a server's folder that it holds locked while it runs. */
    static final String LOCK = ".lock";
    /** A test seam: run by {@link #run} once the folder's lock is in place, before it returns the folder. */
    static volatile Consumer<Path> afterLocked = d -> {};

    /** A job's status, as OpenAI's videos API names them. */
    enum Status { QUEUED, IN_PROGRESS, COMPLETED, FAILED }

    private final Engines engines;
    /** {@code <dataDir>/videos}, or null for a temporary directory. */
    private final Path home;
    private final InstantSource clock;
    private final long maxStoredBytes;
    private final Consumer<String> log;
    /** Guarded by this, as is every job's state. In the order asked, which is the order they are made in. */
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private long asked;
    /** Made at the first clip; null until then. */
    private Thread maker;
    private ScheduledExecutorService sweeper;
    private boolean closed;
    /**
     * Guards the clips' folder: {@link #dir}, {@link #held}, {@link #dirClosed}, and a clip's write into it, so that
     * close can't delete the folder while a clip is written, nor a clip be written once it has. Never taken with this
     * held.
     */
    private final Object folder = new Object();
    private Path dir;
    /** The lock file's channel, which holds {@link #dir}'s lock while this runs; null for a temporary directory. */
    private FileChannel held;
    private boolean dirClosed;

    /**
     * @param dataDir        the server's data directory, whose {@code videos} folder holds the clips, in a folder per
     *                       server; null for a temporary directory
     * @param clock          what expiry is timed by: the system's, or a test's
     * @param maxStoredBytes the most the kept clips may take before a new job is refused
     */
    VideoJobs(Engines engines, Path dataDir, InstantSource clock, long maxStoredBytes, Consumer<String> log) {
        this.engines = engines;
        this.home = dataDir == null ? null : dataDir.resolve("videos");
        this.clock = clock;
        this.maxStoredBytes = maxStoredBytes;
        this.log = log;
    }

    /**
     * Deletes the folders in {@code <dataDir>/videos} of servers no longer running, their jobs lost with them: those
     * whose lock it can take. A running server's, in this process or another, is left alone, as is one being made, its
     * lock not yet in place.
     */
    void start() {
        if (home == null || !Files.isDirectory(home)) return;
        try (var runs = Files.newDirectoryStream(home, RUN + "*")) {
            for (Path d : runs) removeIfDead(d);
        } catch (IOException | DirectoryIteratorException e) {
            log.accept("couldn't look for earlier servers' videos in " + home + ": " + e.getMessage());
        }
    }

    /**
     * Deletes {@code d} if its lock is free. A folder this process holds isn't opened at all: on some systems closing any
     * channel to a file lets go of every lock the process holds on it, which would free a running server's.
     */
    private void removeIfDead(Path d) {
        Path lock = d.resolve(LOCK);
        if (!Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS)) return;   // being made: see run()
        try {
            if (HELD.contains(d.toRealPath())) return;   // a server running in this process
            FileChannel ch = FileChannel.open(lock, StandardOpenOption.WRITE);
            FileLock taken;
            try { taken = ch.tryLock(); }
            catch (OverlappingFileLockException e) { taken = null; }   // held in this process after all: running
            catch (IOException | RuntimeException e) {
                ch.close();
                throw e;
            }
            if (taken == null) ch.close();   // held: a server running
            else removeRun(d, ch);
        } catch (NoSuchFileException e) {   // its server deleted it meanwhile
        } catch (IOException e) {
            log.accept("couldn't delete an earlier server's videos in " + d + ": " + DataFiles.reason(e));
        }
    }

    /** One clip asked for, and how far it has got. */
    final class Job {
        final String id = "video_" + HexFormat.of().formatHex(randomBytes());
        /**
         * What it makes ({@link Engines#checkVideo}), only while it waits: the maker takes it as the job starts
         * ({@link #next}), so that its first and end frames, which may be 50 MB each, aren't held the hour the job is
         * kept. What the job says of itself is copied out of it below.
         */
        Engines.VideoJob plan;
        final long order;
        final Instant created;
        final String model;
        final Long seed;
        /** The size asked for: the draft's, for two-stage. */
        final int draftWidth, draftHeight;
        /**
         * The class its request asked for ({@link FornaxServer#requestedPriority}), null for none: taken here, on the
         * request's thread, for the maker's thread, which has none, to make the clip at.
         */
        final Priority priority = Priority.requested().orElse(null);
        /**
         * The call its request was ({@link Access.Call}), null for none: taken here with its priority, so that its clip
         * is decided on and recorded for its caller, and only its caller sees the job ({@link #sees}).
         */
        final Access.Call call = Access.current();
        /** Told by {@link #retire}: stops the clip between its steps. */
        final Stopper stop = new Stopper();
        Status status = Status.QUEUED;
        String phase;
        int step, steps, stage = 1, stages;
        double fraction;
        /** About how long the clip will take from here, as the provider last said; null with nothing to go by. */
        java.time.Duration remaining;
        /** While loading, what the load unloaded and about how long it takes, as the provider last said; else null. */
        org.fornax4j.api.LoadReport loading;
        Instant completed, expires;
        /** The clip's, once made: as planned until then. */
        int width, height, frames, fps;
        double seconds;
        boolean audio;
        Path file;
        long bytes;
        String errorCode, errorMessage;

        Job(Engines.VideoJob plan, long order, Instant created) {
            this.plan = plan;
            this.order = order;
            this.created = created;
            this.model = plan.model();
            this.seed = plan.request().seed();
            this.draftWidth = plan.request().width();
            this.draftHeight = plan.request().height();
            this.stages = plan.stages();
            this.width = plan.width();
            this.height = plan.height();
            this.frames = plan.request().frames();
            this.fps = plan.request().fps();
            this.seconds = plan.request().seconds();
            this.audio = plan.request().audio();
        }

        /**
         * The job as the routes give it, OpenAI's video object and Fornax4j's own fields: {@code id}, {@code object}
         * ({@code video}), {@code model}, {@code status}, {@code progress} (0 to 100), {@code phase} ({@code loading},
         * {@code generating} or {@code encoding} while in progress, else null), {@code step} and {@code steps} (of the
         * stage), {@code stage} and {@code stages}, {@code queue_position} (from 1 while queued, else 0),
         * {@code created_at}, {@code completed_at} and {@code expires_at} (Unix seconds, null until it is done),
         * {@code size} (the clip's, twice the draft's for two-stage), {@code draft_size} (the size asked for),
         * {@code frames}, {@code fps}, {@code seconds}, {@code seed}, {@code audio}, and {@code error} ({@code code} and
         * {@code message} once failed, else null), and Fornax4j's {@code remaining_seconds}: about how long the clip will
         * take from here, while in progress and where there is something to go by ({@link VideoProgress#remaining}),
         * else null; and its {@code loading}, while its phase is {@code loading} and the load has begun: what the load
         * unloaded to make room and about how long it will take ({@link org.fornax4j.api.internal.LoadReports}), else
         * null.
         */
        Map<String, Object> json() {
            synchronized (VideoJobs.this) {
                return Json.obj("id", id, "object", "video", "model", model,
                        "status", status.name().toLowerCase(Locale.ROOT),
                        "progress", status == Status.COMPLETED ? 100 : (int) Math.floor(Math.clamp(fraction, 0, 1) * 100),
                        "phase", status == Status.IN_PROGRESS ? phase : null, "step", step, "steps", steps,
                        "stage", stage, "stages", stages, "queue_position", status == Status.QUEUED ? position(this) : 0,
                        "created_at", created.getEpochSecond(), "completed_at", seconds(completed),
                        "expires_at", seconds(expires), "size", width + "x" + height,
                        "draft_size", draftWidth + "x" + draftHeight, "frames", frames, "fps", fps, "seconds", this.seconds,
                        "seed", seed, "audio", audio,
                        "remaining_seconds", status == Status.IN_PROGRESS
                                ? org.fornax4j.api.internal.ProgressComments.seconds(remaining) : null,
                        "loading", status == Status.IN_PROGRESS && "loading".equals(phase) && loading != null
                                ? org.fornax4j.api.internal.LoadReports.json(loading) : null,
                        "error", errorCode == null ? null : Json.obj("code", errorCode, "message", errorMessage));
            }
        }
    }

    private static Long seconds(Instant t) { return t == null ? null : t.getEpochSecond(); }

    private static byte[] randomBytes() {
        byte[] b = new byte[12];
        ThreadLocalRandom.current().nextBytes(b);
        return b;
    }

    /** A queued job's place in the line, from 1 (next). */
    private int position(Job job) {
        int n = 0;
        for (Job j : jobs.values()) if (j.status == Status.QUEUED && j.order <= job.order) n++;
        return n;
    }

    /**
     * Queues the clip, to be made once those before it are: a 429 while {@link #MAX_WAITING} wait already, while the
     * clips kept take the most they may, or while {@link #MAX_JOBS} are kept; a 503 once closing.
     */
    Job submit(Engines.VideoJob plan) {
        sweep();
        synchronized (this) {
            if (closed) throw new ApiError(503, "server_error", "the server is stopping", null, "server_busy");
            long stored = stored();
            if (stored >= maxStoredBytes)
                throw ApiError.busy("the videos kept here take " + mb(stored) + ", the most this server keeps ("
                        + mb(maxStoredBytes) + "): a new one is made once one expires, an hour after it was made, or is "
                        + "deleted (DELETE /v1/videos/{id})", "video_storage_full", untilFirstExpires(true));
            if (jobs.size() >= MAX_JOBS)
                throw ApiError.busy(MAX_JOBS + " videos are kept here already, the most this server keeps: a new one is "
                        + "made once one expires, an hour after it was done, or is deleted (DELETE /v1/videos/{id})",
                        "video_jobs_full", untilFirstExpires(false));
            if (waiting() >= MAX_WAITING)
                throw ApiError.busy(MAX_WAITING + " videos are waiting their turn already, the most that may: a clip is "
                        + "made at a time, so try again once one has started", "video_queue_full", QUEUE_RETRY_SECONDS);
            Job job = new Job(plan, asked++, clock.instant());
            jobs.put(job.id, job);
            if (maker == null) {
                maker = thread(this::makeAll, "fornax-server-video");
                maker.start();
                sweeper = Executors.newSingleThreadScheduledExecutor(r -> thread(r, "fornax-server-video-expiry"));
                sweeper.scheduleWithFixedDelay(this::sweepLogged, 1, 1, TimeUnit.MINUTES);
            }
            notifyAll();   // the maker, if it waits for a job
            return job;
        }
    }

    /** A daemon platform thread: a clip is one long native call, which would pin a virtual thread's carrier. */
    private static Thread thread(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    private static String mb(long bytes) { return String.format(Locale.ROOT, "%.0f MB", bytes / 1e6); }

    /** The bytes the clips kept take. */
    synchronized long stored() {
        long n = 0;
        for (Job j : jobs.values()) n += j.bytes;
        return n;
    }

    /** Whole seconds until the first job done (with a file, if {@code withFile}) expires, at least 1. */
    private long untilFirstExpires(boolean withFile) {
        Instant now = clock.instant();
        return jobs.values().stream().filter(j -> (!withFile || j.bytes > 0) && j.expires != null)
                .mapToLong(j -> (Duration.between(now, j.expires).toMillis() + 999) / 1000).min().orElse(1);
    }

    /** The server's extension points, which a job's clip is decided on and recorded by; none by default. */
    volatile Access access = Access.NONE;

    /**
     * Whether the call bound now may see, fetch or delete {@code j}: with any of the server's extension points
     * ({@link Access#active}), only its own caller's (by name) and the server's own work; without, every one, as before.
     */
    boolean sees(Job j) {
        if (!access.active()) return true;
        Access.Call now = Access.current();
        if (now == null) return false;
        return now.caller.equals(Access.SERVER) || j.call != null && j.call.caller.name().equals(now.caller.name());
    }

    /** The job, unless it was deleted, has expired, or isn't the caller's to see ({@link #sees}): a 404. */
    Job get(String id) {
        sweep();
        synchronized (this) { return find(id); }
    }

    /** The job by this id, with this held: a 404 without one. */
    private Job find(String id) {
        Job j = jobs.get(id);
        if (j == null || !sees(j)) throw notFound(id);   // another caller's: as one not here, so none learns of another's
        return j;
    }

    private static ApiError notFound(String id) {
        return new ApiError(404, "invalid_request_error", "no video " + id + " here: it was deleted, or expired an hour "
                + "after it was done (GET /v1/videos lists them)", null, "video_not_found");
    }

    /**
     * The clips queued or being made, whoever asked for them, oldest first: work a stop waiting for idle waits for
     * (#1449), each as {@code waiting_for} lists it.
     */
    synchronized List<Underway.Work> underway() {
        return jobs.values().stream().filter(j -> j.status == Status.QUEUED || j.status == Status.IN_PROGRESS)
                .sorted(Comparator.comparingLong((Job j) -> j.order))
                .map(j -> new Underway.Work("video", j.model, j.created)).toList();
    }

    /** Every job the caller may see ({@link #sees}), newest first. */
    List<Job> list() {
        sweep();
        synchronized (this) {
            List<Job> out = new ArrayList<>(jobs.values().stream().filter(this::sees).toList());
            out.sort(Comparator.comparingLong((Job j) -> j.order).reversed());
            return out;
        }
    }

    /** A completed job's mp4, opened, and its length. */
    record Content(InputStream in, long bytes) {}

    /**
     * The job's mp4, opened while the job is in the map, so that {@link #retire}, which deletes the file only once the
     * job has left it, can't delete it before it is open: a 404 as {@link #get} is, and a 409
     * ({@code video_not_ready}) for a job not completed (queued, in progress, or failed).
     */
    Content content(String id) throws IOException {
        sweep();
        synchronized (this) {
            Job j = find(id);
            if (j.status != Status.COMPLETED)
                throw new ApiError(409, "invalid_request_error", id + " is " + j.status.name().toLowerCase(Locale.ROOT)
                        + ": its mp4 is here once its status is completed", null, "video_not_ready");
            return new Content(Files.newInputStream(j.file), j.bytes);
        }
    }

    /**
     * Deletes the job and its file ({@link #retire}): one queued leaves the line, one being made is stopped between the
     * engine's steps, and the line goes on once its set is given back. A 404 as {@link #get} is.
     */
    void delete(String id) {
        if (!retire(get(id))) throw notFound(id);   // retired by another call meanwhile
    }

    /**
     * Takes the job out of the map, then, outside the lock, stops it (its clip's progress takes the lock) and deletes
     * its file: the one way a job leaves, so that its slot, its bytes in {@link #stored} and its file go together.
     * Its maker, if it is being made, keeps nothing of it after ({@link #kept}). False if it had left already.
     */
    private boolean retire(Job job) {
        Path f;
        synchronized (this) {
            if (!jobs.remove(job.id, job)) return false;
            f = job.file;
        }
        job.stop.stop();
        if (f != null) deleteFile(f);
        return true;
    }

    /** What the maker takes from the line: the job, started, and what it makes, now held only by the maker. */
    private record Turn(Job job, Engines.VideoJob plan) {}

    /** The maker's thread: each job in turn, until closed. */
    private void makeAll() {
        for (Turn t; (t = next()) != null; ) {
            try { make(t.job(), t.plan()); }
            catch (RuntimeException | Error e) {   // failed() itself failed (a log or clock that throws): the line goes on
                log.accept("video " + t.job().id + " failed: " + e);
            }
        }
    }

    /**
     * The oldest queued job, started (in progress, its plan taken from it), once there is one; null once closed. The map
     * is in the order asked, so this is the line.
     */
    private synchronized Turn next() {
        while (!closed) {
            for (Job j : jobs.values())
                if (j.status == Status.QUEUED) {
                    j.status = Status.IN_PROGRESS;
                    j.phase = "loading";   // until the engine tells: its set found, downloaded where it may be, and loaded
                    Engines.VideoJob plan = j.plan;
                    j.plan = null;
                    return new Turn(j, plan);
                }
            try { wait(); }
            catch (InterruptedException e) { /* close's: closed says so */ }
        }
        return null;
    }

    /**
     * Makes the job's clip and keeps it. Whatever happens, the job ends: completed ({@link #kept}), failed, or, deleted
     * or closed meanwhile, already retired; and a file written for it that isn't kept is deleted here, so a write that
     * fails partway (a full disk) leaves nothing.
     */
    private void make(Job job, Engines.VideoJob plan) {
        Video clip = null;
        Path file = null;
        try {
            Video[] made = {null};
            Runnable run = () -> made[0] = job.priority == null ? engines.video(plan, p -> progress(job, p), job.stop)
                    : Priority.where(job.priority, () -> engines.video(plan, p -> progress(job, p), job.stop));
            if (job.call == null) run.run();
            else access.runAs(job.call.caller, job.call.request, () -> {   // its own record: its request has ended
                try { run.run(); }
                // told while its call is bound, as a route's is: a 409 names only the models its caller may know of
                // (Access#knowing), and is told as its caller may see it, decided in its clip's call: each call is
                // its own, so the clip's runAs asks observe again, under the same request id as the request that made
                // the job
                catch (RuntimeException e) {
                    ApiError a = e instanceof ApiError x ? x : ApiError.server(e);
                    if ("insufficient_memory".equals(a.code)) throw access.toldTo(Access.current(), a);
                    throw e;
                }
            });
            clip = made[0];
            synchronized (folder) {
                file = dir().resolve(job.id + ".mp4");
                Files.write(file, clip.mp4());
            }
            if (!kept(job, clip, file)) deleteFile(file);   // retired meanwhile
        } catch (Throwable e) {
            if (file != null) deleteFile(file);
            if (e instanceof CancellationException && job.stop.requested()) return;   // retired: nothing is kept
            failed(job, e instanceof CancellationException   // stopped by the provider, not by a delete
                    ? ApiError.server("the clip was stopped on the server before it was done")
                    : clip != null ? ApiError.server("the clip was made, but couldn't be kept: " + e.getMessage()) : e);
        }
    }

    /** What the clip tells of its progress, while in progress: waiting for its set is loading it, as far as it is told. */
    private synchronized void progress(Job job, VideoProgress p) {
        if (job.status != Status.IN_PROGRESS) return;
        job.phase = switch (p.phase()) {
            case QUEUED, LOADING -> "loading";
            case GENERATING -> "generating";
            case ENCODING -> "encoding";
        };
        job.step = p.step();
        job.steps = p.steps();
        job.stage = Math.max(1, p.stage());
        if (p.stages() > 0) job.stages = p.stages();
        job.fraction = p.fraction();
        job.remaining = p.remaining();
        // kept from the load's report until the clip moves on: a QUEUED told after it is the same wait
        if (p.loadReport() != null) job.loading = p.loadReport();
        else if (p.phase() != VideoProgress.Phase.QUEUED && p.phase() != VideoProgress.Phase.LOADING) job.loading = null;
    }

    /**
     * The job completed with its clip, written to {@code file}, as the clip says it is (its size, frames, sound), to
     * expire in {@link #KEPT}: unless it was retired, or the server closed, meanwhile (false).
     */
    private synchronized boolean kept(Job job, Video clip, Path file) {
        if (closed || jobs.get(job.id) != job) return false;
        Instant now = clock.instant();
        job.status = Status.COMPLETED;
        job.fraction = 1;
        job.file = file;
        job.bytes = clip.mp4().length;
        job.width = clip.width();
        job.height = clip.height();
        job.frames = clip.frames();
        job.fps = clip.fps();
        job.seconds = clip.seconds();
        job.audio = clip.audio();
        done(job, now);
        return true;
    }

    /**
     * The job failed, as the route's error would have said it: its {@code code} the error's (a model unloaded meanwhile
     * where models load only when told to {@code model_not_loaded}, one that doesn't fit {@code insufficient_memory}, a
     * model that failed {@code model_failed}), else {@code invalid_request} for the request's fault and
     * {@code server_error} for the server's; its message as the error's body has it, without local paths. The server's
     * own failures are logged with them.
     */
    private void failed(Job job, Throwable e) {
        ApiError a = e instanceof ApiError x ? x : e instanceof IllegalArgumentException
                ? ApiError.badRequest(e.getMessage(), null) : ApiError.server(e);
        if (a.status >= 500) log.accept("video " + job.id + " failed: " + e);
        String message = String.valueOf(Json.map(a.body().get("error")).get("message"));
        synchronized (this) {
            if (jobs.get(job.id) != job) return;
            Instant now = clock.instant();
            job.status = Status.FAILED;
            job.errorCode = a.code != null ? a.code : a.status < 500 ? "invalid_request" : "server_error";
            job.errorMessage = message;
            done(job, now);
        }
    }

    /** The job is done at {@code now}, to be kept for {@link #KEPT}. */
    private static void done(Job job, Instant now) {
        job.completed = now;
        job.expires = now.plus(KEPT);
    }

    /** Retires the jobs that have expired ({@link #retire}): those found under the lock, retired outside it. */
    void sweep() {
        List<Job> expired = new ArrayList<>();
        synchronized (this) {
            Instant now = clock.instant();
            for (Job j : jobs.values()) if (j.expires != null && !now.isBefore(j.expires)) expired.add(j);
        }
        for (Job j : expired) retire(j);
    }

    /** The minute's sweep: whatever it throws is logged, so that the schedule, which a throw would end, goes on. */
    private void sweepLogged() {
        try { sweep(); }
        catch (Throwable e) { log.accept("couldn't delete the expired videos: " + e); }
    }

    private void deleteFile(Path f) {
        try { Files.deleteIfExists(f); }
        catch (IOException e) { log.accept("couldn't delete " + f + ": " + DataFiles.reason(e)); }
    }

    /**
     * The clips' folder, made at the first clip: this server's own in {@code <dataDir>/videos} ({@link #run}), or a
     * temporary one. Once closed, an {@link IOException}: nothing makes a folder again after close has deleted it.
     */
    Path dir() throws IOException {
        synchronized (folder) {
            if (dirClosed) throw new IOException("the server is stopping");
            if (dir == null) dir = home != null ? run(Files.createDirectories(home)) : Files.createTempDirectory("fornax-videos");
            return dir;
        }
    }

    /**
     * A new folder of this server's own in {@code home}, {@code run-*}, its {@link #LOCK} held in {@link #held} while
     * this runs, so that another server's {@link #start} leaves it. The lock is taken under another name and then
     * renamed into place, so that a folder whose {@link #LOCK} is there is always locked while its server runs: there
     * is no moment another server could take it first. It is in {@link #HELD} before its {@link #LOCK} is there, so
     * that no server in this process ever opens it ({@link #removeIfDead}).
     */
    private Path run(Path home) throws IOException {
        Path d = Files.createTempDirectory(home, RUN).toRealPath();
        Path taking = d.resolve(LOCK + ".new");
        FileChannel ch = FileChannel.open(taking, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        HELD.add(d);
        try {
            ch.lock();
            Files.move(taking, d.resolve(LOCK), StandardCopyOption.ATOMIC_MOVE);
            afterLocked.accept(d);
        } catch (IOException | RuntimeException e) {
            ch.close();
            empty(d, p -> true);
            HELD.remove(d);
            throw e;
        }
        held = ch;
        return d;
    }

    /** How many jobs wait their turn, not yet started. */
    synchronized int waiting() {
        int n = 0;
        for (Job j : jobs.values()) if (j.status == Status.QUEUED) n++;
        return n;
    }

    /** The clips' folder if one has been made (and not deleted by close); else null. For tests. */
    Path madeDir() {
        synchronized (folder) { return dirClosed ? null : dir; }
    }

    /**
     * Retires every job ({@link #retire}: the clip being made is stopped, those waiting never start), stops the threads,
     * and deletes this server's own folder, and only that: jobs don't outlast the server, and another server's clips
     * in the same data directory are its own.
     */
    @Override public void close() {
        List<Job> left;
        Thread m;
        ScheduledExecutorService s;
        synchronized (this) {
            if (closed) return;
            closed = true;
            left = new ArrayList<>(jobs.values());
            m = maker;
            s = sweeper;
            notifyAll();
        }
        for (Job j : left) retire(j);
        if (m != null) {
            m.interrupt();
            s.shutdownNow();
        }
        synchronized (folder) {   // after a clip being written: it is deleted with the folder
            dirClosed = true;
            if (dir != null) {
                if (held != null) {
                    removeRun(dir, held);
                    HELD.remove(dir);
                }
                else empty(dir, p -> true);
            }
        }
    }

    /** Deletes a server's folder whose lock {@code ch} holds: its clips first, then, the lock let go, the lock and it. */
    private void removeRun(Path d, FileChannel ch) {
        Path lock = d.resolve(LOCK);
        empty(d, p -> !p.equals(d) && !p.equals(lock));
        try { ch.close(); }
        catch (IOException e) { log.accept("couldn't let go of " + lock + ": " + DataFiles.reason(e)); }
        empty(d, p -> true);
    }

    /** Deletes what in {@code d}, and {@code d} itself, {@code which} picks, without following links; logs what it can't. */
    private void empty(Path d, Predicate<Path> which) {
        try (Stream<Path> s = Files.walk(d)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList())
                if (which.test(p)) Files.deleteIfExists(p);
        } catch (IOException | UncheckedIOException e) {
            log.accept("couldn't delete " + d + ": " + e.getMessage());
        }
    }
}
