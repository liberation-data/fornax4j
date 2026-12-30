package org.fornax4j.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.internal.Json;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A video on a Fornax4j Server, against a stand-in one (#554): the job posted, polled until it is done, its progress
 * heard, its mp4 fetched; a cancel as the job's DELETE; the server's refusals and a failed job as the exceptions they
 * stand for; and what is read from it bounded. Each GET of the job answers with the next reply a test queued, the last
 * one again once they run out.
 */
class RemoteVideoTest {
    static final String MODEL = "ltx-2.5-distilled", ID = "video_0123456789abcdef01234567", JOB = "/v1/videos/" + ID;

    HttpServer server;
    final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
    RemoteServer remote;
    RemoteServer.RemoteModel model;
    final List<String> requests = new CopyOnWriteArrayList<>();
    volatile String posted;
    /** The POST's reply: its status, body and {@code Retry-After} (or null). */
    volatile String[] post = {"200", job("\"status\":\"queued\",\"queue_position\":2"), null};
    final ConcurrentLinkedQueue<String[]> polls = new ConcurrentLinkedQueue<>();
    volatile String[] lastPoll;
    /** The content's reply: its bytes, or, where {@link #contentLength} is set, that length said and nothing sent. */
    volatile byte[] content = mp4();
    volatile long contentLength = -1;
    /** Where set, the job's DELETE isn't answered until it counts down. */
    volatile java.util.concurrent.CountDownLatch deleteHeld;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(handlers);
        server.start();
        remote = new RemoteServer(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), Secret.of("k1"));
        remote.videoPoll(Duration.ofMillis(5));
        model = remote.new RemoteModel(MODEL, EnumSet.of(Capability.VIDEO));
    }

    @AfterEach void stop() {
        remote.close();
        server.stop(0);
        handlers.shutdownNow();
    }

    private void handle(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String request = ex.getRequestMethod() + " " + ex.getRequestURI().getPath();
        requests.add(request);
        String[] reply;
        if (request.equals("POST /v1/videos")) {
            posted = body;
            reply = post;
        } else if (request.equals("GET " + JOB)) {
            String[] next = polls.poll();
            if (next != null) lastPoll = next;
            reply = lastPoll;
        } else if (request.equals("GET " + JOB + "/content")) {
            ex.getResponseHeaders().set("Content-Type", "video/mp4");
            if (contentLength >= 0) {
                ex.sendResponseHeaders(200, contentLength);
                var out = ex.getResponseBody();
                out.write(mp4());
                out.flush();   // its headers sent, and a start: the client refuses the rest by its length
                try { out.close(); } catch (IOException e) { /* short of its length, as meant */ }
                return;
            }
            ex.sendResponseHeaders(200, content.length);
            try (var out = ex.getResponseBody()) { out.write(content); }
            return;
        } else if (request.equals("DELETE " + JOB)) {
            var held = deleteHeld;
            if (held != null) try { held.await(30, TimeUnit.SECONDS); } catch (InterruptedException e) { return; }
            reply = new String[] {"200", "{\"id\":\"" + ID + "\",\"object\":\"video.deleted\",\"deleted\":true}", null};
        } else reply = null;
        if (reply == null) reply = new String[] {"404", "{\"error\":{\"message\":\"no such endpoint\",\"code\":\"not_found\"}}", null};
        if (reply[2] != null) ex.getResponseHeaders().set("Retry-After", reply[2]);
        byte[] b = reply[1].getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(Integer.parseInt(reply[0]), reply.length > 3 ? 0 : b.length);
        try (var out = ex.getResponseBody()) { out.write(b); }
    }

    /** A job of the distilled set, its clip 1344x896 from a 672x448 draft, with these fields besides. */
    static String job(String fields) {
        return "{\"id\":\"" + ID + "\",\"object\":\"video\",\"model\":\"" + MODEL + "\",\"size\":\"1344x896\","
                + "\"draft_size\":\"672x448\",\"frames\":9,\"fps\":24,\"seconds\":0.375,\"seed\":7,\"audio\":true,"
                + "\"stages\":2," + fields + "}";
    }

    private void poll(String fields) { polls.add(new String[] {"200", job(fields), null}); }

    /** An mp4's first box, as a client checks a clip for one. */
    static byte[] mp4() {
        return new byte[] {0, 0, 0, 12, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 1, 2, 3};
    }

    private static <T> T unwrap(java.util.concurrent.Future<T> f) throws Throwable {
        try { return f.get(30, TimeUnit.SECONDS); }
        catch (ExecutionException e) { throw e.getCause(); }
    }

    /** Waits until the stand-in has been asked {@code request}. */
    private void asked(String request) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!requests.contains(request)) {
            assertTrue(System.nanoTime() < deadline, "never asked " + request + ": " + requests);
            Thread.sleep(2);
        }
    }

    /**
     * The job is posted with what was asked, polled, its progress heard as it changes (its place in the line, its load,
     * its steps, its encoding), and its mp4 fetched once it is completed: the clip as the job says it is.
     */
    @Test void aClipIsPolledUntilDoneAndFetched() throws Throwable {
        poll("\"status\":\"queued\",\"queue_position\":1");
        poll("\"status\":\"in_progress\",\"phase\":\"loading\",\"progress\":0,\"step\":0,\"steps\":0,\"stage\":1");
        poll("\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":25,\"step\":1,\"steps\":2,\"stage\":1");
        poll("\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":25,\"step\":1,\"steps\":2,\"stage\":1");
        poll("\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":25,\"step\":1,\"steps\":2,\"stage\":1,"
                + "\"remaining_seconds\":42.5");
        poll("\"status\":\"in_progress\",\"phase\":\"encoding\",\"progress\":99,\"step\":2,\"steps\":2,\"stage\":2,"
                + "\"remaining_seconds\":\"soon\"");
        poll("\"status\":\"completed\",\"progress\":100");
        List<VideoProgress> heard = new CopyOnWriteArrayList<>();
        byte[] first = FornaxTest.png(672, 448), last = FornaxTest.png(640, 448);
        Video clip = unwrap(model.videoAsync(VideoRequest.of("a kiln").withFrames(9).withSeed(7)
                .withImage(Image.of(first)).withEndImage(Image.of(last)), heard::add));

        assertEquals(List.of(1344, 896, 9, 24, 7L, true), List.of(clip.width(), clip.height(), clip.frames(), clip.fps(),
                clip.seed(), clip.audio()));
        assertEquals(0.375, clip.seconds());
        assertArrayEquals(mp4(), clip.mp4());
        assertEquals(List.of(
                new VideoProgress(VideoProgress.Phase.QUEUED, 2, 0, 0, 1, 2, 0),
                new VideoProgress(VideoProgress.Phase.QUEUED, 1, 0, 0, 1, 2, 0),
                new VideoProgress(VideoProgress.Phase.LOADING, 0, 0, 0, 1, 2, 0),
                new VideoProgress(VideoProgress.Phase.GENERATING, 0, 1, 2, 1, 2, 0.25),
                new VideoProgress(VideoProgress.Phase.GENERATING, 0, 1, 2, 1, 2, 0.25, java.time.Duration.ofMillis(42_500)),
                new VideoProgress(VideoProgress.Phase.ENCODING, 0, 2, 2, 2, 2, 1)), heard,
                "each change once, the time left among them; one that isn't a number of seconds is none");

        Map<String, Object> body = Json.map(Json.parse(posted));
        assertEquals(MODEL, body.get("model"));
        assertEquals("a kiln", body.get("prompt"));
        assertEquals("672x448", body.get("size"));
        assertEquals(List.of(9L, 24L, 7L, true), List.of(body.get("frames"), body.get("fps"), body.get("seed"), body.get("audio")));
        assertArrayEquals(first, Base64.getDecoder().decode((String) body.get("input_reference")));
        assertArrayEquals(last, Base64.getDecoder().decode((String) body.get("end_image")));
        assertFalse(body.containsKey("steps"), "the set's own");
        asked("DELETE " + JOB);
        assertTrue(requests.indexOf("GET " + JOB + "/content") < requests.indexOf("DELETE " + JOB),
                "deleted once its clip is fetched, freeing the server's slot and storage: " + requests);
    }

    /**
     * A job loading its set says what the load unloaded to make room and about how long it takes (#733): read into the
     * LOADING progress's report, a report that doesn't read (no model) passed over as none, and gone once it generates.
     */
    @Test void aLoadingJobsReportIsRead() throws Throwable {
        String loading = "\"status\":\"in_progress\",\"phase\":\"loading\",\"progress\":0,\"step\":0,\"steps\":0,"
                + "\"stage\":1";
        poll(loading + ",\"loading\":null");
        poll(loading + ",\"loading\":{\"model\":\"" + MODEL + "\",\"expected_seconds\":21.5,\"unloaded\":["
                + "{\"id\":\"qwen3-8b\",\"bytes\":9000000000,\"reload_seconds\":6.25,\"expected\":null},"
                + "{\"bytes\":1},{\"id\":\"bge-m3\",\"bytes\":\"many\",\"expected\":{\"reason\":\"its chat\"}}]}");
        poll(loading + ",\"loading\":{\"expected_seconds\":3}");
        poll("\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":25,\"step\":1,\"steps\":2,"
                + "\"stage\":1,\"loading\":null");
        poll("\"status\":\"completed\",\"progress\":100");
        List<VideoProgress> heard = new CopyOnWriteArrayList<>();
        unwrap(model.videoAsync(VideoRequest.of("a kiln").withFrames(9).withSeed(7), heard::add));

        var report = new LoadReport(MODEL, List.of(
                new LoadReport.Unloaded("qwen3-8b", 9_000_000_000L, Duration.ofMillis(6250)),
                new LoadReport.Unloaded("bge-m3", 0, null, new LoadReport.Expected("its chat"))), Duration.ofMillis(21_500));
        assertEquals(List.of(
                new VideoProgress(VideoProgress.Phase.QUEUED, 2, 0, 0, 1, 2, 0),
                new VideoProgress(VideoProgress.Phase.LOADING, 0, 0, 0, 1, 2, 0),
                new VideoProgress(VideoProgress.Phase.LOADING, 0, 0, 0, 1, 2, 0, null, report),
                new VideoProgress(VideoProgress.Phase.LOADING, 0, 0, 0, 1, 2, 0),
                new VideoProgress(VideoProgress.Phase.GENERATING, 0, 1, 2, 1, 2, 0.25)), heard);
    }

    /**
     * Closing the client deletes the jobs it still follows, before its HTTP client goes: a clip no one will fetch isn't
     * left being made on the server. Only those: a job done and fetched was let go of already.
     */
    @Test void closingDeletesTheJobsStillFollowed() throws Exception {
        poll("\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":25,\"step\":1,\"steps\":2,\"stage\":1");
        var clip = model.videoAsync(VideoRequest.of("a kiln"), p -> {});
        asked("GET " + JOB);
        assertFalse(requests.contains("DELETE " + JOB));
        remote.close();
        assertTrue(requests.contains("DELETE " + JOB), "deleted before close returned: " + requests);
        assertThrows(Exception.class, () -> unwrap(clip), "cut off");
    }

    /** A server that doesn't answer the close's deletes holds the close up only briefly. */
    @Test void closingIsBoundedWhenTheServerDoesntAnswer() throws Exception {
        deleteHeld = new java.util.concurrent.CountDownLatch(1);
        try {
            poll("\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":25,\"step\":1,\"steps\":2,\"stage\":1");
            model.videoAsync(VideoRequest.of("a kiln"), p -> {});
            asked("GET " + JOB);
            long t0 = System.nanoTime();
            remote.close();
            long took = System.nanoTime() - t0;
            assertTrue(requests.contains("DELETE " + JOB), "asked: " + requests);
            assertTrue(took < RemoteServer.VIDEO_DELETE_TIMEOUT.plusSeconds(3).toNanos(), "closed in " + took / 1_000_000 + " ms");
        } finally { deleteHeld.countDown(); }
    }

    /** {@code video}, waited for, is the same clip. */
    @Test void aClipWaitedForIsTheSame() {
        poll("\"status\":\"completed\",\"progress\":100");
        Video clip = model.video(VideoRequest.of("a kiln").withFrames(9));
        assertArrayEquals(mp4(), clip.mp4());
    }

    /** Cancelling the future deletes the job, which stops the server's work. */
    @Test void cancellingAClipDeletesItsJob() throws Exception {
        poll("\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":25,\"step\":1,\"steps\":2,\"stage\":1");
        var clip = model.videoAsync(VideoRequest.of("a kiln"), p -> {});
        asked("GET " + JOB);
        assertTrue(clip.cancel(true));
        asked("DELETE " + JOB);
        assertThrows(CancellationException.class, clip::join);
    }

    /** A {@code progress} that throws fails the clip with it, and deletes the job: no one waits for it. */
    @Test void aProgressThatThrowsDeletesTheJob() throws Exception {
        var clip = model.videoAsync(VideoRequest.of("a kiln"), p -> { throw new IllegalStateException("enough"); });
        var e = assertThrows(ExecutionException.class, () -> clip.get(30, TimeUnit.SECONDS));
        assertEquals("enough", e.getCause().getMessage());
        asked("DELETE " + JOB);
    }

    /** A poll the server fails fails the clip, and deletes the job: no one follows it any more. */
    @Test void aPollThatFailsDeletesTheJob() throws Exception {
        polls.add(new String[] {"500", "{\"error\":{\"message\":\"it broke\",\"code\":\"server_error\"}}", null});
        var clip = model.videoAsync(VideoRequest.of("a kiln"), p -> {});
        assertThrows(ServerFailedException.class, () -> unwrap(clip));
        asked("DELETE " + JOB);
    }

    /** {@code video} interrupted while it waits deletes the job, as a cancel does, and keeps the interrupt. */
    @Test void anInterruptedClipDeletesItsJob() throws Exception {
        poll("\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":25,\"step\":1,\"steps\":2,\"stage\":1");
        var thrown = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        Thread waiter = Thread.ofVirtual().start(() -> {
            try { model.video(VideoRequest.of("a kiln")); }
            catch (Throwable t) { thrown.set(t); }
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        asked("GET " + JOB);
        waiter.interrupt();
        waiter.join(30_000);
        assertInstanceOf(CancellationException.class, thrown.get());
        assertTrue(interrupted.get(), "the interrupt kept");
        asked("DELETE " + JOB);
    }

    /**
     * The server's refusals of the POST are thrown before any future is made, each as what it stands for: a set not
     * loaded where models load only when told to, a full line or full storage (with how long to wait), a bad request.
     */
    @Test void aRefusedPostIsTheExceptionItStandsFor() {
        post = new String[] {"409", "{\"error\":{\"message\":\"ltx-2.5-distilled isn't loaded\",\"code\":\"model_not_loaded\"}}", null};
        assertThrows(NotLoadedException.class, () -> model.videoAsync(VideoRequest.of("a kiln"), p -> {}));
        post = new String[] {"429", "{\"error\":{\"message\":\"4 videos are waiting\",\"code\":\"video_queue_full\"}}", "60"};
        var busy = assertThrows(ServerBusyException.class, () -> model.video(VideoRequest.of("a kiln")));
        assertEquals(429, busy.status());
        assertEquals("video_queue_full", busy.code());
        assertEquals(Duration.ofSeconds(60), busy.retryAfter());
        assertInstanceOf(ServerFailedException.class, busy, "as code catching that still does");
        post = new String[] {"429", "{\"error\":{\"message\":\"full\",\"code\":\"video_storage_full\"}}", "Wed, 21 Oct 2026 07:28:00 GMT"};
        assertNull(assertThrows(ServerBusyException.class, () -> model.video(VideoRequest.of("a kiln"))).retryAfter(),
                "a date isn't read");
        post = new String[] {"400", "{\"error\":{\"message\":\"ffmpeg isn't installed\",\"code\":\"ffmpeg_not_found\",\"param\":\"model\"}}", null};
        assertThrows(IllegalArgumentException.class, () -> model.video(VideoRequest.of("a kiln")));
        assertThrows(IllegalArgumentException.class, () -> model.video(VideoRequest.of("a kiln").withFrames(10)),
                "checked here first");
        assertEquals(4, requests.size(), "the bad frames never sent: " + requests);
    }

    /** A failed job's error is thrown as the route's own would be, and the job is left to the server. */
    @Test void aFailedJobIsTheExceptionItsErrorStandsFor() throws Throwable {
        for (var c : List.<Map.Entry<String, Class<? extends Throwable>>>of(
                Map.entry("model_failed", ModelFailedException.class),
                Map.entry("model_not_loaded", NotLoadedException.class),
                Map.entry("insufficient_memory", NoRoomException.class),
                Map.entry("invalid_request", ServerInvalidRequestException.class),
                Map.entry("server_error", ServerFailedException.class))) {
            polls.clear();
            poll("\"status\":\"failed\",\"error\":{\"code\":\"" + c.getKey() + "\",\"message\":\"it went wrong\"}");
            var e = assertThrows(c.getValue(), () -> unwrap(model.videoAsync(VideoRequest.of("a kiln"), p -> {})), c.getKey());
            if (!(e instanceof ServerFailedException)) assertEquals("it went wrong", e.getMessage());
            if (e instanceof ServerInvalidRequestException i) {
                assertEquals(ServerFailedException.IN_STREAM, i.status());
                assertEquals("invalid_request", i.code());
                assertEquals(remote.base().toString(), i.server());
                assertEquals("it went wrong", i.serverMessage());
            }
        }
        polls.clear();
        poll("\"status\":\"failed\",\"error\":{\"code\":\"invalid_request\"}");
        var none = assertThrows(ServerInvalidRequestException.class, () -> unwrap(model.videoAsync(VideoRequest.of("a kiln"), p -> {})));
        assertEquals("the clip failed on " + remote.base(), none.getMessage(), "no words: the message it had before");
        assertNull(none.serverMessage());
        assertFalse(requests.contains("DELETE " + JOB));
    }

    /** A job gone from the server while it is followed (deleted by another client, say) is a cancellation. */
    @Test void aJobGoneFromTheServerIsCancelled() {
        polls.add(new String[] {"404", "{\"error\":{\"message\":\"no video here\",\"code\":\"video_not_found\"}}", null});
        var clip = model.videoAsync(VideoRequest.of("a kiln"), p -> {});
        assertThrows(CancellationException.class, () -> unwrap(clip));
        assertFalse(requests.contains("DELETE " + JOB));
    }

    /**
     * A clip that says it is larger than this client takes is refused before it is read; one that isn't an mp4, too. Its
     * job is deleted, as one fetched is.
     */
    @Test void aClipTooLargeOrNotAnMp4IsTheServersFault() throws Exception {
        poll("\"status\":\"completed\",\"progress\":100");
        contentLength = RemoteServer.MAX_VIDEO_BYTES + 1;
        var e = assertThrows(UnexpectedReplyException.class, () -> unwrap(model.videoAsync(VideoRequest.of("a kiln"), p -> {})));
        assertTrue(e.getMessage().contains("more than this client takes"), e.getMessage());
        asked("DELETE " + JOB);   // a clip this client can't take isn't left on the server its hour
        contentLength = -1;
        content = "<html>a proxy</html>".getBytes(StandardCharsets.UTF_8);
        assertThrows(UnexpectedReplyException.class, () -> unwrap(model.videoAsync(VideoRequest.of("a kiln"), p -> {})));
    }

    /** A job's reply past what a job takes is refused as the server's fault, not read whole. */
    @Test void aJobTooLargeIsTheServersFault() {
        String big = job("\"status\":\"queued\",\"queue_position\":1,\"padding\":\"" + "x".repeat(RemoteServer.MAX_VIDEO_JOB_BYTES) + "\"");
        polls.add(new String[] {"200", big, null, "chunked"});
        var e = assertThrows(UnexpectedReplyException.class, () -> unwrap(model.videoAsync(VideoRequest.of("a kiln"), p -> {})));
        assertTrue(e.getMessage().contains("more than this client takes"), e.getMessage());
    }
}
