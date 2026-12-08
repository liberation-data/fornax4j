package org.liberationdata.fornax.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link Fornax#download} against a stand-in Fornax4j Server: the POST, the listing asked after until the download is
 * done or failed, its progress heard, and a cancel as the DELETE. Each GET of the model answers with the next reply a
 * test queued, the last one again once they run out.
 */
class DownloadModelsTest {
    static final String ID = "org/name:TAG", PATH = "/v1/models/org/name:TAG";

    HttpServer server;
    final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
    URI url;
    final List<String> requests = new CopyOnWriteArrayList<>();
    final Map<String, String[]> replies = new ConcurrentHashMap<>();
    final ConcurrentLinkedQueue<String[]> polls = new ConcurrentLinkedQueue<>();
    volatile String[] lastPoll;
    /**
     * When set, the DELETE stops the download (its GET then lists it not loaded) and answers only a while after the
     * next GET, or once none has come for two seconds.
     */
    volatile CountDownLatch polledDuringDelete;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(handlers);   // a slow DELETE doesn't hold up the GETs
        server.start();
        url = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach void stop() {
        server.stop(0);
        handlers.shutdownNow();
    }

    private void handle(HttpExchange ex) throws IOException {
        ex.getRequestBody().readAllBytes();
        String request = ex.getRequestMethod() + " " + ex.getRequestURI().getPath();
        requests.add(request + " " + ex.getRequestHeaders().getFirst("Authorization"));
        String[] reply;
        CountDownLatch deleting = polledDuringDelete;
        if (request.equals("GET " + PATH)) {
            String[] next = polls.poll();
            if (next != null) lastPoll = next;
            reply = lastPoll;
            if (deleting != null && reply != null && reply[1].contains("not_loaded")) deleting.countDown();
        } else {
            reply = replies.get(request);
            if (deleting != null && request.equals("DELETE " + PATH + "/download")) {
                polls.clear();
                lastPoll = new String[] {"200", model("{\"status\":\"not_loaded\"}")};   // stopped, but still listed
                // after a poll, its answer read before this one
                try { if (deleting.await(2, TimeUnit.SECONDS)) Thread.sleep(300); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
        if (reply == null) reply = new String[] {"404", "{\"error\":{\"message\":\"no such endpoint\",\"code\":\"not_found\"}}"};
        byte[] b = reply[1].getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(Integer.parseInt(reply[0]), b.length);
        try (var out = ex.getResponseBody()) { out.write(b); }
    }

    private void reply(String request, int status, String body) { replies.put(request, new String[] {"" + status, body}); }

    private void poll(String body) { polls.add(new String[] {"200", body}); }

    static String model(String state) {
        return "{\"id\":\"" + ID + "\",\"object\":\"model\",\"loaded\":false,\"state\":" + state
                + ",\"resident_bytes\":0,\"pinned\":false,\"capabilities\":[\"chat\"]}";
    }

    static String downloading(long done, long total) {
        return model("{\"status\":\"downloading\",\"progress\":0.5,\"downloaded_bytes\":" + done + ",\"total_bytes\":" + total + "}");
    }

    private Fornax remote() { return Fornax.open(FornaxConfig.builder().server(url, "k1").build()); }

    @Test void aDownloadIsFollowedUntilItIsOnDisk() throws Exception {
        reply("POST " + PATH + "/download", 202, downloading(0, 100));
        poll(downloading(50, 100));
        poll(model("{\"status\":\"not_loaded\"}"));
        List<DownloadProgress> heard = new CopyOnWriteArrayList<>();
        try (Fornax f = remote()) {
            Download d = f.download(ID, heard::add);
            assertEquals(ID, d.id());
            ModelInfo m = d.result().get(30, TimeUnit.SECONDS);
            assertEquals(ModelInfo.State.NOT_LOADED, m.state());
            assertEquals(List.of(new DownloadProgress(ID, 0, 100), new DownloadProgress(ID, 50, 100)), heard);
            assertEquals(0.5, heard.getLast().fraction());
        }
        assertEquals("POST /v1/models/org/name:TAG/download Bearer k1", requests.getFirst(), "the id encoded whole, with the key");
    }

    @Test void aModelOnDiskIsDoneAtOnce() throws Exception {
        reply("POST " + PATH + "/download", 200, model("{\"status\":\"loaded\"}"));
        try (Fornax f = remote()) {
            Download d = f.download(ID);
            assertTrue(d.result().isDone());
            assertEquals(ModelInfo.State.LOADED, d.result().get().state());
            d.cancel();   // nothing to cancel
        }
        assertEquals(1, requests.size(), "nothing followed, nothing cancelled");
    }

    @Test void aFailedDownloadFailsAsItsErrorSays() throws Exception {
        reply("POST " + PATH + "/download", 202, downloading(0, 100));
        poll(model("{\"status\":\"not_loaded\",\"error\":{\"code\":\"insufficient_disk\",\"message\":\"the disk filled\"}}"));
        try (Fornax f = remote()) {
            var e = assertThrows(ExecutionException.class, () -> f.download(ID).result().get(30, TimeUnit.SECONDS));
            var full = assertInstanceOf(NoDiskSpaceException.class, e.getCause());
            assertEquals("the disk filled", full.getMessage());
            assertEquals(ID, full.model());
        }
        polls.clear();
        lastPoll = null;
        poll(model("{\"status\":\"not_loaded\",\"error\":{\"code\":\"checksum_mismatch\",\"message\":\"bad bytes\"}}"));
        try (Fornax f = remote()) {
            var e = assertThrows(ExecutionException.class, () -> f.download(ID).result().get(30, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, e.getCause());
            assertTrue(e.getCause().getMessage().contains("checksum_mismatch"), e.getCause().getMessage());
        }
        polls.clear();
        lastPoll = null;
        poll(model("{\"status\":\"not_loaded\",\"error\":{\"code\":\"hub_access_denied\",\"message\":\"gated\"}}"));
        try (Fornax f = remote()) {
            var e = assertThrows(ExecutionException.class, () -> f.download(ID).result().get(30, TimeUnit.SECONDS));
            var denied = assertInstanceOf(HubAccessDeniedException.class, e.getCause());
            assertEquals("gated", denied.getMessage());
            assertEquals(ID, denied.model());
        }
    }

    /** A key refused while the download is followed (one revoked) fails its result with the refusal, not tried again. */
    @Test void aKeyRefusedWhileFollowedFailsTheResult() throws Exception {
        reply("POST " + PATH + "/download", 202, downloading(0, 100));
        polls.add(new String[] {"401", "{\"error\":{\"message\":\"no such key\",\"code\":\"invalid_api_key\"}}"});
        try (Fornax f = remote()) {
            var e = assertThrows(ExecutionException.class, () -> f.download(ID).result().get(30, TimeUnit.SECONDS));
            var refused = assertInstanceOf(ServerRefusedException.class, e.getCause());
            assertEquals(401, refused.status());
            assertFalse(refused.getMessage().contains("no such key"), refused.getMessage());
        }
        assertEquals(1, requests.stream().filter(r -> r.startsWith("GET ")).count(), "one poll, not tried again");
    }

    /**
     * The server failing, answering with something that isn't a model, or lost while the download is followed fails
     * its result with fornax-api's type for each: {@link ServerFailedException}, {@link UnexpectedReplyException},
     * {@link ServerUnreachableException}.
     */
    @Test void aServerThatFailsWhileFollowedFailsTheResultByType() throws Exception {
        reply("POST " + PATH + "/download", 202, downloading(0, 100));
        polls.add(new String[] {"500", "{\"error\":{\"message\":\"the disk is on fire\",\"code\":\"disk_fire\"}}"});
        try (Fornax f = remote()) {
            var e = assertThrows(ExecutionException.class, () -> f.download(ID).result().get(30, TimeUnit.SECONDS));
            var failed = assertInstanceOf(ServerFailedException.class, e.getCause());
            assertEquals(url + "/v1", failed.server());
            assertEquals(500, failed.status());
            assertEquals("disk_fire", failed.code());
            assertEquals("the disk is on fire", failed.serverMessage());
            assertEquals(url + "/v1: the disk is on fire", failed.getMessage());
        }
        polls.clear();
        lastPoll = null;
        poll("{\"status\":\"ok\"}");
        try (Fornax f = remote()) {
            var e = assertThrows(ExecutionException.class, () -> f.download(ID).result().get(30, TimeUnit.SECONDS));
            var odd = assertInstanceOf(UnexpectedReplyException.class, e.getCause());
            assertEquals(url + "/v1", odd.server());
            assertEquals(url + "/v1 answered with something that isn't a model", odd.getMessage());
        }
        polls.clear();
        lastPoll = null;
        poll(downloading(10, 100));
        try (Fornax f = remote()) {
            Download d = f.download(ID);
            server.stop(0);
            var e = assertThrows(ExecutionException.class, () -> d.result().get(30, TimeUnit.SECONDS));
            var lost = assertInstanceOf(ServerUnreachableException.class, e.getCause());
            assertEquals(url + "/v1", lost.server());
            assertTrue(lost.getMessage().contains(url + "/v1"), lost.getMessage());   // can't connect, or lost: as it went
            assertInstanceOf(IOException.class, lost.getCause());
        }
    }

    /** A proxy's answer for a server it couldn't reach for a moment: no JSON error of the server's own. */
    private static String[] gateway(int status) { return new String[] {"" + status, "<html>" + status + " from the proxy</html>"}; }

    private long polled() { return requests.stream().filter(r -> r.startsWith("GET " + PATH + " ")).count(); }

    /** A poll that fails as a passing fault (a proxy's 502, 503 or 504) is asked again; the download goes on (#466). */
    @Test void aPassingFaultWhileFollowedIsAskedAgain() throws Exception {
        reply("POST " + PATH + "/download", 202, downloading(0, 100));
        polls.add(gateway(502));
        poll(downloading(40, 100));
        polls.add(gateway(503));
        polls.add(gateway(504));
        poll(model("{\"status\":\"not_loaded\"}"));
        List<DownloadProgress> heard = new CopyOnWriteArrayList<>();
        try (Fornax f = remote()) {
            ModelInfo m = f.download(ID, heard::add).result().get(30, TimeUnit.SECONDS);
            assertEquals(ModelInfo.State.NOT_LOADED, m.state());
            assertEquals(List.of(new DownloadProgress(ID, 0, 100), new DownloadProgress(ID, 40, 100)), heard);
        }
        assertEquals(5, polled(), "each failed poll asked again");
    }

    /** A passing fault that lasts fails the download after the retries, as the last poll failed (#466). */
    @Test void aFaultThatLastsFailsAfterTheRetries() throws Exception {
        reply("POST " + PATH + "/download", 202, downloading(0, 100));
        polls.add(gateway(503));   // and every poll after it
        long start = System.nanoTime();
        try (Fornax f = remote()) {
            var e = assertThrows(ExecutionException.class, () -> f.download(ID).result().get(30, TimeUnit.SECONDS));
            var failed = assertInstanceOf(ServerFailedException.class, e.getCause());
            assertEquals(503, failed.status());
        }
        assertEquals(1 + RemoteServer.DOWNLOAD_POLL_RETRIES, polled());
        // 0.5 s, then 1, 2, 4 and 8 between the polls
        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(15_000), "waited longer each time");
    }

    /** A cancel while a failed poll waits to be asked again stops the download at once, as at any other time. */
    @Test void aCancelWhileRetryingStopsAtOnce() throws Exception {
        reply("POST " + PATH + "/download", 202, downloading(0, 100));
        reply("DELETE " + PATH + "/download", 200, model("{\"status\":\"not_loaded\"}"));
        polls.add(gateway(503));
        try (Fornax f = remote()) {
            Download d = f.download(ID);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (polled() < 2 && System.nanoTime() < deadline) Thread.sleep(20);
            assertEquals(2, polled(), "retrying");
            d.cancel();
            assertThrows(java.util.concurrent.CancellationException.class, () -> d.result().get(1, TimeUnit.SECONDS));
            Thread.sleep(2_500);   // past the next retry's wait: the follower asks no more
            assertEquals(2, polled());
        }
    }

    /** Closing the Fornax while a failed poll waits to be asked again fails the download as closed, promptly. */
    @Test void aCloseWhileRetryingFailsAtOnce() throws Exception {
        reply("POST " + PATH + "/download", 202, downloading(0, 100));
        polls.add(gateway(503));
        Fornax f = remote();
        Download d = f.download(ID);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (polled() < 3 && System.nanoTime() < deadline) Thread.sleep(20);
        assertEquals(3, polled(), "retrying, a 2 s wait ahead");
        f.close();
        var e = assertThrows(ExecutionException.class, () -> d.result().get(1, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, e.getCause());
    }

    /** What passes: the server not reached, and a gateway's 502, 503 or 504 without the server's own error; nothing else. */
    @Test void onlyALostServerOrAGatewaysAnswerIsAPassingFault() {
        assertTrue(RemoteServer.passing(new ServerUnreachableException("s", new IOException("reset"))));
        for (int status : new int[] {502, 503, 504}) assertTrue(RemoteServer.passing(new ServerFailedException("s", status, null, null)));
        assertFalse(RemoteServer.passing(new ServerFailedException("s", 503, "overloaded", "busy")), "the server's own answer");
        assertFalse(RemoteServer.passing(new ServerFailedException("s", 500, null, null)));
        assertFalse(RemoteServer.passing(new UnexpectedReplyException("s", "odd")));
        assertFalse(RemoteServer.passing(new IllegalStateException("this Fornax is closed")));
    }

    @Test void refusalsAreTheApisExceptions() {
        reply("POST " + PATH + "/download", 409, "{\"error\":{\"message\":\"needs 9 GB more\",\"code\":\"insufficient_disk\",\"param\":\"model\"}}");
        try (Fornax f = remote()) {
            assertEquals("needs 9 GB more", assertThrows(NoDiskSpaceException.class, () -> f.download(ID)).getMessage());
            reply("POST " + PATH + "/download", 404, "{\"error\":{\"message\":\"no such model\",\"code\":\"model_not_found\",\"param\":\"model\"}}");
            assertThrows(UnknownModelException.class, () -> f.download(ID));
            reply("POST " + PATH + "/download", 404, "{\"error\":{\"message\":\"this server doesn't download models\",\"code\":\"download_route_off\"}}");
            var off = assertThrows(ServerFailedException.class, () -> f.download(ID));
            assertEquals(url + "/v1: this server doesn't download models", off.getMessage());
            assertEquals(url + "/v1", off.server());
            assertEquals(404, off.status());
            assertEquals("download_route_off", off.code());
            assertEquals("this server doesn't download models", off.serverMessage());
            reply("POST " + PATH + "/download", 502, "{\"error\":{\"message\":\"access denied (HTTP 401)\",\"code\":\"hub_access_denied\"}}");
            var denied = assertThrows(HubAccessDeniedException.class, () -> f.download(ID));
            assertTrue(denied.getMessage().contains("access denied (HTTP 401)"), denied.getMessage());
            // the server refusing the key is the server's refusal, whatever code it gives, and another Hub failure isn't
            // a refusal of access
            for (int status : new int[] {401, 403}) for (String code : new String[] {"invalid_api_key", "hub_access_denied"}) {
                reply("POST " + PATH + "/download", status, "{\"error\":{\"message\":\"no\",\"code\":\"" + code + "\"}}");
                var refused = assertThrows(ServerRefusedException.class, () -> f.download(ID), status + " " + code);
                assertEquals(status, refused.status());
            }
            reply("POST " + PATH + "/download", 502, "{\"error\":{\"message\":\"slow down\",\"code\":\"hub_rate_limited\"}}");
            var limited = assertThrows(ServerFailedException.class, () -> f.download(ID), "not a refusal of access");
            assertEquals(502, limited.status());
            assertEquals("hub_rate_limited", limited.code());
            assertEquals("slow down", limited.serverMessage());
        }
    }

    @Test void cancellingIsTheDelete() throws Exception {
        reply("POST " + PATH + "/download", 202, downloading(0, 100));
        reply("DELETE " + PATH + "/download", 200, model("{\"status\":\"not_loaded\"}"));
        poll(downloading(10, 100));
        try (Fornax f = remote()) {
            Download d = f.download(ID);
            d.cancel();
            assertThrows(CancellationException.class, () -> d.result().get(30, TimeUnit.SECONDS));
        }
        assertTrue(requests.contains("DELETE /v1/models/org/name:TAG/download Bearer k1"), requests.toString());
    }

    /**
     * A model the server still lists once its download is stopped (one it was started with, or downloaded before):
     * a poll that lands between the server stopping it and the DELETE's answer sees it not loaded, which isn't its
     * download done.
     */
    @Test void aCancelIsNotTakenForDoneByAPollWhileTheDeleteIsAnswered() throws Exception {
        reply("POST " + PATH + "/download", 202, downloading(0, 100));
        reply("DELETE " + PATH + "/download", 200, model("{\"status\":\"not_loaded\"}"));
        poll(downloading(10, 100));
        polledDuringDelete = new CountDownLatch(1);
        try (Fornax f = remote()) {
            Download d = f.download(ID);
            d.cancel();
            assertThrows(CancellationException.class, () -> d.result().get(30, TimeUnit.SECONDS));
        }
    }

    @Test void aDownloadThatFailedBeforeTheServerAnsweredFailsAtOnce() {
        reply("POST " + PATH + "/download", 202,
                model("{\"status\":\"not_loaded\",\"error\":{\"code\":\"checksum_mismatch\",\"message\":\"bad bytes\"}}"));
        try (Fornax f = remote()) {
            Download d = f.download(ID);
            var e = assertThrows(ExecutionException.class, () -> d.result().get(30, TimeUnit.SECONDS));
            assertTrue(e.getCause().getMessage().contains("checksum_mismatch"), e.getCause().getMessage());
            d.cancel();   // nothing to cancel
        }
        assertEquals(1, requests.size(), "nothing followed, nothing cancelled");
    }

    @Test void aDownloadThatVanishesFromTheListingWasCancelledElsewhere() throws Exception {
        reply("POST " + PATH + "/download", 202, downloading(0, 100));
        polls.add(new String[] {"404", "{\"error\":{\"message\":\"no model\",\"code\":\"model_not_found\",\"param\":\"model\"}}"});
        try (Fornax f = remote()) {
            assertThrows(CancellationException.class, () -> f.download(ID).result().get(30, TimeUnit.SECONDS));
        }
    }

    /**
     * A listener that throws is told no more, and the download goes on to its own result, as in-process: neither
     * Fornax.download (which would leave the server's download with nothing to cancel it) nor the result fails for it.
     */
    @Test void aListenerThatThrowsIsToldNoMore() throws Exception {
        reply("POST " + PATH + "/download", 202, downloading(0, 100));
        poll(downloading(50, 100));
        poll(model("{\"status\":\"not_loaded\"}"));
        List<DownloadProgress> heard = new CopyOnWriteArrayList<>();
        try (Fornax f = remote()) {
            Download d = f.download(ID, p -> {
                heard.add(p);
                throw new IllegalStateException("the listener's own fault");
            });
            assertEquals(ModelInfo.State.NOT_LOADED, d.result().get(30, TimeUnit.SECONDS).state());
            assertEquals(List.of(new DownloadProgress(ID, 0, 100)), heard);
        }
    }

    /**
     * In-process, a provider that downloads nothing (LocalProvider.download's default) leaves the name unknown; a model
     * the config puts on a server is downloaded there, whatever runs here.
     */
    @Test void inProcessADownloadGoesToAProviderThatDownloadsIt() throws Exception {
        try (Fornax f = Fornax.open(FornaxConfig.local())) {
            var e = assertThrows(UnknownModelException.class, () -> f.download("echo"));
            assertEquals("no model echo here (models() lists them)", e.getMessage());
        }
        reply("POST /v1/models/echo/download", 200, "{\"id\":\"echo\",\"state\":{\"status\":\"not_loaded\"},\"capabilities\":[\"chat\"]}");
        try (Fornax f = Fornax.open(FornaxConfig.builder().model("echo", url, "k1").build())) {
            assertEquals("echo", f.download("echo").result().get().id());
        }
        assertEquals(List.of("POST /v1/models/echo/download Bearer k1"), requests);
    }

    @Test void theListingSaysDownloading() {
        reply("GET /v1/models", 200, "{\"object\":\"list\",\"data\":[" + downloading(1, 2) + "]}");
        try (Fornax f = remote()) {
            assertEquals(ModelInfo.State.DOWNLOADING, f.models().getFirst().state());
        }
    }

    /**
     * A download that failed, whoever started it, is listed not loaded with why ({@code state.error}), which says what a
     * follower of it would have failed with; a model whose download didn't fail has none (#489).
     */
    @Test void theListingSaysWhyADownloadFailed() {
        String failed = model("{\"status\":\"not_loaded\",\"error\":{\"code\":\"hub_access_denied\","
                + "\"message\":\"access denied to org/name\"}}");
        reply("GET /v1/models", 200, "{\"object\":\"list\",\"data\":[" + failed + ","
                + model("{\"status\":\"not_loaded\"}").replace(ID, "org/other:TAG") + "]}");
        try (Fornax f = remote()) {
            List<ModelInfo> listed = f.models();
            ModelInfo m = listed.getFirst();
            assertEquals(ModelInfo.State.NOT_LOADED, m.state());
            assertEquals(new ModelInfo.DownloadError("hub_access_denied", "access denied to org/name"), m.downloadError());
            var e = assertInstanceOf(HubAccessDeniedException.class, m.downloadError().failure(m.id()));
            assertEquals(ID, e.model());
            assertNull(listed.get(1).downloadError(), "its download didn't fail");
        }
    }

    /** An error a server gives without a code or message is still one: download_failed, saying the download failed. */
    @Test void anErrorWithoutItsCodeIsADownloadThatFailed() {
        reply("GET /v1/models", 200, "{\"object\":\"list\",\"data\":[" + model("{\"status\":\"not_loaded\",\"error\":{}}") + "]}");
        try (Fornax f = remote()) {
            ModelInfo.DownloadError error = f.models().getFirst().downloadError();
            assertEquals(new ModelInfo.DownloadError("download_failed", ID + "'s download failed"), error);
            assertInstanceOf(IllegalStateException.class, error.failure(ID));
        }
    }

    @Test void progressOfAnUnknownSizeIsNaN() {
        assertTrue(Double.isNaN(new DownloadProgress(ID, 5, -1).fraction()));
        assertEquals(1.0, new DownloadProgress(ID, 0, 0).fraction());
        assertEquals(1.0, new DownloadProgress(ID, 12, 10).fraction());
    }
}
