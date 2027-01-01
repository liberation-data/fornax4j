package org.fornax4j.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Get models with a Fornax4j Server (fornax-studio#83): the routes download to the server's disk through its download
 * route, with its progress and cancel, its refusals naming it, and nothing downloaded here; and a server that doesn't
 * download on request turns Get models off.
 */
class ServerDownloadsTest {
    @TempDir Path dir;
    private StubFornaxServer remote;
    private Studio studio;
    private StudioServer server;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach void start() throws Exception {
        remote = new StubFornaxServer();
        studio = new Studio(new Catalog(dir.resolve("hub")), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"));
        server = new StudioServer(studio, 0, null, Pulls.standard(studio.catalog()), null, new Placement(remote.url(), null, true, true));
        server.start(() -> null);
    }

    /** The backend again, with {@code placement} in place of the stub's. */
    private void serve(Placement placement) throws Exception {
        server.stop();
        server = new StudioServer(studio, 0, null, Pulls.standard(studio.catalog()), null, placement);
        server.start(() -> null);
    }

    @AfterEach void stop() {
        server.stop();
        studio.close();
        remote.close();
    }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(Duration.ofSeconds(20));
        b = body == null ? b.method(method, HttpRequest.BodyPublishers.noBody()) : b.method(method, HttpRequest.BodyPublishers.ofString(body));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<String> pullAsync(String id) {
        return CompletableFuture.supplyAsync(() -> {
            try { return call("POST", "/api/models/pull", Json.write(Json.obj("id", id))).body(); }
            catch (Exception e) { throw new IllegalStateException(e); }
        });
    }

    private static List<Map<String, Object>> events(String stream, String name) {
        List<Map<String, Object>> found = new ArrayList<>();
        for (String block : stream.split("\n\n"))
            if (block.startsWith("event: " + name + "\n")) found.add(Json.object(block.substring(block.indexOf("data: ") + 6)));
        return found;
    }

    private static Map<String, Object> event(String stream, String name) {
        var all = events(stream, name);
        assertFalse(all.isEmpty(), "no " + name + " event in:\n" + stream);
        return all.getLast();
    }

    private static void await(BooleanSupplier done, String what) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > end) fail("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> catalogued(String id) throws Exception {
        var r = call("GET", "/api/catalogue", null);
        assertEquals(200, r.statusCode(), r.body());
        for (Object o : Json.list(Json.object(r.body()), "models")) {
            var m = (Map<String, Object>) o;
            if (id.equals(m.get("id"))) return m;
        }
        return null;
    }

    private Object pullFeature() throws Exception {
        return ((Map<?, ?>) Json.object(call("GET", "/api/placement", null).body()).get("features")).get("pull");
    }

    /** Get models is the server's when its health says it downloads; off, in its own words, when it says not or can't say. */
    @Test void getModelsGoesByWhetherTheServerDownloads() throws Exception {
        assertEquals("server", pullFeature());
        remote.health = "{\"status\": \"ok\", \"downloads\": false}";
        assertEquals("off", pullFeature());
        var r = call("POST", "/api/models/pull", "{\"id\": \"qwen3-4b\"}");
        assertEquals(409, r.statusCode());
        var refused = Json.object(r.body());
        assertEquals(Features.OFF_CODE, refused.get("code"));
        assertEquals("pull", refused.get("feature"));
        assertTrue(((String) refused.get("error")).startsWith(remote.url() + " doesn't download models on request"), r.body());
        remote.health = "{\"status\": \"ok\"}";   // a server from before the route
        assertEquals("off", pullFeature());
        remote.health = null;                     // nor one without health
        assertEquals("off", pullFeature());
        assertTrue(remote.downloads.isEmpty(), "nothing was asked to download");
    }

    /** Its health is asked with the server's key; a health that refuses the key can't say, so the download is tried. */
    @Test void healthIsAskedWithTheKey() throws Exception {
        remote.key = "fxk_health";
        remote.health = "{\"status\": \"ok\", \"downloads\": false}";
        serve(new Placement(remote.url(), "fxk_health", true, true));
        assertEquals("off", pullFeature());
        serve(new Placement(remote.url(), "fxk_wrong", true, true));
        assertEquals("server", pullFeature());
    }

    /** A health that can't be read can't say, so the download is tried; one that says something else than true is off. */
    @Test void aHealthThatCantBeReadIsTried() throws Exception {
        remote.health = "<html>a proxy's page</html>";
        assertEquals("server", pullFeature());
        remote.health = "{\"status\": \"ok\", \"downloads\": \"yes\"}";
        assertEquals("off", pullFeature());
    }

    /** A placement closed, as the backend stops, asks the server nothing more. */
    @Test void aClosedPlacementAsksNothing() {
        var p = new Placement(remote.url(), null, true, true);
        assertEquals(Boolean.TRUE, p.downloads());
        p.close();
        int asked = remote.requests.get();
        assertNull(p.downloads());
        assertEquals(asked, remote.requests.get());
    }

    /**
     * A server that can't be reached, or one set in Settings that can't be used, is the error of what asks it, naming
     * it; nothing downloads here instead.
     */
    @Test void anUnreachableOrUnusableServerIsTheError() throws Exception {
        String gone;
        try (var closed = new StubFornaxServer()) { gone = closed.url(); }
        serve(new Placement(gone, null, true, true));
        assertEquals("server", pullFeature(), "one that can't say is tried");
        var e = event(pullAsync("qwen3-4b").get(10, TimeUnit.SECONDS), "error");
        assertEquals("SERVER", e.get("reason"));
        assertTrue(((String) e.get("message")).contains("can't reach the server (" + gone + ")"), e.toString());
        assertEquals(502, call("GET", "/api/catalogue", null).statusCode());
        assertEquals(502, call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}").statusCode());

        serve(Placement.of(Map.of("FORNAX_SERVER", "http://gpu-box:8080/", Placement.MARKER, "settings",
                "FORNAX_API_KEY", "fxk_secret-key")::get));
        e = event(pullAsync("qwen3-4b").get(10, TimeUnit.SECONDS), "error");
        assertEquals("SERVER", e.get("reason"));
        assertTrue(((String) e.get("message")).endsWith(Placement.KEY_IN_CLEAR + "; nothing was downloaded (change the server in Settings)"),
                e.toString());
        var r = call("GET", "/api/catalogue", null);
        assertEquals(409, r.statusCode());
        assertEquals(Placement.SERVER_UNUSABLE, Json.object(r.body()).get("code"));
        assertFalse(r.body().contains("fxk_"), r.body());
        assertTrue(remote.downloads.isEmpty());
    }

    /** A second request for a model downloading here watches the first's download: one download on the server. */
    @Test void aSecondPullWatchesTheFirst() throws Exception {
        var first = pullAsync("qwen3-4b");
        await(() -> remote.downloads.contains("POST qwen3-4b"), "the download route");
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/models/pull"))
                .timeout(Duration.ofSeconds(20)).POST(HttpRequest.BodyPublishers.ofString("{\"id\": \"QWEN3-4B\"}")).build();
        var lines = client.send(req, HttpResponse.BodyHandlers.ofLines()).body().iterator();
        StringBuilder s = new StringBuilder();
        while (lines.hasNext() && !s.toString().contains("event: start\n")) s.append(lines.next()).append('\n');
        remote.finish("qwen3-4b", null, null);   // once the second watches
        lines.forEachRemaining(l -> s.append(l).append('\n'));
        assertEquals(false, event(first.get(10, TimeUnit.SECONDS), "start").get("attached"));
        assertEquals(true, event(s.toString(), "start").get("attached"));
        event(s.toString(), "done");
        assertEquals(List.of("POST qwen3-4b"), remote.downloads);
    }

    /** A download this studio follows lists how far it has got, and a page that watches it again is told that at once. */
    @SuppressWarnings("unchecked")
    @Test void aFollowedDownloadSaysHowFarItHasGot() throws Exception {
        var first = pullAsync("qwen3-4b");
        await(() -> remote.downloads.contains("POST qwen3-4b"), "the download route");
        remote.downloading.put("qwen3-4b", new long[] {400, 1000});
        await(() -> {
            try {
                var p = (Map<String, Object>) catalogued("qwen3-4b").get("progress");
                return p != null && Long.valueOf(400).equals(p.get("setBytesDone"));
            } catch (Exception e) { throw new IllegalStateException(e); }
        }, "the listing's progress in the catalogue");
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/models/pull"))
                .timeout(Duration.ofSeconds(20)).POST(HttpRequest.BodyPublishers.ofString("{\"id\": \"qwen3-4b\"}")).build();
        var lines = client.send(req, HttpResponse.BodyHandlers.ofLines()).body().iterator();
        StringBuilder s = new StringBuilder();
        while (lines.hasNext() && !s.toString().contains("event: start\n")) s.append(lines.next()).append('\n');
        remote.finish("qwen3-4b", null, null);
        lines.forEachRemaining(l -> s.append(l).append('\n'));
        assertEquals(400L, events(s.toString(), "progress").getFirst().get("setBytesDone"), s.toString());
        event(s.toString(), "done");
        event(first.get(10, TimeUnit.SECONDS), "done");
    }

    /** The catalogue is the server's: what it lists is downloaded there, and only what the studio runs there is offered. */
    @Test void theCatalogueIsWhatTheServerHas() throws Exception {
        remote.served = Map.of("qwen3-0.6b", List.of("chat"));
        remote.downloading.put("qwen3-4b", new long[] {10, 100});
        assertEquals("PRESENT", catalogued("qwen3-0.6b").get("state"));
        var downloading = catalogued("qwen3-4b");
        assertEquals("MISSING", downloading.get("state"));
        assertEquals(true, downloading.get("downloading"));
        assertEquals(remote.url(), downloading.get("server"));
        assertEquals("MISSING", catalogued("ltx-2.5-distilled").get("state"), "a video set is offered: Studio makes video there (#1206)");
        assertEquals(List.of("chat", "tools"), downloading.get("capabilities"),
                "as the catalogue declares it, downloaded or not, as this computer's catalogue lists it (fornax4j#540)");
        assertEquals(List.of("chat", "vision", "tools"), catalogued("qwen3-vl-4b").get("capabilities"));
    }

    /** A download goes to the server, says how far it has got from the server's listing, and downloads nothing here. */
    @Test void aDownloadGoesToTheServerWithItsProgress() throws Exception {
        var stream = pullAsync("qwen3-4b");
        await(() -> remote.downloads.contains("POST qwen3-4b"), "the download route");
        remote.downloading.put("qwen3-4b", new long[] {400, 1000});
        Thread.sleep(700);   // a poll of the listing
        remote.finish("qwen3-4b", null, null);
        String s = stream.get(10, TimeUnit.SECONDS);
        assertEquals(remote.url(), event(s, "start").get("server"));
        assertTrue(events(s, "progress").stream().anyMatch(p -> Long.valueOf(400).equals(p.get("setBytesDone"))
                && Long.valueOf(1000).equals(p.get("setBytesTotal"))), s);
        assertEquals(remote.url(), event(s, "done").get("server"));
        assertEquals(List.of("POST qwen3-4b"), remote.downloads);
        assertFalse(Files.exists(dir.resolve("hub")) && Files.list(dir.resolve("hub")).findAny().isPresent(), "nothing here");
        assertEquals("PRESENT", catalogued("qwen3-4b").get("state"));
    }

    /** The server's refusals come back with a reason for the page, in its words, naming it. */
    @Test void theServersRefusalsNameIt() throws Exception {
        remote.downloadStatus = 409;
        remote.downloadBody = "{\"error\": {\"message\": \"qwen3-4b needs 2.3 GB more, which has 1.1 GB free.\", "
                + "\"type\": \"invalid_request_error\", \"param\": \"model\", \"code\": \"insufficient_disk\"}}";
        var e = event(pullAsync("qwen3-4b").get(10, TimeUnit.SECONDS), "error");
        assertEquals("DISK_SPACE", e.get("reason"));
        assertEquals("The server (" + remote.url() + "): qwen3-4b needs 2.3 GB more, which has 1.1 GB free.", e.get("message"));

        remote.downloadStatus = 404;
        remote.downloadBody = "{\"error\": {\"message\": \"no such repo\", \"code\": \"model_not_found\"}}";
        e = event(pullAsync("someone/Missing-GGUF:Q4_K_M").get(10, TimeUnit.SECONDS), "error");
        assertEquals("NOT_FOUND", e.get("reason"));
        assertTrue(((String) e.get("message")).contains(remote.url()), e.toString());

        remote.downloadStatus = 400;
        remote.downloadBody = "{\"error\": {\"message\": \"nothing here runs it\", \"param\": \"model\", \"code\": \"model_not_supported\"}}";
        assertEquals("REFUSED", event(pullAsync("someone/Odd-GGUF").get(10, TimeUnit.SECONDS), "error").get("reason"));

        remote.downloadBody = "{\"error\": {\"message\": \"not a name it takes\", \"code\": \"invalid_request\"}}";
        assertEquals("INVALID", event(pullAsync("someone/Odd-GGUF").get(10, TimeUnit.SECONDS), "error").get("reason"));

        // a refusal whose words name the server is still said as the server's
        remote.downloadStatus = 409;
        remote.downloadBody = "{\"error\": {\"message\": \"see " + remote.url() + " for help\", \"code\": \"insufficient_disk\"}}";
        assertEquals("The server (" + remote.url() + "): see " + remote.url() + " for help",
                event(pullAsync("qwen3-4b").get(10, TimeUnit.SECONDS), "error").get("message"));
    }

    /**
     * A repo the server's Hugging Face access can't read (gated, or unauthorised) is the server's access, not the server
     * failing: a reason of its own, even when this computer's lookup could read the repo. A server that refuses the
     * studio's own key is still the server's failure.
     */
    @Test void aRepoTheServersAccessCantReadIsItsOwnReason() throws Exception {
        remote.downloadStatus = 502;
        remote.downloadBody = "{\"error\": {\"message\": \"someone/Gated-GGUF: access denied (HTTP 401)\", "
                + "\"type\": \"server_error\", \"code\": \"hub_access_denied\"}}";
        var e = event(pullAsync("someone/Gated-GGUF@0123456789abcdef0123456789abcdef01234567:Q4_K_M").get(10, TimeUnit.SECONDS), "error");
        assertEquals(ServerDownloads.SERVER_ACCESS, e.get("reason"));
        assertEquals(remote.url(), e.get("server"));
        assertEquals("The server (" + remote.url() + "): someone/Gated-GGUF: access denied (HTTP 401)", e.get("message"),
                "the server named once");

        remote.downloadStatus = 401;
        remote.downloadBody = "{\"error\": {\"message\": \"Invalid API key\", \"code\": \"invalid_api_key\"}}";
        assertEquals("SERVER", event(pullAsync("someone/Gated-GGUF:Q4_K_M").get(10, TimeUnit.SECONDS), "error").get("reason"));
    }

    /** A download that fails once it has started says why, as the server's listing does. */
    @Test void aFailureAfterTheStartSaysWhy() throws Exception {
        var stream = pullAsync("qwen3-4b");
        await(() -> remote.downloads.contains("POST qwen3-4b"), "the download route");
        remote.finish("qwen3-4b", "hub_access_denied", "the Hub refused the server's token");
        var e = event(stream.get(10, TimeUnit.SECONDS), "error");
        // the server's Hugging Face access, not the server failing: a reason of its own
        assertEquals(ServerDownloads.SERVER_ACCESS, e.get("reason"));
        assertTrue(((String) e.get("message")).contains("the Hub refused the server's token"), e.toString());
        assertTrue(((String) e.get("message")).contains(remote.url()), e.toString());
        // the server still lists it (not loaded, with its error), but nothing of it is there to run
        assertEquals("MISSING", catalogued("qwen3-4b").get("state"), "a failed download isn't downloaded");
        assertEquals(ServerDownloads.SERVER_ACCESS, ((Map<?, ?>) catalogued("qwen3-4b").get("failure")).get("reason"),
                "and the catalogue says why, as the listing does");
        stream = pullAsync("qwen3-4b");
        await(() -> remote.downloading.containsKey("qwen3-4b"), "the second download");
        remote.finish("qwen3-4b", null, null);
        event(stream.get(10, TimeUnit.SECONDS), "done");
        assertEquals("PRESENT", catalogued("qwen3-4b").get("state"), "until a download of it succeeds");
        assertNull(catalogued("qwen3-4b").get("failure"));
    }

    /** A set the server lists by two names is downloaded when either is ready, as a request runs that copy. */
    @Test void aSetListedTwiceIsDownloadedByItsReadyCopy() throws Exception {
        remote.listBody = Json.write(Json.obj("object", "list", "data", List.of(
                Json.obj("id", "qwen3-4b", "object", "model", "capabilities", List.of("chat"),
                        "state", Json.obj("status", "not_loaded", "error", Json.obj("code", "hub_error", "message", "x"))),
                Json.obj("id", "Qwen3-4B", "object", "model", "capabilities", List.of("chat"), "state", Json.obj("status", "not_loaded")))));
        var set = catalogued("qwen3-4b");
        assertEquals("PRESENT", set.get("state"));
        assertNull(set.get("failure"));
    }

    /** A set listed failed by one name and downloading by another is downloading, its old failure not said. */
    @Test void aSetListedFailedAndDownloadingIsDownloading() throws Exception {
        remote.listBody = Json.write(Json.obj("object", "list", "data", List.of(
                Json.obj("id", "qwen3-4b", "object", "model", "capabilities", List.of("chat"),
                        "state", Json.obj("status", "not_loaded", "error", Json.obj("code", "hub_error", "message", "x"))),
                Json.obj("id", "Qwen3-4B", "object", "model", "capabilities", List.of("chat"),
                        "state", Json.obj("status", "downloading", "progress", 0.5, "downloaded_bytes", 5, "total_bytes", 10)))));
        var set = catalogued("qwen3-4b");
        assertEquals(true, set.get("downloading"));
        assertEquals("MISSING", set.get("state"));
        assertNull(set.get("failure"));
    }

    /**
     * A download that failed on the server, whoever started it and before this studio ran, is in the catalogue with why,
     * from the server's listing: its code as the same reason a followed one gives.
     */
    @Test void aFailureTheServerListsIsInTheCatalogueWithWhy() throws Exception {
        remote.downloadErrors.put("qwen3-4b", Json.obj("code", "insufficient_disk", "message", "no room for qwen3-4b"));
        var set = catalogued("qwen3-4b");
        assertEquals("MISSING", set.get("state"));
        assertEquals(false, set.get("downloading"));
        var failure = (Map<?, ?>) set.get("failure");
        assertEquals("DISK_SPACE", failure.get("reason"));
        assertTrue(((String) failure.get("message")).contains("no room for qwen3-4b"), failure.toString());
        assertEquals(remote.url(), failure.get("server"));
        remote.downloadErrors.put("qwen3-4b", Json.obj("code", "hub_rate_limited", "message", "slow down"));
        assertEquals("SERVER", ((Map<?, ?>) catalogued("qwen3-4b").get("failure")).get("reason"), "a code with no type of its own");
        assertNull(catalogued("qwen3-0.6b").get("failure"), "nor one that didn't fail");
    }

    /** The server's words are said as its, on a pull's error and in the catalogue, even when they name it themselves. */
    @Test void aFailuresWordsAreTheServersEvenWhenTheyNameIt() throws Exception {
        String words = "see " + remote.url() + " for help";
        var stream = pullAsync("qwen3-4b");
        await(() -> remote.downloads.contains("POST qwen3-4b"), "the download route");
        remote.finish("qwen3-4b", "insufficient_disk", words);
        String prefix = "The server (" + remote.url() + "): ";
        assertEquals(prefix + words, event(stream.get(10, TimeUnit.SECONDS), "error").get("message"));
        assertEquals(prefix + words, ((Map<?, ?>) catalogued("qwen3-4b").get("failure")).get("message"));
    }

    /** A refusal of the download request itself, whatever its words, is said under the server's name. */
    @Test void aRefusedRequestsWordsAreTheServersEvenWhenTheyNameIt() throws Exception {
        String words = "see " + remote.url() + " for help";
        for (int status : new int[] {500, 409}) {
            remote.downloadStatus = status;
            remote.downloadBody = "{\"error\": {\"message\": \"" + words + "\", \"type\": \"server_error\", \"code\": \""
                    + (status == 409 ? "not_loaded" : "server_error") + "\"}}";
            var e = event(pullAsync("qwen3-4b").get(10, TimeUnit.SECONDS), "error");
            assertEquals("SERVER", e.get("reason"), status + ": " + e);
            assertEquals("the server (" + remote.url() + "): " + words, e.get("message"), status + ": " + e);
        }
    }

    /**
     * The server's own failure with no words of its own (a proxy's page) is its status, under the server's name, and a
     * reply that isn't a model fornax-api's words, under fornax-api's naming the server, by fornax-api's type ({@code ServerFailedException},
     * {@code UnexpectedReplyException}), never the page.
     */
    @Test void aFailureWithoutTheServersWordsIsSaidByItsType() throws Exception {
        remote.downloadStatus = 502;
        remote.downloadBody = "<html>a proxy's page SERVER-SAID</html>";
        var e = event(pullAsync("qwen3-4b").get(10, TimeUnit.SECONDS), "error");
        assertEquals("SERVER", e.get("reason"));
        assertEquals("the server (" + remote.url() + "): HTTP 502", e.get("message"));
        remote.downloadStatus = 200;
        remote.downloadBody = "{\"status\": \"ok\"}";
        e = event(pullAsync("qwen3-4b").get(10, TimeUnit.SECONDS), "error");
        assertEquals("SERVER", e.get("reason"));
        assertEquals("fornax-api, with the server (" + remote.url() + "): " + remote.url()
                + "/v1 answered with something that isn't a model", e.get("message"), "fornax-api's words, not the server's");
    }

    /**
     * fornax-api's own words that reach a download's error as they came (a reply it couldn't read while following it)
     * are fornax-api's, naming the server, never the server's.
     */
    @Test void fornaxApisOwnWordsAreNotTheServers() {
        try (var p = new Placement(remote.url(), null, true, true)) {
            var e = new ServerDownloads(p, List.of()).failure("qwen3-4b", new org.fornax4j.api.UnexpectedReplyException(
                    remote.url() + "/v1", "answered with something that isn't a model"));
            assertEquals("SERVER", e.get("reason"));
            assertEquals("fornax-api, with the server (" + remote.url() + "): " + remote.url()
                    + "/v1 answered with something that isn't a model", e.get("message"));
        }
    }

    /** A server lost while its download is followed is out of reach, in Studio's words, not words put in its mouth. */
    @Test void aServerLostWhileFollowedIsOutOfReach() throws Exception {
        var stream = pullAsync("qwen3-4b");
        await(() -> remote.downloading.containsKey("qwen3-4b"), "the download");
        remote.close();
        var e = event(stream.get(30, TimeUnit.SECONDS), "error");
        assertEquals("SERVER", e.get("reason"));
        String message = (String) e.get("message");
        assertTrue(message.startsWith("can't reach the server (" + remote.url() + ")"), message);
    }

    /** A key refused while its download is followed (one revoked) is the server's refusal of it, in Studio's words. */
    @Test void aKeyRefusedWhileFollowedIsSaidSo() throws Exception {
        var stream = pullAsync("qwen3-4b");
        await(() -> remote.downloading.containsKey("qwen3-4b"), "the download");
        remote.key = "fxk_revoked";
        var e = event(stream.get(30, TimeUnit.SECONDS), "error");
        assertEquals("SERVER", e.get("reason"));
        assertEquals("the server refused the key (" + remote.url() + ")", e.get("message"));
    }

    /** Cancel stops the download on the server (which deletes its partial files there), and the stream says so. */
    @Test void cancelStopsItOnTheServer() throws Exception {
        remote.downloadAsked = new CountDownLatch(1);
        var stream = pullAsync("qwen3-4b");
        assertTrue(remote.downloadAsked.await(10, TimeUnit.SECONDS), "the download route was asked");
        var r = call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}");
        assertEquals(Json.obj("cancelled", true), Json.object(r.body()));
        assertFalse(events(stream.get(10, TimeUnit.SECONDS), "cancelled").isEmpty());
        assertEquals(List.of("POST qwen3-4b", "DELETE qwen3-4b"), remote.downloads);
    }

    /**
     * A cancel while the server's answer to the start is still on its way stops that download, once its answer comes,
     * and asks the server to start nothing more: one {@code POST}, then the {@code DELETE} (#1217). It used to find no
     * download followed here yet, see the server list it as downloading, and start it again to stop it.
     */
    @Test void aCancelDuringTheStartSendsNoSecondStart() throws Exception {
        String stream = cancelledDuringTheStart(r -> {});
        assertFalse(events(stream, "cancelled").isEmpty(), stream);
        assertEquals(List.of("POST qwen3-4b", "DELETE qwen3-4b"), remote.downloads);
    }

    /**
     * A cancel again, while the start is on its way or while its stop is, is told the download is being cancelled and
     * asks nothing more of the server: one {@code POST}, one {@code DELETE}.
     */
    @Test void aCancelAgainSendsNothingMore() throws Exception {
        remote.close();
        remote = new StubFornaxServer(true);
        serve(new Placement(remote.url(), null, true, true));
        var held = new CountDownLatch(1);
        var stopHeld = new CountDownLatch(1);
        remote.downloadGate.set(held);
        remote.cancelGate.set(stopHeld);
        remote.downloadAsked = new CountDownLatch(1);
        var stream = pullAsync("qwen3-4b");
        try {
            assertTrue(remote.downloadAsked.await(10, TimeUnit.SECONDS), "the download route was asked");
            for (int i = 0; i < 2; i++)   // the second finds it to be stopped on the answer
                assertEquals(Json.obj("cancelled", true), Json.object(call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}").body()));
            held.countDown();
            await(() -> remote.downloads.contains("DELETE qwen3-4b"), "the stop");
            assertEquals(Json.obj("cancelled", true), Json.object(call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}").body()));
        } finally {
            held.countDown();
            stopHeld.countDown();
        }
        assertEquals(1, events(stream.get(10, TimeUnit.SECONDS), "cancelled").size());
        assertEquals(List.of("POST qwen3-4b", "DELETE qwen3-4b"), remote.downloads);
    }

    /** That stop, refused by the server once its start is answered, is the stream's error, not a cancel: files may be left. */
    @Test void aStopTheServerRefusesAfterTheStartIsAnError() throws Exception {
        String stream = cancelledDuringTheStart(r -> r.cancelStatus = 500);
        assertTrue(events(stream, "cancelled").isEmpty(), stream);
        var e = event(stream, "error");
        assertEquals("SERVER", e.get("reason"));
        assertTrue(((String) e.get("message")).contains("the disk is busy"), e.toString());
        assertEquals(List.of("POST qwen3-4b", "DELETE qwen3-4b"), remote.downloads);
    }

    /** A start the server refuses after a cancel is the stream's error, its own; nothing is sent to stop it. */
    @Test void aStartRefusedAfterACancelIsItsError() throws Exception {
        String stream = cancelledDuringTheStart(r -> {
            r.downloadStatus = 409;
            r.downloadBody = "{\"error\": {\"message\": \"qwen3-4b needs 2.3 GB more, which has 1.1 GB free.\", "
                    + "\"type\": \"invalid_request_error\", \"param\": \"model\", \"code\": \"insufficient_disk\"}}";
        });
        assertTrue(events(stream, "cancelled").isEmpty(), stream);
        assertEquals("DISK_SPACE", event(stream, "error").get("reason"), stream);
        assertEquals(List.of("POST qwen3-4b"), remote.downloads);
    }

    /**
     * A cancel during a start whose answer never comes (it timed out here) still stops the download, which the server
     * may have started all the same: it lists it downloading, so it is joined and stopped there.
     */
    @Test void aCancelDuringAStartThatGoesUnansweredStopsItOnTheServer() throws Exception {
        Duration before = Placement.askTimeout;
        remote.close();
        remote = new StubFornaxServer(true);
        serve(new Placement(remote.url(), null, true, true));
        var held = new CountDownLatch(1);
        remote.downloadGate.set(held);
        remote.downloadAsked = new CountDownLatch(1);
        try {
            Placement.askTimeout = Duration.ofSeconds(2);
            var stream = pullAsync("qwen3-4b");
            assertTrue(remote.downloadAsked.await(10, TimeUnit.SECONDS), "the download route was asked");
            assertEquals(Json.obj("cancelled", true), Json.object(call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}").body()));
            String s = stream.get(20, TimeUnit.SECONDS);   // the start timed out, its answer still held
            assertFalse(events(s, "cancelled").isEmpty(), s);
            assertFalse(remote.downloading.containsKey("qwen3-4b"), "stopped on the server");
            assertEquals("DELETE qwen3-4b", remote.downloads.getLast(), remote.downloads.toString());
        } finally {
            Placement.askTimeout = before;
            held.countDown();
        }
    }

    /**
     * The stop sent once a cancelled start is answered holds up no other pull while the server takes its time: another
     * model's download is asked for meanwhile, not after it.
     */
    @Test void aSlowStopAfterTheStartHoldsUpNoOtherPull() throws Exception {
        remote.close();
        remote = new StubFornaxServer(true);
        serve(new Placement(remote.url(), null, true, true));
        var held = new CountDownLatch(1);
        var stopHeld = new CountDownLatch(1);
        remote.downloadGate.set(held);
        remote.cancelGate.set(stopHeld);
        remote.downloadAsked = new CountDownLatch(1);
        CompletableFuture<String> stream, other;
        try {
            stream = pullAsync("qwen3-4b");
            assertTrue(remote.downloadAsked.await(10, TimeUnit.SECONDS), "the download route was asked");
            assertEquals(Json.obj("cancelled", true), Json.object(call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}").body()));
            held.countDown();
            await(() -> remote.downloads.contains("DELETE qwen3-4b"), "the stop");
            other = pullAsync("someone/Other-GGUF:Q4_K_M");
            await(() -> remote.downloads.stream().anyMatch(d -> d.startsWith("POST ") && !d.equals("POST qwen3-4b")),
                    "the other model's download, while the stop is held");
        } finally {
            held.countDown();
            stopHeld.countDown();
        }
        String s = stream.get(10, TimeUnit.SECONDS);
        assertFalse(events(s, "cancelled").isEmpty(), s);
        remote.downloading.keySet().forEach(id -> remote.finish(id, null, null));
        event(other.get(10, TimeUnit.SECONDS), "done");
    }

    /**
     * A second pull while the first's start is on its way waits for it, and then watches that download: one start on
     * the server, not two, and neither pull's download put in place of the other's.
     */
    @Test void aSecondPullDuringTheStartWatchesTheFirst() throws Exception {
        remote.close();
        remote = new StubFornaxServer(true);
        serve(new Placement(remote.url(), null, true, true));
        var held = new CountDownLatch(1);
        remote.downloadGate.set(held);
        remote.downloadAsked = new CountDownLatch(1);
        CompletableFuture<String> first;
        CompletableFuture<HttpResponse<java.util.stream.Stream<String>>> second;
        try {
            first = pullAsync("qwen3-4b");
            assertTrue(remote.downloadAsked.await(10, TimeUnit.SECONDS), "the download route was asked");
            second = client.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/models/pull"))
                    .timeout(Duration.ofSeconds(20)).POST(HttpRequest.BodyPublishers.ofString("{\"id\": \"qwen3-4b\"}")).build(),
                    HttpResponse.BodyHandlers.ofLines());
            awaitAPullWaiting("the second pull waiting for the first's start");
        } finally {
            held.countDown();
        }
        var lines = second.get(10, TimeUnit.SECONDS).body().iterator();
        StringBuilder b = new StringBuilder();
        while (lines.hasNext() && !b.toString().contains("event: start\n")) b.append(lines.next()).append('\n');
        remote.finish("qwen3-4b", null, null);   // once the second watches
        lines.forEachRemaining(l -> b.append(l).append('\n'));
        String a = first.get(10, TimeUnit.SECONDS);
        assertEquals(false, event(a, "start").get("attached"), a);
        assertEquals(true, event(b.toString(), "start").get("attached"), b.toString());
        event(a, "done");
        event(b.toString(), "done");
        assertEquals(List.of("POST qwen3-4b"), remote.downloads);
    }

    /** Pulls {@code id}, its stream read as far as its {@code start} (the server has answered): the whole stream to come. */
    private CompletableFuture<String> pullStarted(String id) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/models/pull"))
                .timeout(Duration.ofSeconds(20)).POST(HttpRequest.BodyPublishers.ofString(Json.write(Json.obj("id", id)))).build();
        var lines = client.send(req, HttpResponse.BodyHandlers.ofLines()).body().iterator();
        StringBuilder b = new StringBuilder();
        while (lines.hasNext() && !b.toString().contains("event: start\n")) b.append(lines.next()).append('\n');
        return CompletableFuture.supplyAsync(() -> {
            lines.forEachRemaining(l -> b.append(l).append('\n'));
            return b.toString();
        });
    }

    /**
     * Waits for a pull that waits, untimed, in {@link ServerDownloads#pull} for a start on its way, or for a lock: a
     * second pull of the model (the first waits, timed, for the server's answer).
     */
    private static void awaitAPullWaiting(String what) throws InterruptedException { awaitPullsWaiting(1, what); }

    /** {@link #awaitAPullWaiting}, for {@code n} such pulls at once. */
    private static void awaitPullsWaiting(int n, String what) throws InterruptedException {
        var waiting = EnumSet.of(Thread.State.WAITING, Thread.State.BLOCKED);
        await(() -> Thread.getAllStackTraces().entrySet().stream().filter(e -> waiting.contains(e.getKey().getState())
                && java.util.Arrays.stream(e.getValue()).anyMatch(f -> f.getClassName().equals(ServerDownloads.class.getName())
                && f.getMethodName().equals("pull"))).count() >= n, what);
    }

    /**
     * A start the server is slow to answer holds up no other model's pull, nor a cancel of another model's download: no
     * lock is held while the server is asked (#1217).
     */
    @Test void aSlowStartHoldsUpNoOtherPullOrCancel() throws Exception {
        remote.close();
        remote = new StubFornaxServer(true);
        serve(new Placement(remote.url(), null, true, true));
        var other = pullStarted("someone/Other-GGUF:Q4_K_M");
        String otherId = remote.downloads.getFirst().substring("POST ".length());
        var held = new CountDownLatch(1);
        remote.downloadGate.set(held);
        remote.downloadAsked = new CountDownLatch(1);
        CompletableFuture<String> slow, third;
        try {
            slow = pullAsync("qwen3-4b");
            assertTrue(remote.downloadAsked.await(10, TimeUnit.SECONDS), "the download route was asked");
            third = pullAsync("someone/Third-GGUF:Q4_K_M");
            await(() -> remote.downloads.size() == 3, "a third model's download, while the slow start is held");
            assertEquals(Json.obj("cancelled", true),
                    Json.object(call("POST", "/api/models/pull/cancel", Json.write(Json.obj("id", "someone/Other-GGUF:Q4_K_M"))).body()));
            assertEquals("DELETE " + otherId, remote.downloads.getLast(), remote.downloads.toString());
        } finally {
            held.countDown();
        }
        assertFalse(events(other.get(10, TimeUnit.SECONDS), "cancelled").isEmpty());
        await(() -> remote.downloading.size() == 2, "both other starts answered");
        remote.downloading.keySet().forEach(id -> remote.finish(id, null, null));
        event(slow.get(10, TimeUnit.SECONDS), "done");
        event(third.get(10, TimeUnit.SECONDS), "done");
    }

    /**
     * A stop the server refuses ends every stream watching the download with that error, the one that started it and one
     * that watches it alike: partial files may be left, so none of them says cancelled.
     */
    @Test void aRefusedStopIsEveryWatchersError() throws Exception {
        remote.close();
        remote = new StubFornaxServer(true);
        remote.cancelStatus = 500;
        serve(new Placement(remote.url(), null, true, true));
        var held = new CountDownLatch(1);
        remote.downloadGate.set(held);
        remote.downloadAsked = new CountDownLatch(1);
        CompletableFuture<String> first, second;
        try {
            first = pullAsync("qwen3-4b");
            assertTrue(remote.downloadAsked.await(10, TimeUnit.SECONDS), "the download route was asked");
            second = pullAsync("qwen3-4b");
            awaitAPullWaiting("the second pull waiting for the first's start");
            assertEquals(Json.obj("cancelled", true), Json.object(call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}").body()));
        } finally {
            held.countDown();
        }
        for (String s : List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS))) {
            assertTrue(events(s, "cancelled").isEmpty(), s);
            assertEquals(1, events(s, "error").size(), s);
            assertTrue(((String) event(s, "error").get("message")).contains("the disk is busy"), s);
        }
        assertEquals(List.of("POST qwen3-4b", "DELETE qwen3-4b"), remote.downloads);
    }

    /**
     * A second pull waiting for a start that the server refuses isn't left waiting for an answer that won't come: both
     * streams end with the refusal, neither with a {@code start}, and the server was asked once.
     */
    @Test void aSecondPullDuringARefusedStartEndsWithItsError() throws Exception {
        remote.close();
        remote = new StubFornaxServer(true);
        remote.downloadStatus = 409;
        remote.downloadBody = "{\"error\": {\"message\": \"qwen3-4b needs 2.3 GB more, which has 1.1 GB free.\", "
                + "\"type\": \"invalid_request_error\", \"param\": \"model\", \"code\": \"insufficient_disk\"}}";
        serve(new Placement(remote.url(), null, true, true));
        var held = new CountDownLatch(1);
        remote.downloadGate.set(held);
        remote.downloadAsked = new CountDownLatch(1);
        CompletableFuture<String> first, second;
        try {
            first = pullAsync("qwen3-4b");
            assertTrue(remote.downloadAsked.await(10, TimeUnit.SECONDS), "the download route was asked");
            second = pullAsync("qwen3-4b");
            awaitAPullWaiting("the second pull waiting for the first's start");
        } finally {
            held.countDown();
        }
        for (String s : List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS))) {
            assertTrue(events(s, "start").isEmpty(), s);
            assertEquals(1, events(s, "error").size(), s);
            assertEquals("DISK_SPACE", event(s, "error").get("reason"), s);
        }
        assertEquals(List.of("POST qwen3-4b"), remote.downloads);
    }

    /**
     * A pull while a stop is under way watches that stop rather than start the model again: one start on the server for
     * one Get, the new stream told how the stop went.
     */
    @Test void aPullDuringAStopWatchesIt() throws Exception {
        remote.close();
        remote = new StubFornaxServer(true);
        serve(new Placement(remote.url(), null, true, true));
        var first = pullStarted("qwen3-4b");
        var stopHeld = new CountDownLatch(1);
        remote.cancelGate.set(stopHeld);
        CompletableFuture<HttpResponse<String>> cancel;
        CompletableFuture<String> second;
        try {
            cancel = CompletableFuture.supplyAsync(() -> {
                try { return call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}"); }
                catch (Exception e) { throw new IllegalStateException(e); }
            });
            await(() -> remote.downloads.contains("DELETE qwen3-4b"), "the stop");
            second = pullAsync("qwen3-4b");
            awaitPullsWaiting(2, "the second pull watching the stop, beside the first");
        } finally {
            stopHeld.countDown();
        }
        assertEquals(Json.obj("cancelled", true), Json.object(cancel.get(10, TimeUnit.SECONDS).body()));
        String a = first.get(10, TimeUnit.SECONDS), b = second.get(10, TimeUnit.SECONDS);
        assertEquals(true, event(b, "start").get("attached"), b);
        for (String s : List.of(a, b)) {
            assertEquals(1, events(s, "cancelled").size(), s);
            assertTrue(events(s, "error").isEmpty() && events(s, "done").isEmpty(), s);
        }
        assertEquals(List.of("POST qwen3-4b", "DELETE qwen3-4b"), remote.downloads);
    }

    /** A stop of a download under way that the server refuses is the cancel's error, and the stream's, not a cancel. */
    @Test void aRefusedStopOfADownloadUnderWayIsAnError() throws Exception {
        var stream = pullStarted("qwen3-4b");
        remote.cancelStatus = 500;
        assertEquals(502, call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}").statusCode());
        String s = stream.get(10, TimeUnit.SECONDS);
        assertTrue(events(s, "cancelled").isEmpty(), s);
        assertEquals("SERVER", event(s, "error").get("reason"), s);
    }

    /**
     * An {@link Error} from a start (Studio's own, never the server's) ends the follow: a pull watching it meanwhile ends
     * with an error in Studio's words, naming the server, not under the server's name; and a later pull starts it again.
     */
    @Test void anErrorFromTheStartEndsItInStudiosWords() throws Exception {
        var held = new CountDownLatch(1);
        var starts = new java.util.concurrent.atomic.AtomicInteger();
        serveOn(new ErrorProvider() {
            @Override public org.fornax4j.api.Download download(String id, java.util.function.Consumer<org.fornax4j.api.DownloadProgress> p) {
                if (starts.incrementAndGet() > 1) return new org.fornax4j.api.Download(id, new CompletableFuture<>(), () -> {});
                try { held.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                throw new Error("Studio's own failure");
            }
        });
        CompletableFuture<String> first, second;
        try {
            first = pullAsync("qwen3-4b");
            await(() -> starts.get() == 1, "the start");
            second = pullAsync("qwen3-4b");
            awaitAPullWaiting("the second pull waiting for the first's start");
        } finally {
            held.countDown();
        }
        // the starting pull's stream ends with it too, before its handler logs the Error
        for (String s : List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS))) {
            assertEquals(1, events(s, "error").size(), s);
            String message = (String) event(s, "error").get("message");
            assertFalse(message.startsWith("The server ("), message);
            assertTrue(message.contains("Studio's own failure") && message.contains(remote.url()), message);
        }
        var third = pullStarted("qwen3-4b");
        assertEquals(2, starts.get(), "started again");
        call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}");
        third.get(10, TimeUnit.SECONDS);
    }

    /** An {@link Error} from a stop ends the follow too: its stream ends with an error, and a later pull starts it again. */
    @Test void anErrorFromTheStopEndsIt() throws Exception {
        var starts = new java.util.concurrent.atomic.AtomicInteger();
        serveOn(new ErrorProvider() {
            @Override public org.fornax4j.api.Download download(String id, java.util.function.Consumer<org.fornax4j.api.DownloadProgress> p) {
                var result = new CompletableFuture<org.fornax4j.api.ModelInfo>();
                if (starts.incrementAndGet() > 1) return new org.fornax4j.api.Download(id, result, () -> result.cancel(false));
                return new org.fornax4j.api.Download(id, result, () -> { throw new Error("Studio's own failure"); });
            }
        });
        var first = pullStarted("qwen3-4b");
        assertEquals(500, call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}").statusCode());
        String s = first.get(10, TimeUnit.SECONDS);
        assertTrue(events(s, "cancelled").isEmpty(), s);
        assertTrue(((String) event(s, "error").get("message")).contains("Studio's own failure"), s);
        var second = pullStarted("qwen3-4b");
        assertEquals(2, starts.get(), "started again");
        call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}");
        assertFalse(events(second.get(10, TimeUnit.SECONDS), "cancelled").isEmpty());
    }

    /**
     * The progress callback throws nothing, whatever goes wrong in it: a throw would stop fornax-api's following, which
     * ends the download, and leave the stream waiting for an end that never comes.
     */
    @Test void aProgressThatFailsLeavesTheDownloadToEnd() throws Exception {
        serveOn(new ErrorProvider() {
            @Override public org.fornax4j.api.Download download(String id, java.util.function.Consumer<org.fornax4j.api.DownloadProgress> p) {
                var result = new CompletableFuture<org.fornax4j.api.ModelInfo>();
                Thread.ofVirtual().start(() -> {   // as fornax-api's following does: it stops where its callback throws
                    p.accept(null);
                    result.completeExceptionally(new IllegalStateException("the Hub refused it"));
                });
                return new org.fornax4j.api.Download(id, result, () -> result.cancel(false));
            }
        });
        String s = pullAsync("qwen3-4b").get(10, TimeUnit.SECONDS);
        assertTrue(((String) event(s, "error").get("message")).contains("the Hub refused it"), s);
    }

    /** A download that fails with an {@link Error} (Studio's own, never the server's) ends in Studio's words. */
    @Test void aDownloadThatFailsWithAnErrorEndsInStudiosWords() throws Exception {
        serveOn(new ErrorProvider() {
            @Override public org.fornax4j.api.Download download(String id, java.util.function.Consumer<org.fornax4j.api.DownloadProgress> p) {
                return new org.fornax4j.api.Download(id, CompletableFuture.failedFuture(new Error("Studio's own failure")), () -> {});
            }
        });
        String s = pullAsync("qwen3-4b").get(10, TimeUnit.SECONDS);
        String message = (String) event(s, "error").get("message");
        assertFalse(message.startsWith("The server ("), message);
        assertTrue(message.contains("Studio's own failure") && message.contains(remote.url()), message);
    }

    /**
     * A download that fails with something whose words can't be read (its getMessage throws, as does that throw's) still
     * ends: one error, in Studio's words, naming what failed; never a stream left waiting for an end.
     */
    @Test void aFailureWhoseWordsCantBeReadStillEndsIt() throws Exception {
        serveOn(new ErrorProvider() {
            @Override public org.fornax4j.api.Download download(String id, java.util.function.Consumer<org.fornax4j.api.DownloadProgress> p) {
                return new org.fornax4j.api.Download(id, CompletableFuture.failedFuture(new Unsayable()), () -> {});
            }
        });
        String s = pullAsync("qwen3-4b").get(10, TimeUnit.SECONDS);
        assertEquals(1, events(s, "error").size(), s);
        String message = (String) event(s, "error").get("message");
        assertTrue(message.contains(Unsayable.class.getName()) && message.contains(remote.url()), message);
    }

    /** A failure whose words can't be read: asked for them, it throws another like it. */
    private static final class Unsayable extends RuntimeException {
        private static final long serialVersionUID = 1L;

        @Override public String getMessage() { throw new Unsayable(); }
    }

    /** A server whose downloads are {@code provider}'s, in-process ({@link Placement#hosted}), its health the stub's. */
    private void serveOn(ErrorProvider provider) throws Exception {
        serve(Placement.hosted(URI.create(remote.url()), null, org.fornax4j.api.internal.Hosting.over(List.of(provider))));
    }

    /** A provider of nothing but downloads, as a test makes them throw. */
    private abstract static class ErrorProvider implements org.fornax4j.api.spi.LocalProvider {
        @Override public java.util.Set<org.fornax4j.api.Capability> capabilities() { return java.util.Set.of(); }
        @Override public org.fornax4j.api.Model open(String id) { throw new IllegalArgumentException(id); }
        @Override public List<org.fornax4j.api.ModelInfo> models() { return List.of(); }
        @Override public void close() {}
    }

    /**
     * Pulls qwen3-4b from a server, {@code set} as the test needs, that acts on the start but holds its answer, cancels
     * it meanwhile (nothing more sent), then lets the answer go: the pull's stream.
     */
    private String cancelledDuringTheStart(java.util.function.Consumer<StubFornaxServer> set) throws Exception {
        remote.close();
        remote = new StubFornaxServer(true);   // the start held, the rest answered
        set.accept(remote);
        serve(new Placement(remote.url(), null, true, true));
        var held = new CountDownLatch(1);
        remote.downloadGate.set(held);
        remote.downloadAsked = new CountDownLatch(1);
        var stream = pullAsync("qwen3-4b");
        try {
            assertTrue(remote.downloadAsked.await(10, TimeUnit.SECONDS), "the download route was asked");
            var r = call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}");
            assertEquals(Json.obj("cancelled", true), Json.object(r.body()));
            assertEquals(List.of("POST qwen3-4b"), remote.downloads, "nothing more was sent while the start was on its way");
        } finally {
            held.countDown();
        }
        return stream.get(10, TimeUnit.SECONDS);
    }

    /** A download someone else started on the server can be stopped from here too; nothing downloading is nothing to stop. */
    @Test void cancelStopsADownloadAnotherClientStarted() throws Exception {
        assertEquals(Json.obj("cancelled", false), Json.object(call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}").body()));
        assertTrue(remote.downloads.isEmpty());
        remote.downloading.put("qwen3-4b", new long[] {10, 100});
        assertEquals(Json.obj("cancelled", true), Json.object(call("POST", "/api/models/pull/cancel", "{\"id\": \"qwen3-4b\"}").body()));
        assertEquals("DELETE qwen3-4b", remote.downloads.getLast());
    }

    /** A Hugging Face reference goes to the server as written; anything else is refused before the stream. */
    @Test void aReferenceGoesToTheServerAndNothingElseDoes() throws Exception {
        var stream = pullAsync("someone/Some-Model-GGUF@0123456789abcdef0123456789abcdef01234567:Q4_K_M");
        await(() -> !remote.downloads.isEmpty(), "the download route");
        // a page that opens again watches it: the catalogue lists it as followed, as it lists a set as downloading
        assertEquals(List.of("someone/Some-Model-GGUF@0123456789abcdef0123456789abcdef01234567:Q4_K_M"),
                Json.object(call("GET", "/api/catalogue", null).body()).get("following"));
        remote.finish("someone/Some-Model-GGUF@0123456789abcdef0123456789abcdef01234567:Q4_K_M", null, null);
        event(stream.get(10, TimeUnit.SECONDS), "done");
        assertEquals(List.of("POST someone/Some-Model-GGUF@0123456789abcdef0123456789abcdef01234567:Q4_K_M"), remote.downloads);
        for (String bad : List.of("https://huggingface.co/someone/Some-Model-GGUF", "/tmp/model.gguf", "a/b/c", "", "../..", "someone/.."))
            assertEquals(400, call("POST", "/api/models/pull", Json.write(Json.obj("id", bad))).statusCode(), bad);
        assertEquals(1, remote.downloads.size(), "none of them reached the server");
    }

    /**
     * An embedding model the server knows by a short name goes to the server's download route by that name, in its own
     * case, as the server's route takes it, not as a reference the Hub would refuse (#572). It is the catalogue's set
     * of that name since #671, so its row is the one downloading, not a reference followed apart from the sets.
     */
    @Test void anEmbeddingModelGoesToTheServerByItsShortName() throws Exception {
        var stream = pullAsync(" BGE-M3 ");
        await(() -> !remote.downloads.isEmpty(), "the download route");
        assertEquals(List.of(), Json.object(call("GET", "/api/catalogue", null).body()).get("following"));
        assertEquals(true, catalogued("bge-m3").get("downloading"));
        remote.finish("bge-m3", null, null);
        event(stream.get(10, TimeUnit.SECONDS), "done");
        assertEquals(List.of("POST bge-m3"), remote.downloads);
        assertEquals("qwen3-embedding-0.6b", ServerDownloads.knownByName("Qwen3-Embedding-0.6B"));
        assertEquals("qwen3-reranker-0.6b", ServerDownloads.knownByName(" QWEN3-RERANKER-0.6B "), "a reranker too (#745)");
        assertEquals(org.fornax4j.LocalRuntime.RERANKERS.get("qwen3-reranker-0.6b"),
                ServerDownloads.pinnedReference("qwen3-reranker-0.6b"));
        assertEquals(org.fornax4j.LocalRuntime.EMBEDDINGS.get("bge-m3"), ServerDownloads.pinnedReference("bge-m3"));
        assertNull(ServerDownloads.knownByName("bge-m4"));
    }

    /**
     * The catalogue's embedding sets (#671) are offered on a server, as Studio lists and loads the server's embedders,
     * kind {@code embedding}, with the one file each pins and what the catalogue declares; and one goes to the server's
     * download route by its id, as any set does.
     */
    @Test void theEmbeddingSetsAreOfferedOnTheServer() throws Exception {
        remote.served = Map.of("bge-m3", List.of("embedding"));
        for (String id : List.of("all-minilm-l6-v2", "bge-small-en-v1.5", "nomic-embed-text-v1.5", "qwen3-embedding-0.6b", "bge-m3")) {
            assertTrue(ServerDownloads.offered(ModelCatalog.require(id)), id);
            var set = catalogued(id);
            assertEquals("embedding", set.get("kind"), id);
            assertEquals(List.of("embedding"), set.get("capabilities"), id);
            assertEquals(1, ((List<?>) set.get("parts")).size(), id);
        }
        assertEquals("PRESENT", catalogued("bge-m3").get("state"), "as the server has it");
        assertEquals("MISSING", catalogued("qwen3-embedding-0.6b").get("state"));
        assertEquals(Catalog.Kind.embedding, ServerDownloads.kind(ModelSet.Kind.EMBEDDING));
        var stream = pullAsync("qwen3-embedding-0.6b");
        await(() -> remote.downloads.contains("POST qwen3-embedding-0.6b"), "the download route");
        remote.finish("qwen3-embedding-0.6b", null, null);
        event(stream.get(10, TimeUnit.SECONDS), "done");
        assertEquals(List.of("POST qwen3-embedding-0.6b"), remote.downloads);
    }

    /**
     * The catalogue's reranker (#745) is offered on a server as the embedding sets are, kind {@code rerank}, with its
     * one pinned file and what the catalogue declares; it goes to the server's download route by its id.
     */
    @Test void theRerankerIsOfferedOnTheServer() throws Exception {
        String id = "qwen3-reranker-0.6b";
        assertTrue(ServerDownloads.offered(ModelCatalog.require(id)));
        assertEquals(Catalog.Kind.rerank, ServerDownloads.kind(ModelSet.Kind.RERANK));
        var set = catalogued(id);
        assertEquals("rerank", set.get("kind"));
        assertEquals(List.of("rerank"), set.get("capabilities"));
        assertEquals(1, ((List<?>) set.get("parts")).size());
        assertEquals("MISSING", set.get("state"));
        var stream = pullAsync("Qwen3-Reranker-0.6B");
        await(() -> remote.downloads.contains("POST " + id), "the download route");
        remote.finish(id, null, null);
        event(stream.get(10, TimeUnit.SECONDS), "done");
        assertEquals(List.of("POST " + id), remote.downloads);
    }

    /**
     * An embedding model's download is stopped by its short name in any case, the one this studio follows and one
     * another client started, which the server lists under that name (#572).
     */
    @Test void cancelStopsAnEmbeddingModelByItsShortName() throws Exception {
        var stream = pullAsync("bge-m3");
        await(() -> remote.downloads.contains("POST bge-m3"), "the download route");
        assertEquals(Json.obj("cancelled", true),
                Json.object(call("POST", "/api/models/pull/cancel", "{\"id\": \" BGE-M3 \"}").body()));
        assertFalse(events(stream.get(10, TimeUnit.SECONDS), "cancelled").isEmpty());
        assertEquals(List.of("POST bge-m3", "DELETE bge-m3"), remote.downloads);
        remote.downloading.put("qwen3-embedding-0.6b", new long[] {10, 100});
        assertEquals(Json.obj("cancelled", true),
                Json.object(call("POST", "/api/models/pull/cancel", "{\"id\": \"Qwen3-Embedding-0.6B\"}").body()));
        assertEquals("DELETE qwen3-embedding-0.6b", remote.downloads.getLast());
    }

    /**
     * A set Studio doesn't list on a server, so not offered there, isn't got there either: detection (#751), which a
     * server serves but Studio doesn't list there yet, segmentation and a voice activity detector.
     */
    @Test void aSetNothingRunsOnTheServerIsntGotThere() throws Exception {
        for (String id : List.of("grounding-dino-tiny", "sam2.1-tiny", "silero-vad"))
            // a pull that went would stream until it ended
            for (String route : List.of("/api/models/pull", "/api/models/plan")) {
                var r = assertTimeoutPreemptively(Duration.ofSeconds(10),
                        () -> call("POST", route, Json.write(Json.obj("id", id))));
                assertEquals(400, r.statusCode(), id + " " + route);
                assertTrue(r.body().contains("can't be downloaded to the server"), r.body());
                assertNull(catalogued(id), id);
            }
        assertTrue(Json.object(call("POST", "/api/models/pull", "{\"id\": \"sam2.1-tiny\"}").body()).toString()
                .contains("a server runs no "), "said as the set's kind");
        assertTrue(remote.downloads.isEmpty(), "nothing reached the server");
    }

    /** keep is this computer's: a server's download takes the repo's part for every role, so nothing goes there (#899). */
    @Test void keepIsRefusedWithAServer() throws Exception {
        var r = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> call("POST", "/api/models/pull",
                "{\"id\": \"flux2-klein+acme/Tune:q8_0\", \"keep\": [\"vae\"]}"));
        assertEquals(400, r.statusCode(), r.body());
        assertTrue(r.body().contains("keep is for a fine-tune pulled to this computer"), r.body());
        assertTrue(remote.downloads.isEmpty(), "nothing reached the server");
    }

    /** One catalogue set of each kind the server serves besides chat and vision, by its id or Studio's alias (#560). */
    private static final Map<String, String> NEW_KINDS = Map.of(
            "image:flux2-klein", "flux2-klein",                 // diffusion model, VAE and text encoder
            "song:acestep-turbo-lm4b", "ace-step",              // ACE-Step with its 4B LM: four parts
            "kokoro", "kokoro",
            "transcription:whisper-base.en", "whisper-base.en",
            "transcription:qwen3-asr-0.6b", "qwen3-asr-0.6b",    // a server transcribes with Qwen3-ASR too (#553)
            "video:ltx-2.5-distilled", "ltx-2.5-distilled");     // and makes video, which Studio sends there (#1206)

    /**
     * Every kind the server serves is offered, as Studio lists the server's models (image, song, speech and transcription
     * besides chat and vision), each set with all its parts, its licence and what the catalogue declares it does.
     */
    @Test void everyKindTheServerServesIsOffered() throws Exception {
        remote.served = Map.of("flux2-klein", List.of("image", "image_edit"), "kokoro", List.of("speech"));
        var image = catalogued("flux2-klein");
        assertEquals("image", image.get("kind"));
        assertEquals("PRESENT", image.get("state"), "as the server has it");
        assertEquals(List.of("diffusion_model", "vae", "llm"),
                ((List<?>) image.get("parts")).stream().map(p -> ((Map<?, ?>) p).get("role")).toList());
        assertEquals(List.of("image", "image_edit"), image.get("capabilities"));
        assertEquals(List.of("image:flux2-klein"), image.get("aliases"));
        assertEquals(remote.url(), image.get("server"));
        var song = catalogued("ace-step");
        assertEquals("song", song.get("kind"));
        assertEquals("MISSING", song.get("state"));
        assertEquals(4, ((List<?>) song.get("parts")).size(), "the LM with the rest");
        assertEquals("speech", catalogued("kokoro").get("kind"));
        assertEquals("PRESENT", catalogued("kokoro").get("state"));
        assertEquals("transcription", catalogued("whisper-base.en").get("kind"));
        assertEquals("transcription", catalogued("qwen3-asr-0.6b").get("kind"), "offered on a server too (#553)");
        assertEquals("transcription", catalogued("qwen3-asr-1.7b").get("kind"));
        assertEquals(Catalog.YUE2_LICENSE, catalogued("yue2").get("license"), "a licence is said as for chat");
        assertEquals(Catalog.YUE2_LICENSE, Json.object(call("POST", "/api/models/plan", "{\"id\": \"song:yue2-3b\"}").body())
                .get("license"));
        @SuppressWarnings("unchecked")
        var kinds = Json.list(Json.object(call("GET", "/api/catalogue", null).body()), "models").stream()
                .map(m -> ((Map<String, Object>) m).get("kind")).collect(java.util.stream.Collectors.toSet());
        assertEquals(java.util.Set.of("chat", "vision", "embedding", "rerank", "image", "song", "speech", "transcription", "video"),
                kinds, "the catalogue has no stems sets, which are got by reference; its reranker since #745, video since #1206");
        assertTrue(remote.downloads.isEmpty(), "listing downloads nothing");
    }

    /**
     * A set of each new kind downloads on the server by its id, alias or not, as a chat set does: one download of the
     * whole set (every part of an image or ACE-Step set with it), its progress the server's, and nothing here.
     */
    @SuppressWarnings("unchecked")
    @Test void aSetOfEachKindDownloadsOnTheServerByItsId() throws Exception {
        for (var e : NEW_KINDS.entrySet()) {
            String id = e.getValue();
            var stream = pullAsync(e.getKey());
            await(() -> remote.downloads.contains("POST " + id), "the download route for " + id);
            remote.downloading.put(id, new long[] {400, 1000});
            await(() -> {
                try {
                    var p = (Map<String, Object>) catalogued(id).get("progress");
                    return p != null && Long.valueOf(400).equals(p.get("setBytesDone"));
                } catch (Exception x) { throw new IllegalStateException(x); }
            }, "the listing's progress for " + id);
            assertEquals(true, catalogued(id).get("downloading"));
            remote.finish(id, null, null);
            String s = stream.get(10, TimeUnit.SECONDS);
            var start = event(s, "start");
            assertEquals(id, start.get("id"));
            assertEquals(remote.url(), start.get("server"));
            assertTrue(events(s, "progress").stream().anyMatch(p -> Long.valueOf(400).equals(p.get("setBytesDone"))
                    && Long.valueOf(1000).equals(p.get("setBytesTotal"))), s);
            assertEquals(id, event(s, "done").get("id"));
            assertEquals("PRESENT", catalogued(id).get("state"), id);
        }
        assertEquals(NEW_KINDS.values().stream().map(id -> "POST " + id).sorted().toList(),
                remote.downloads.stream().sorted().toList(), "each once, by its id, to the server");
        assertFalse(Files.exists(dir.resolve("hub")) && Files.list(dir.resolve("hub")).findAny().isPresent(), "nothing here");
    }

    /** The server's refusals of a set of each new kind map as a chat set's do, naming the server. */
    @Test void theServersRefusalsOfEachKindNameIt() throws Exception {
        String access = ServerDownloads.SERVER_ACCESS;
        Map<String, String> reasons = Map.of(
                "{\"error\": {\"message\": \"needs 9 GB more\", \"code\": \"insufficient_disk\"}}", "DISK_SPACE",
                "{\"error\": {\"message\": \"no such repo\", \"code\": \"model_not_found\"}}", "NOT_FOUND",
                "{\"error\": {\"message\": \"access denied (HTTP 401)\", \"code\": \"hub_access_denied\"}}", access,
                "{\"error\": {\"message\": \"nothing here runs it\", \"param\": \"model\", "
                        + "\"code\": \"model_not_supported\"}}", "REFUSED");
        Map<String, Integer> statuses = Map.of("DISK_SPACE", 409, "NOT_FOUND", 404, access, 502, "REFUSED", 400);
        for (String name : NEW_KINDS.keySet())
            for (var r : reasons.entrySet()) {
                remote.downloadStatus = statuses.get(r.getValue());
                remote.downloadBody = r.getKey();
                var e = event(pullAsync(name).get(10, TimeUnit.SECONDS), "error");
                assertEquals(r.getValue(), e.get("reason"), name + ": " + e);
                assertEquals(NEW_KINDS.get(name), e.get("id"));
                assertTrue(((String) e.get("message")).startsWith("The server (" + remote.url() + "): "), e.toString());
            }
        // a key the server refuses is the server's failure, for these as for chat
        remote.downloadStatus = 403;
        remote.downloadBody = "{\"error\": {\"message\": \"Forbidden\", \"code\": \"forbidden\"}}";
        assertEquals("SERVER", event(pullAsync("image:flux2-klein").get(10, TimeUnit.SECONDS), "error").get("reason"));
        // a server that doesn't download on request refuses them before anything is asked
        remote.downloads.clear();
        remote.health = "{\"status\": \"ok\", \"downloads\": false}";
        for (String name : NEW_KINDS.keySet()) {
            var r = call("POST", "/api/models/pull", Json.write(Json.obj("id", name)));
            assertEquals(409, r.statusCode(), name);
            assertEquals(Features.OFF_CODE, Json.object(r.body()).get("code"));
        }
        assertTrue(remote.downloads.isEmpty(), "nothing reached the server");
    }

    /** Cancel stops a set of a new kind on the server by its id, as a chat set's. */
    @Test void cancelStopsASetOfANewKindOnTheServer() throws Exception {
        var stream = pullAsync("song:acestep-turbo-lm4b");
        await(() -> remote.downloads.contains("POST ace-step"), "the download route");
        assertEquals(Json.obj("cancelled", true),
                Json.object(call("POST", "/api/models/pull/cancel", "{\"id\": \"song:acestep-turbo-lm4b\"}").body()));
        assertFalse(events(stream.get(10, TimeUnit.SECONDS), "cancelled").isEmpty());
        assertEquals(List.of("POST ace-step", "DELETE ace-step"), remote.downloads);
    }

    /** The plan says what is known here (licence, gated) and leaves the size and room to the server. */
    @Test void thePlanLeavesTheRoomToTheServer() throws Exception {
        var plan = Json.object(call("POST", "/api/models/plan", "{\"id\": \"qwen3-4b\"}").body());
        assertEquals("qwen3-4b", plan.get("id"));
        assertEquals(-1L, plan.get("freeBytes"));
        assertEquals(remote.url(), plan.get("server"));
        assertTrue(remote.downloads.isEmpty(), "a plan downloads nothing");
    }
}
