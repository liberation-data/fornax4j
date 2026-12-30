package org.fornax4j.server;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.api.Image;
import org.fornax4j.api.Video;
import org.fornax4j.api.VideoProgress;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.internal.Stopper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VideoJobsTest {

    /**
     * A job in progress says {@code loading} from its start, while its set is found, fetched or loaded and the engine has
     * told nothing yet (a download of 40 GB, say): never a {@code null} phase, which fornax-api's client would read as
     * sampling before it read loading.
     */
    @Test void aJobInProgressIsLoadingUntilTheEngineTells() throws Exception {
        var started = new CountDownLatch(1);
        var hold = new CountDownLatch(1);
        var engines = new StubEngines() {
            @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
                started.countDown();
                try { hold.await(30, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                throw new IllegalStateException("not made");
            }
        };
        try (var jobs = new VideoJobs(engines, null, InstantSource.system(), 1L << 20, m -> {})) {
            var plan = new Engines.VideoJob("ltx-2.5-distilled", VideoRequest.of("a kiln").withFrames(9).withSeed(1),
                    1344, 896, 2);
            var job = jobs.submit(plan);
            assertTrue(started.await(30, TimeUnit.SECONDS));
            var json = job.json();
            assertEquals("in_progress", json.get("status"));
            assertEquals("loading", json.get("phase"));
            hold.countDown();
        }
    }

    /**
     * A job loading its set says what the load unloaded to make room and about how long it takes, as its engine tells
     * it ({@code loading}, #733): null until the load reports, the report while it loads, as fornax-api's client reads
     * it back, and null again once it generates.
     */
    @Test void aLoadingJobNamesWhatItUnloaded() throws Exception {
        var report = new org.fornax4j.api.LoadReport("ltx-2.5-distilled", List.of(new org.fornax4j.api.LoadReport.Unloaded(
                "qwen3-8b", 9_000_000_000L, java.time.Duration.ofMillis(6250))), java.time.Duration.ofSeconds(21));
        var told = new java.util.concurrent.SynchronousQueue<String>();
        var next = new java.util.concurrent.SynchronousQueue<String>();
        var engines = new StubEngines() {
            @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
                try {
                    progress.accept(new VideoProgress(VideoProgress.Phase.LOADING, 0, 0, 0, 1, 2, 0));
                    told.put("loading");
                    next.take();
                    progress.accept(new VideoProgress(VideoProgress.Phase.LOADING, 0, 0, 0, 1, 2, 0, null, report));
                    told.put("reported");
                    next.take();
                    progress.accept(new VideoProgress(VideoProgress.Phase.QUEUED, -1, 0, 0, 1, 2, 0));
                    told.put("queued");
                    next.take();
                    progress.accept(new VideoProgress(VideoProgress.Phase.GENERATING, 0, 1, 8, 1, 2, 0.1));
                    told.put("generating");
                    next.take();
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                throw new IllegalStateException("not made");
            }
        };
        try (var jobs = new VideoJobs(engines, null, InstantSource.system(), 1L << 20, m -> {})) {
            var job = jobs.submit(plan(1));
            assertEquals("loading", told.poll(30, TimeUnit.SECONDS));
            assertNull(job.json().get("loading"), "the load hasn't reported yet");
            assertTrue(job.json().containsKey("loading"));
            next.put("go");
            assertEquals("reported", told.poll(30, TimeUnit.SECONDS));
            var json = job.json();
            assertEquals("loading", json.get("phase"));
            assertEquals(Map.of("model", "ltx-2.5-distilled", "expected_seconds", 21.0, "unloaded", List.of(Map.of(
                    "id", "qwen3-8b", "bytes", 9_000_000_000L, "reload_seconds", 6.25))),
                    withoutNulls(json.get("loading")));
            assertEquals(report, org.fornax4j.api.internal.LoadReports.parse(
                    org.fornax4j.Json.parse(Json.write(json.get("loading")))), "as fornax-api's client reads it back");
            next.put("go");
            assertEquals("queued", told.poll(30, TimeUnit.SECONDS));
            assertNotNull(job.json().get("loading"), "waiting its turn again is the same wait");
            next.put("go");
            assertEquals("generating", told.poll(30, TimeUnit.SECONDS));
            assertNull(job.json().get("loading"), "loaded: nothing more to say");
            next.put("go");
        }
    }

    /** A JSON value with its maps' null fields left out, for comparing with {@code Map.of}. */
    @SuppressWarnings("unchecked")
    static Object withoutNulls(Object v) {
        if (v instanceof Map<?, ?> m) {
            var out = new java.util.LinkedHashMap<String, Object>();
            m.forEach((k, x) -> { if (x != null) out.put((String) k, withoutNulls(x)); });
            return out;
        }
        if (v instanceof List<?> l) return l.stream().map(VideoJobsTest::withoutNulls).toList();
        return v;
    }

    /**
     * A clip is made at the class its request asked for ({@code X-Fornax-Priority}), though the maker's thread that
     * makes it has none of its own: the job takes it as it is asked for, on the request's thread (#975).
     */
    @Test void aJobIsMadeAtTheClassItsRequestAskedFor() throws Exception {
        var classes = new java.util.concurrent.CopyOnWriteArrayList<java.util.Optional<org.fornax4j.api.Priority>>();
        var engines = new StubEngines() {
            @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
                classes.add(org.fornax4j.api.Priority.requested());
                throw new IllegalStateException("not made");
            }
        };
        try (var jobs = new VideoJobs(engines, null, InstantSource.system(), 1L << 20, m -> {})) {
            var request = VideoRequest.of("a kiln").withFrames(9);
            var background = org.fornax4j.api.Priority.where(org.fornax4j.api.Priority.BACKGROUND, () -> jobs.submit(
                    new Engines.VideoJob("ltx-2.5-distilled", request.withSeed(1), 1344, 896, 2)));
            await(background, "failed");
            var plain = jobs.submit(new Engines.VideoJob("ltx-2.5-distilled", request.withSeed(2), 1344, 896, 2));
            await(plain, "failed");
            assertEquals(List.of(java.util.Optional.of(org.fornax4j.api.Priority.BACKGROUND),
                    java.util.Optional.empty()), classes, "the second asked for none, and the maker's thread kept none from the first");
        }
    }

    /**
     * A job holds its first frame, which may be 50 MB, only while it waits: the maker takes it as the job starts, so the
     * jobs of an hour, done or being made, hold none of them. What the job says of itself stays.
     */
    @Test void aJobLetsGoOfItsFirstFrameAsItStarts() throws Exception {
        var started = new CountDownLatch(1);
        var hold = new CountDownLatch(1);
        var seen = new java.util.concurrent.CopyOnWriteArrayList<Image>();
        var engines = new StubEngines() {
            @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
                seen.add(job.request().image());
                if (job.request().seed() == 1) {
                    started.countDown();
                    try { hold.await(30, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return clip(job);
                }
                throw new IllegalStateException("not made");
            }
        };
        Image first = Image.of(FornaxServerTest.picture("png", 672, 448));
        try (var jobs = new VideoJobs(engines, null, InstantSource.system(), 1L << 20, m -> {})) {
            var request = VideoRequest.of("a kiln").withFrames(9).withImage(first);
            var made = jobs.submit(new Engines.VideoJob("ltx-2.5-distilled", request.withSeed(1), 1344, 896, 2));
            assertTrue(started.await(30, TimeUnit.SECONDS));
            synchronized (jobs) { assertNull(made.plan, "taken by the maker as it started"); }
            var failed = jobs.submit(new Engines.VideoJob("ltx-2.5-distilled", request.withSeed(2), 1344, 896, 2));
            synchronized (jobs) { assertNotNull(failed.plan.request().image(), "held while it waits, for the engine"); }
            hold.countDown();
            await(failed, "failed");
            assertEquals("completed", made.json().get("status"));
            assertEquals(2, seen.size());
            for (var image : seen) assertNotNull(image, "the engine had it");
            for (var j : List.of(made, failed)) {
                synchronized (jobs) { assertNull(j.plan); }
                assertEquals("672x448", j.json().get("draft_size"));
                assertEquals("ltx-2.5-distilled", j.json().get("model"));
            }
            assertEquals(1L, made.json().get("seed"));
            assertEquals(2L, failed.json().get("seed"));
        }
    }

    /**
     * Jobs that fail at once take no storage and never wait long, so neither the storage cap nor the line's bounds them:
     * past {@link VideoJobs#MAX_JOBS} kept, a new job is a 429 ({@code video_jobs_full}) whose {@code Retry-After} is when
     * the first of them expires, rather than one more held in memory for its hour; deleting one makes room.
     */
    @Test void keptJobsAreBoundedEvenWithoutFiles() throws Exception {
        var engines = new StubEngines() {
            @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
                throw new IllegalStateException("not made");
            }
        };
        var now = new AtomicReference<>(Instant.parse("2026-12-09T00:00:00Z"));
        try (var jobs = new VideoJobs(engines, null, now::get, 1L << 20, m -> {})) {
            var plan = new Engines.VideoJob("ltx-2.5-distilled", VideoRequest.of("a kiln").withFrames(9).withSeed(1),
                    1344, 896, 2);
            VideoJobs.Job first = null;
            for (int i = 0; i < VideoJobs.MAX_JOBS; i++) {
                var job = jobs.submit(plan);
                if (first == null) first = job;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (!"failed".equals(job.json().get("status")) && System.nanoTime() < deadline) Thread.sleep(1);
                assertEquals("failed", job.json().get("status"));
            }
            now.set(now.get().plusSeconds(600));
            var full = assertThrows(ApiError.class, () -> jobs.submit(plan));
            assertEquals(429, full.status);
            assertEquals("video_jobs_full", full.code);
            assertEquals(3000L, full.retryAfter, "when the first kept expires");
            jobs.delete(first.id);
            assertNotNull(jobs.submit(plan));
        }
    }

    /**
     * A queued job deleted is let go of at once, its first frame with it, not held by the maker's line until the clip
     * being made ends: else creating and deleting jobs while one clip runs would fill the heap.
     */
    @Test void aQueuedJobDeletedLeavesTheMakersLine() throws Exception {
        var hold = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var engines = new StubEngines() {
            @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
                started.countDown();
                try { hold.await(30, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                throw new IllegalStateException("not made");
            }
        };
        try (var jobs = new VideoJobs(engines, null, InstantSource.system(), 1L << 20, m -> {})) {
            var plan = new Engines.VideoJob("ltx-2.5-distilled", VideoRequest.of("a kiln").withFrames(9).withSeed(1),
                    1344, 896, 2);
            jobs.submit(plan);
            assertTrue(started.await(30, TimeUnit.SECONDS));
            for (int round = 0; round < 10; round++)
                for (int i = 0; i < VideoJobs.MAX_WAITING; i++) jobs.delete(jobs.submit(plan).id);
            assertEquals(0, jobs.waiting(), "no deleted job left in the maker's line");
            assertEquals(1, jobs.list().size(), "only the one being made is kept");
            hold.countDown();
        }
    }

    /**
     * A job deleted while its engine is still finding its set (a download, #605) is gone at once, keeps nothing, and the
     * maker goes on to the next job without waiting for the download: the stop reaches the engine through the job's
     * {@link Stopper}, and the job's clip ending in a stopped cancellation isn't a failure.
     */
    @Test void aJobDeletedWhileItsEngineFindsItsSetVanishesAndTheNextStartsAtOnce() throws Exception {
        var finding = new CountDownLatch(1);
        var reached = new CountDownLatch(1);
        var download = new CountDownLatch(1);
        var engines = new StubEngines() {
            @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
                if (job.request().seed() != 1) return clip(job);
                finding.countDown();
                stop.during(() -> { reached.countDown(); download.countDown(); }, () -> {
                    try { download.await(30, TimeUnit.SECONDS); }   // the download: only a stop ends it
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return null;
                });
                throw new java.util.concurrent.CancellationException("stopped while its set was found");
            }
        };
        try (var jobs = new VideoJobs(engines, null, InstantSource.system(), 1L << 20, m -> {})) {
            var first = jobs.submit(plan(1));
            var second = jobs.submit(plan(2));
            assertTrue(finding.await(30, TimeUnit.SECONDS));
            assertEquals("loading", first.json().get("phase"));
            jobs.delete(first.id);
            assertTrue(reached.await(30, TimeUnit.SECONDS), "the delete reached the engine");
            await(second, "completed");
            assertEquals(1, jobs.list().size(), "the deleted job keeps nothing, and didn't fail");
        }
    }

    /**
     * The line is the jobs in the order asked: one clip made at a time, the rest each told its place, made oldest first
     * once the one before is done; one deleted while it waits is never made.
     */
    @Test void jobsAreMadeOneAtATimeInTheOrderAsked() throws Exception {
        var hold = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var made = new java.util.concurrent.CopyOnWriteArrayList<Long>();
        var running = new java.util.concurrent.atomic.AtomicInteger();
        var most = new java.util.concurrent.atomic.AtomicInteger();
        var engines = new StubEngines() {
            @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
                most.accumulateAndGet(running.incrementAndGet(), Math::max);
                try {
                    made.add(job.request().seed());
                    started.countDown();
                    try { hold.await(30, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return clip(job);
                } finally { running.decrementAndGet(); }
            }
        };
        try (var jobs = new VideoJobs(engines, null, InstantSource.system(), 1L << 20, m -> {})) {
            var first = jobs.submit(plan(1));
            assertTrue(started.await(30, TimeUnit.SECONDS));
            List<VideoJobs.Job> waiting = new java.util.ArrayList<>();
            for (long seed = 2; seed <= 1 + VideoJobs.MAX_WAITING; seed++) waiting.add(jobs.submit(plan(seed)));
            for (int i = 0; i < waiting.size(); i++)
                assertEquals(i + 1, waiting.get(i).json().get("queue_position"));
            jobs.delete(waiting.get(1).id);
            assertEquals(2, waiting.get(2).json().get("queue_position"), "moved up");
            hold.countDown();
            await(waiting.getLast(), "completed");
            assertEquals("completed", first.json().get("status"));
            assertEquals(List.of(1L, 2L, 4L, 5L), made);
            assertEquals(1, most.get(), "one at a time");
        }
    }

    /**
     * A clip made but not kept, for a failure that isn't an {@link java.io.IOException} (here a clock that throws when
     * the job is completed), fails its job rather than leaving it in progress for ever, deletes the file it wrote, and
     * the line goes on.
     */
    @Test void aClipThatCantBeKeptFailsItsJobAndLeavesNoFile(@TempDir Path data) throws Exception {
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        InstantSource clock = () -> {
            if (armed.compareAndSet(true, false)) throw new IllegalStateException("the clock broke");
            return Instant.parse("2026-12-09T00:00:00Z");
        };
        var engines = new StubEngines() {
            @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
                if (job.request().seed() == 1) armed.set(true);   // the next instant asked for, completing it, throws
                return clip(job);
            }
        };
        try (var jobs = new VideoJobs(engines, data, clock, 1L << 20, m -> {})) {
            var job = jobs.submit(plan(1));
            await(job, "failed");
            @SuppressWarnings("unchecked") var error = (Map<String, Object>) job.json().get("error");
            assertEquals("server_error", error.get("code"));
            assertTrue(((String) error.get("message")).contains("couldn't be kept"), error.toString());
            assertEquals(List.of(), clips(jobs.madeDir()), "the file written deleted");
            assertEquals(0, jobs.stored());
            await(jobs.submit(plan(2)), "completed");
            assertEquals(1, clips(jobs.madeDir()).size());
        }
    }

    /**
     * A write that fails partway, as on a full disk ({@code /dev/full}, where the job's file leads), fails the job and
     * leaves nothing where its file was.
     */
    @Test void aWriteThatFailsLeavesNoFile(@TempDir Path data) throws Exception {
        Path full = Path.of("/dev/full");
        Assumptions.assumeTrue(Files.isWritable(full), "a device that is always full");
        var hold = new CountDownLatch(1);
        var engines = new StubEngines() {
            @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
                try { hold.await(30, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return new Video(new byte[1 << 20], 1344, 896, 9, 24, 9 / 24.0, 1, true);
            }
        };
        try (var jobs = new VideoJobs(engines, data, InstantSource.system(), 1L << 30, m -> {})) {
            var job = jobs.submit(plan(1));
            Path file = jobs.dir().resolve(job.id + ".mp4");
            Files.createSymbolicLink(file, full);   // its write runs out of room
            hold.countDown();
            await(job, "failed");
            assertTrue(String.valueOf(job.json().get("error")).contains("couldn't be kept"), job.json().toString());
            assertFalse(Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS), "nothing left where it was written");
            assertEquals(0, jobs.stored());
        }
    }

    /**
     * Every way a job leaves (deleted, expired, closed) frees its bytes, its file and its slot together: the storage
     * cap that refused a job lets the next one in once the kept clip goes, and close leaves no folder.
     */
    @Test void aJobLeavingFreesItsBytesFileAndSlot(@TempDir Path data) throws Exception {
        var now = new AtomicReference<>(Instant.parse("2026-12-09T00:00:00Z"));
        var engines = new StubEngines() {
            @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) { return clip(job); }
        };
        Path dir;
        var jobs = new VideoJobs(engines, data, now::get, MP4.length, m -> {});
        try {
            var deleted = jobs.submit(plan(1));
            await(deleted, "completed");
            dir = jobs.madeDir();
            assertEquals(List.of(dir.resolve(deleted.id + ".mp4")), clips(dir));
            assertEquals(MP4.length, jobs.stored());
            assertEquals("video_storage_full", assertThrows(ApiError.class, () -> jobs.submit(plan(2))).code);
            jobs.delete(deleted.id);
            assertEquals(List.of(), clips(dir), "deleted: its file");
            assertEquals(0, jobs.stored(), "its bytes");
            assertEquals(List.of(), jobs.list(), "its slot");
            assertEquals(404, assertThrows(ApiError.class, () -> jobs.delete(deleted.id)).status);

            var expired = jobs.submit(plan(2));
            await(expired, "completed");
            now.set(now.get().plus(VideoJobs.KEPT));
            assertEquals(List.of(), jobs.list(), "expired: its slot");
            assertEquals(List.of(), clips(dir), "its file");
            assertEquals(0, jobs.stored(), "its bytes");

            var closed = jobs.submit(plan(3));
            await(closed, "completed");
            assertEquals(1, clips(dir).size());
            jobs.close();
            assertFalse(Files.exists(dir), "closed: its file, and the folder");
            assertNull(jobs.madeDir());
            assertThrows(java.io.IOException.class, jobs::dir, "no folder made again once closed");
            assertEquals(503, assertThrows(ApiError.class, () -> jobs.submit(plan(4))).status);
            assertTrue(Files.isDirectory(data.resolve("videos")), "the data directory's videos folder is shared");
        } finally { jobs.close(); }
    }

    /**
     * Two servers on one data directory each keep their own clips: neither's start nor close deletes the other's. A
     * folder whose server is gone (its lock free) is deleted at the next start; one being made (no lock yet) is left.
     */
    @Test void serversSharingADataDirectoryKeepTheirOwnClips(@TempDir Path data, @TempDir Path probe) throws Exception {
        var engines = new StubEngines() {
            @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) { return clip(job); }
        };
        Path videos = data.resolve("videos");
        Path dead = Files.createDirectories(videos.resolve(VideoJobs.RUN + "dead"));
        Files.writeString(dead.resolve(VideoJobs.LOCK), "");
        Files.write(dead.resolve("video_0.mp4"), MP4);
        Path born = Files.createDirectories(videos.resolve(VideoJobs.RUN + "born"));
        var b = new VideoJobs(engines, data, InstantSource.system(), 1L << 20, m -> {});
        try (var a = new VideoJobs(engines, data, InstantSource.system(), 1L << 20, m -> {})) {
            a.start();
            assertFalse(Files.exists(dead), "a server gone: its folder deleted");
            assertTrue(Files.isDirectory(born), "a folder being made, its lock not yet there, left");
            var ja = a.submit(plan(1));
            await(ja, "completed");
            Path fa = a.madeDir().resolve(ja.id + ".mp4");
            assertTrue(Files.exists(fa));

            b.start();
            assertTrue(Files.exists(fa), "b's start leaves a's clip");
            var jb = b.submit(plan(2));
            await(jb, "completed");
            Path fb = b.madeDir().resolve(jb.id + ".mp4");
            assertNotEquals(a.madeDir(), b.madeDir(), "a folder each");
            Path bDir = b.madeDir();
            b.close();
            assertFalse(Files.exists(bDir), "b's own folder deleted");
            assertFalse(Files.exists(fb));
            assertTrue(Files.exists(fa), "b's close leaves a's clip");
            try (var in = a.content(ja.id).in()) { assertArrayEquals(MP4, in.readAllBytes()); }

            try (var c = new VideoJobs(engines, data, InstantSource.system(), 1L << 20, m -> {})) {
                c.start();
                assertTrue(Files.exists(fa), "a running: its folder left");
                assertTrue(lockedElsewhere(a.madeDir().resolve(VideoJobs.LOCK), probe), "and its lock held");
            }
        } finally { b.close(); }
    }

    /**
     * A server's folder stays locked, as another process sees it, from the moment its lock is in place: another server in
     * this process that starts then, before the folder is returned, never opens the lock, which on some systems would let
     * go of it; nor does one that starts later.
     */
    @Test void aFolderStaysLockedWhileAnotherServerInThisProcessStarts(@TempDir Path data, @TempDir Path probe)
            throws Exception {
        var other = new VideoJobs(new StubEngines(), data, InstantSource.system(), 1L << 20, m -> {});
        var seen = new AtomicReference<Path>();
        VideoJobs.afterLocked = d -> {
            seen.set(d);
            other.start();
        };
        try (var a = new VideoJobs(new StubEngines(), data, InstantSource.system(), 1L << 20, m -> {})) {
            Path dir = a.dir();
            VideoJobs.afterLocked = d -> {};
            assertEquals(dir, seen.get());
            assertTrue(lockedElsewhere(dir.resolve(VideoJobs.LOCK), probe), "another started as the lock was put in place");
            other.start();
            assertTrue(lockedElsewhere(dir.resolve(VideoJobs.LOCK), probe), "another started later");
            assertTrue(Files.isDirectory(dir));
        } finally {
            VideoJobs.afterLocked = d -> {};
            other.close();
        }
    }

    /** Whether another process finds {@code lock} locked: a lock this one let go of by mistake, it would take. */
    static boolean lockedElsewhere(Path lock, Path scratch) throws Exception {
        Path src = Files.writeString(scratch.resolve("Probe.java"), """
                class Probe {
                    public static void main(String[] a) throws Exception {
                        try (var ch = java.nio.channels.FileChannel.open(java.nio.file.Path.of(a[0]),
                                java.nio.file.StandardOpenOption.WRITE)) {
                            System.exit(ch.tryLock() == null ? 3 : 0);
                        }
                    }
                }
                """);
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Process p = new ProcessBuilder(java.toString(), src.toString(), lock.toString()).inheritIO().start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the probe ended");
        int code = p.exitValue();
        assertTrue(code == 3 || code == 0, "the probe ran: exit " + code);
        return code == 3;
    }

    /** A stand-in mp4: its first box. */
    static final byte[] MP4 = {0, 0, 0, 12, 'f', 't', 'y', 'p', 0, 0, 0, 0};

    static Video clip(Engines.VideoJob job) {
        return new Video(MP4, job.width(), job.height(), 9, 24, 9 / 24.0, job.request().seed(), true);
    }

    static Engines.VideoJob plan(long seed) {
        return new Engines.VideoJob("ltx-2.5-distilled", VideoRequest.of("a kiln").withFrames(9).withSeed(seed),
                1344, 896, 2);
    }

    /** Waits (at most 30 s) until the job's status is {@code status}. */
    static void await(VideoJobs.Job job, String status) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!status.equals(job.json().get("status")) && System.nanoTime() < deadline) Thread.sleep(2);
        assertEquals(status, job.json().get("status"), job.json().toString());
    }

    /** The mp4s in the folder. */
    static List<Path> clips(Path dir) throws java.io.IOException {
        try (var s = Files.list(dir)) { return s.filter(p -> p.toString().endsWith(".mp4")).toList(); }
    }
}
