package org.fornax4j.hub;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.fornax4j.http.TestHttpServers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** {@link RepoIndex}'s redirects: the Hub's own (a renamed repo) keep the token; one to another host doesn't get it. */
class RepoIndexTest {
    static final String LISTING = "{\"sha\":\"" + "a".repeat(40) + "\",\"siblings\":[{\"rfilename\":\"m.gguf\",\"size\":3}]}";
    HttpServer hub, other;
    final List<String> hubAuth = new CopyOnWriteArrayList<>(), otherAuth = new CopyOnWriteArrayList<>();

    @BeforeEach void start() throws IOException {
        InetSocketAddress any = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
        hub = TestHttpServers.create(any);
        other = TestHttpServers.create(any);
        hub.createContext("/", x -> {
            String path = x.getRequestURI().getPath();
            hubAuth.add(path + " " + x.getRequestHeaders().getFirst("Authorization"));
            if (path.startsWith("/api/models/old/Name/")) redirect(x, "/api/models/new/Name/revision/main?blobs=true");
            else if (path.startsWith("/api/models/away/Name/")) redirect(x, "http://127.0.0.1:" + other.getAddress().getPort() + "/listing");
            else send(x, 200, LISTING);
        });
        other.createContext("/", x -> {
            String auth = x.getRequestHeaders().getFirst("Authorization");
            if (auth != null) otherAuth.add(auth);
            send(x, 200, LISTING);
        });
        hub.start();
        other.start();
    }

    @AfterEach void stop() { TestHttpServers.stop(hub); TestHttpServers.stop(other); }

    static void redirect(HttpExchange x, String to) throws IOException {
        x.getResponseHeaders().set("Location", to);
        x.sendResponseHeaders(307, -1);
        x.close();
    }

    static void send(HttpExchange x, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(code, b.length);
        x.getResponseBody().write(b);
        x.close();
    }

    RepoIndex index() { return new RepoIndex(URI.create("http://127.0.0.1:" + hub.getAddress().getPort()), "hf_secret"); }

    @Test void theEndpointsPasswordIsInNoMessage() {
        String password = "pa55-in-the-endpoint";
        var index = new RepoIndex(URI.create("http://someone:" + password + "@127.0.0.1:" + hub.getAddress().getPort() + "/"), null);
        hub.createContext("/api/models/no/Such/", x -> send(x, 404, ""));
        var e = assertThrows(HubException.class, () -> index.info("no/Such", "main"));
        assertFalse(e.getMessage().contains(password), e.getMessage());
        assertTrue(e.getMessage().contains("http://127.0.0.1:"), e.getMessage());
        assertEquals(URI.create("https://hub.example:8443/m"), RepoIndex.endpoint("https://a:" + password + "@hub.example:8443/m/"));
        assertEquals(URI.create("https://hub_x"), RepoIndex.endpoint("https://a:" + password + "@hub_x"));   // a host Java's URI can't parse
        var bad = assertThrows(IllegalArgumentException.class, () -> RepoIndex.endpoint("https://a:" + password + "@hub example"));
        assertFalse(bad.getMessage().contains(password), bad.getMessage());
        for (String opaque : List.of("someone:" + password + "@hub.example", "https:someone:" + password + "@hub.example")) {   // no "//"
            bad = assertThrows(IllegalArgumentException.class, () -> RepoIndex.endpoint(opaque), opaque);
            assertFalse(bad.getMessage().contains(password), bad.getMessage());
        }
        assertEquals(URI.create("https://huggingface.co"), RepoIndex.endpoint(" "));
    }

    /**
     * A password with a '/', '?' or '#' in it, not percent-encoded, ends the authority early: what follows, password
     * and all, would be the path, query or fragment, so such an address is refused, not kept with the password in it.
     */
    @Test void aPasswordThatEndsTheAuthorityEarlyIsRefused() {
        String password = "pa55-in-the-endpoint";
        for (String cut : List.of("/", "?", "#")) {
            for (String bad : List.of("https://someone:ab" + cut + password + "@hub.example", "https://someone:123" + cut + password + "@hub.example")) {
                var e = assertThrows(IllegalArgumentException.class, () -> RepoIndex.endpoint(bad), bad);
                assertFalse(e.getMessage().contains(password), e.getMessage());
                e = assertThrows(IllegalArgumentException.class, () -> RepoIndex.endpoint(URI.create(bad)), bad);
                assertFalse(e.getMessage().contains(password), e.getMessage());
            }
        }
    }

    /**
     * HF_ENDPOINT's refusal says what is wrong with it, as {@link RepoIndex#endpoint(URI)}'s does, and repeats none of it:
     * the percent-encoding hint reaches the setting's users, who are the ones with such a password.
     */
    @Test void theSettingsRefusalSaysWhy() {
        String password = "pa55-in-the-endpoint";
        for (String cut : List.of("/", "?", "#")) {
            var e = assertThrows(IllegalArgumentException.class, () -> RepoIndex.endpoint("https://someone:ab" + cut + password + "@hub.example"));
            assertEquals("HF_ENDPOINT has an @ after its host; percent-encode a /, ? or # in its password", e.getMessage());
        }
        for (String opaque : List.of("someone:" + password + "@hub.example", "https:someone:" + password + "@hub.example", "hub.example",
                "https://someone:" + password + "@/m", "https://someone:" + password + "@", "https://someone:" + password + "@:8443/m")) {   // the last three: no host after the @
            var e = assertThrows(IllegalArgumentException.class, () -> RepoIndex.endpoint(opaque), opaque);
            assertEquals("HF_ENDPOINT has no host; set it to a URL that starts with https://, such as https://huggingface.co", e.getMessage());
        }
        var noHost = assertThrows(IllegalArgumentException.class, () -> RepoIndex.endpoint(URI.create("https://someone:" + password + "@/m")));
        assertFalse(noHost.getMessage().contains(password), noHost.getMessage());
        var e = assertThrows(IllegalArgumentException.class, () -> RepoIndex.endpoint("https://a:" + password + "@hub example"));
        assertEquals("HF_ENDPOINT isn't a URL; set it to one such as https://huggingface.co", e.getMessage());
    }

    /** An index with an address that isn't usable is made; its listing refuses the address, without repeating it. */
    @Test void anUnusableEndpointIsRefusedByTheListingNotTheIndex() {
        String password = "pa55-in-the-endpoint";
        var index = new RepoIndex(URI.create("someone:" + password + "@hub.example"), "hf_secret");
        var e = assertThrows(IllegalArgumentException.class, () -> index.info("o/m", "main"));
        assertEquals("a Hub's URL has a host, as https://huggingface.co has", e.getMessage());
        var offline = assertThrows(HubException.class, () -> new RepoIndex(URI.create("someone:" + password + "@hub.example"), null, true).info("o/m", "main"));
        assertEquals(HubException.Reason.OFFLINE, offline.reason());
        assertEquals(List.of(), hubAuth);
    }

    @Test void aNameWithAControlCharacterIsLeftOut() throws IOException {
        hub.createContext("/api/models/odd/Name/", x -> send(x, 200, "{\"sha\":\"" + "a".repeat(40) + "\",\"siblings\":[{\"rfilename\":\"a b é.gguf\"},"
                + "{\"rfilename\":\"x\\u001b[2J.gguf\"},{\"rfilename\":\"x\\ny.gguf\"},{\"rfilename\":\"x\\u009b.gguf\"},{\"rfilename\":\"x\\u2028.gguf\"}]}"));
        assertEquals(List.of("a b é.gguf"), index().info("odd/Name", "main").files().stream().map(RepoIndex.RepoFile::path).toList());
    }

    /**
     * A card's licence is anyone's words: in a list, only its strings are the licence (an object or a null in it is no
     * licence's name), and {@code other} with a blank {@code license_name} is still {@code other}; any other shape is none.
     */
    @Test void aCardsOddLicenceIsReadAsWhatItStates() {
        assertEquals("mit, apache-2.0", RepoIndex.license(org.fornax4j.Json.parse(
                "{\"cardData\": {\"license\": [\"mit\", {\"a\": 1}, null, 3, [\"x\"], \" \", \"apache-2.0\"]}}")));
        assertNull(RepoIndex.license(org.fornax4j.Json.parse("{\"cardData\": {\"license\": [{\"a\": 1}, null]}}")));
        assertEquals("other", RepoIndex.license(org.fornax4j.Json.parse("{\"cardData\": {\"license\": \"other\", \"license_name\": \"  \"}}")));
        assertEquals("other", RepoIndex.license(org.fornax4j.Json.parse("{\"cardData\": {\"license\": \"other\", \"license_name\": {\"x\": 1}}}")));
        for (String odd : List.of("{\"cardData\": {\"license\": {\"name\": \"mit\"}}}", "{\"cardData\": {\"license\": 7}}",
                "{\"cardData\": \"license: mit\"}", "{\"cardData\": null}", "[1]", "\"mit\""))
            assertNull(RepoIndex.license(org.fornax4j.Json.parse(odd)), odd);
        assertNull(RepoIndex.license(null));
        // its words as written: the JSON it goes out in escapes them
        assertEquals("a\u0001\n\u2028b", RepoIndex.license(org.fornax4j.Json.parse("{\"cardData\": {\"license\": \"a\\u0001\\n\\u2028b\"}}")));
        assertFalse(RepoIndex.gated(org.fornax4j.Json.parse("{\"gated\": false}")));
        assertFalse(RepoIndex.gated(org.fornax4j.Json.parse("{\"gated\": null}")));
        assertFalse(RepoIndex.gated(org.fornax4j.Json.parse("[\"gated\"]")));
        assertTrue(RepoIndex.gated(org.fornax4j.Json.parse("{\"gated\": \"manual\"}")));
        assertTrue(RepoIndex.gated(org.fornax4j.Json.parse("{\"gated\": true}")));
    }

    @Test void aRenamedRepoIsFollowedWithTheToken() throws IOException {
        assertEquals("m.gguf", index().info("old/Name", "main").files().get(0).path());
        assertEquals(List.of("/api/models/old/Name/revision/main Bearer hf_secret", "/api/models/new/Name/revision/main Bearer hf_secret"), hubAuth);
    }

    @Test void theTokenDoesntFollowARedirectToAnotherHost() throws IOException {
        assertEquals("m.gguf", index().info("away/Name", "main").files().get(0).path());
        assertEquals(List.of(), otherAuth);
    }

    @Test void offlineSaysWhatToDoWithoutNamingACommand() {
        var e = assertThrows(HubException.class, () -> new RepoIndex(URI.create("http://127.0.0.1:1"), null, true).info("a/b", "main"));
        assertEquals(HubException.Reason.OFFLINE, e.reason());
        assertFalse(e.getMessage().contains("fornax "), e.getMessage());
    }

    /**
     * A Hub that can't be reached is named, with how this index is made offline, as a {@link HubException} of
     * {@code UNREACHABLE} whose cause is the connection's failure (#1274), never a bare ConnectException.
     */
    @Test void aHubItCantReachIsNamed() throws IOException {
        int port;
        try (var s = new java.net.ServerSocket(0)) { port = s.getLocalPort(); }   // closed again: nothing listens
        var e = assertThrows(HubException.class, () -> new RepoIndex(URI.create("http://127.0.0.1:" + port), null)
                .info("a/b", "main"));
        assertEquals(HubException.Reason.UNREACHABLE, e.reason());
        assertEquals("a/b", e.repo());
        assertInstanceOf(java.net.ConnectException.class, e.getCause());
        assertTrue(e.getMessage().startsWith("couldn't reach http://127.0.0.1:" + port + " ("), e.getMessage());
        assertTrue(e.getMessage().endsWith("). Check the network connection; with the app's index made offline, "
                + "Fornax4j uses only what is already downloaded."), e.getMessage());
    }

    /** A listing nested a million deep is refused as JSON is, not a StackOverflowError. */
    @Test void aDeeplyNestedListingIsRefused() {
        hub.createContext("/api/models/deep/Name/", x -> send(x, 200, "{\"siblings\":" + "[".repeat(1_000_000)));
        var e = assertThrows(IllegalArgumentException.class, () -> index().info("deep/Name", "main"));
        assertTrue(e.getMessage().contains("nested more than 128 levels deep"), e.getMessage());
    }

    /**
     * {@code LISTING} padded to {@code total} bytes ({@code ..., "pad": "xxx"}), sent 64 KiB at a time with status
     * {@code code} and counted in {@code served} as each write returns; the client closing the connection ends it.
     */
    static void sendPadded(HttpExchange x, int code, long total, AtomicLong served) throws IOException {
        byte[] head = (LISTING.substring(0, LISTING.length() - 1) + ",\"pad\":\"").getBytes(StandardCharsets.UTF_8);
        byte[] tail = "\"}".getBytes(StandardCharsets.UTF_8);
        byte[] pad = "x".repeat(64 << 10).getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(code, total);
        try (var out = x.getResponseBody()) {
            out.write(head);
            served.addAndGet(head.length);
            for (long left = total - head.length - tail.length; left > 0; ) {
                int n = (int) Math.min(pad.length, left);
                out.write(pad, 0, n);
                served.addAndGet(n);
                left -= n;
            }
            out.write(tail);
            served.addAndGet(tail.length);
        } catch (IOException gone) {
            // the client stopped reading and closed the connection
        } finally {
            x.close();
        }
    }

    @Test void aListingOverTheCapIsRefusedWithoutReadingItAll() {
        var served = new AtomicLong();
        hub.createContext("/api/models/huge/Name/", x -> sendPadded(x, 200, 256L << 20, served));
        var e = assertThrows(HubException.class, () -> index().info("huge/Name", "main"));
        assertEquals(HubException.Reason.PROTOCOL, e.reason());
        assertEquals("huge/Name: the Hub's file list is over 4 MiB, more than Fornax reads", e.getMessage());
        // the cap, plus at most the sockets' buffers: not the 256 MiB the Hub would send
        assertTrue(served.get() > RepoIndex.MAX_LISTING_BYTES && served.get() < RepoIndex.MAX_LISTING_BYTES + (16L << 20),
                "read past the cap: the Hub sent " + served.get() + " bytes");
    }

    @Test void aListingOfTheCapExactlyIsReadAndOneByteMoreIsNot() throws IOException {
        var served = new AtomicLong();
        hub.createContext("/api/models/full/Name/", x -> sendPadded(x, 200, RepoIndex.MAX_LISTING_BYTES, served));
        assertEquals("m.gguf", index().info("full/Name", "main").files().get(0).path());
        hub.createContext("/api/models/over/Name/", x -> sendPadded(x, 200, RepoIndex.MAX_LISTING_BYTES + 1L, served));
        assertEquals(HubException.Reason.PROTOCOL, assertThrows(HubException.class, () -> index().info("over/Name", "main")).reason());
    }

    @Test void neitherARedirectsNorARefusalsBodyIsRead() throws IOException {
        var redirected = new AtomicLong();
        hub.createContext("/api/models/moved/Name/", x -> {
            x.getResponseHeaders().set("Location", "/api/models/new/Name/revision/main?blobs=true");
            sendPadded(x, 307, 256L << 20, redirected);
        });
        assertEquals("m.gguf", index().info("moved/Name", "main").files().get(0).path());
        var refused = new AtomicLong();
        hub.createContext("/api/models/denied/Name/", x -> sendPadded(x, 403, 256L << 20, refused));
        assertEquals(HubException.Reason.ACCESS_DENIED, assertThrows(HubException.class, () -> index().info("denied/Name", "main")).reason());
        for (long served : List.of(redirected.get(), refused.get()))
            assertTrue(served < 16L << 20, "read a body it doesn't use: the Hub sent " + served + " bytes");
    }

    @Test void aCommitThatIsntOneIsRefused() {
        hub.createContext("/api/models/odd/Commit/", x -> send(x, 200, "{\"sha\":\"abc\\nfornax: done\",\"siblings\":[]}"));
        var e = assertThrows(HubException.class, () -> index().info("odd/Commit", "main"));
        assertEquals(HubException.Reason.PROTOCOL, e.reason());
        assertFalse(e.getMessage().contains("done"), e.getMessage());
    }

    /**
     * A GGUF's header is read from the start of the file with a {@code Range}, without downloading it: the Hub's own
     * address gets the token, the CDN it redirects to doesn't, and the read stops at the caller's key.
     */
    @Test void aGgufsHeaderIsReadWithARangeAndTheTokenGoesToTheHubAlone() throws IOException {
        byte[] gguf = GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L, "tokenizer.ggml.tokens",
                new String[] {"a", "b"});
        List<String> ranges = new CopyOnWriteArrayList<>();
        hub.createContext("/o/m/resolve/", x -> {
            hubAuth.add(x.getRequestURI().getRawPath() + " " + x.getRequestHeaders().getFirst("Authorization"));
            redirect(x, "http://127.0.0.1:" + other.getAddress().getPort() + "/blob");
        });
        other.createContext("/blob", x -> {
            ranges.add(x.getRequestHeaders().getFirst("Range"));
            if (x.getRequestHeaders().getFirst("Authorization") != null) otherAuth.add(x.getRequestHeaders().getFirst("Authorization"));
            x.sendResponseHeaders(206, gguf.length);
            x.getResponseBody().write(gguf);
            x.close();
        });
        String commit = "b".repeat(40);
        assertEquals(Optional.of(Map.of("general.architecture", "bert", "bert.pooling_type", 2L)),
                index().ggufMetadata("o/m", commit, "dir/m Q8.gguf", k -> k.startsWith("tokenizer.")));
        assertEquals(List.of("/o/m/resolve/" + commit + "/dir/m%20Q8.gguf Bearer hf_secret"), hubAuth);
        assertEquals(List.of(), otherAuth, "the CDN gets no token");
        assertEquals(List.of("bytes=0-" + (RepoIndex.MAX_HEADER_BYTES - 1)), ranges);
    }

    /**
     * A server that ignores the range and sends the whole file is read to the cap and no further; a header that goes on
     * past it gives nothing. A refusal is the Hub's, as for a listing, and offline nothing is asked.
     */
    @Test void aGgufsHeaderIsReadToTheCapAtMost() throws IOException {
        var served = new AtomicLong();
        hub.createContext("/big/m/resolve/", x -> sendPadded(x, 200, 256L << 20, served));   // not a GGUF at all, and huge
        assertEquals(Optional.empty(), index().ggufMetadata("big/m", "main", "m.gguf", k -> false));
        assertTrue(served.get() >= RepoIndex.MAX_HEADER_BYTES && served.get() < RepoIndex.MAX_HEADER_BYTES + (16L << 20),
                "read past the cap: the Hub sent " + served.get() + " bytes");
        byte[] longer = GgufHeaderTest.gguf("general.architecture", "qwen3", "general.description", "x".repeat(RepoIndex.MAX_HEADER_BYTES),
                "qwen3.pooling_type", 1L);
        hub.createContext("/long/m/resolve/", x -> {
            x.sendResponseHeaders(200, longer.length);
            x.getResponseBody().write(longer);
            x.close();
        });
        assertEquals(Optional.empty(), index().ggufMetadata("long/m", "main", "m.gguf", k -> k.startsWith("tokenizer.")),
                "the pooling type may be past the cap");
        hub.createContext("/gone/m/resolve/", x -> send(x, 404, ""));
        assertEquals(HubException.Reason.NOT_FOUND, assertThrows(HubException.class,
                () -> index().ggufMetadata("gone/m", "main", "m.gguf", k -> false)).reason());
        hubAuth.clear();
        assertEquals(HubException.Reason.OFFLINE, assertThrows(HubException.class, () -> new RepoIndex(
                URI.create("http://127.0.0.1:" + hub.getAddress().getPort()), null, true).ggufMetadata("o/m", "main", "m.gguf", k -> false)).reason());
        assertEquals(List.of(), hubAuth);
    }

    /** A CDN that never answers fails the header's read in time, as one that can't be reached does, never hanging it. */
    @Test void aGgufsHeaderThatNeverComesTimesOut() throws IOException {
        var released = new java.util.concurrent.CountDownLatch(1);
        hub.createContext("/slow/m/resolve/", x -> redirect(x, "http://127.0.0.1:" + other.getAddress().getPort() + "/never"));
        other.createContext("/never", x -> {
            try { released.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            x.close();
        });
        try {
            var e = assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> assertThrows(HubException.class,
                    () -> index().ggufMetadata("slow/m", "main", "m.gguf", k -> false, java.time.Duration.ofMillis(300))));
            assertTimedOut(e, "couldn't reach http://127.0.0.1:" + other.getAddress().getPort() + ", where http://127.0.0.1:"
                    + hub.getAddress().getPort() + " sent it (");   // the CDN, which didn't answer: not the Hub, which did
        } finally {
            released.countDown();
        }
    }

    /**
     * A body that trickles in a byte at a time fails the header's read in time too: the timeout bounds the read of the
     * bytes, not only the wait for the answer's headers, so a lookup that reads them is answered in bounded time.
     */
    @Test void aGgufsHeaderThatTricklesInTimesOut() throws IOException {
        var released = new java.util.concurrent.CountDownLatch(1);
        hub.createContext("/trickle/m/resolve/", x -> {
            x.sendResponseHeaders(206, RepoIndex.MAX_HEADER_BYTES);
            try {
                x.getResponseBody().write("GGUF".getBytes(StandardCharsets.US_ASCII));
                x.getResponseBody().flush();
                for (int i = 0; i < 1000 && !released.await(50, java.util.concurrent.TimeUnit.MILLISECONDS); i++) {
                    x.getResponseBody().write(0);
                    x.getResponseBody().flush();
                }
            } catch (InterruptedException | IOException e) {
                // the client gave up
            }
            x.close();
        });
        try {
            var e = assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> assertThrows(HubException.class,
                    () -> index().ggufMetadata("trickle/m", "main", "m.gguf", k -> false, java.time.Duration.ofMillis(500))));
            assertTimedOut(e, "couldn't reach http://127.0.0.1:" + hub.getAddress().getPort() + " (");
        } finally {
            released.countDown();
        }
    }

    /** A Hub or CDN that didn't answer in time: unreachable, said as {@code said}, with the client's timeout as the cause (#1274). */
    private static void assertTimedOut(HubException e, String said) {
        assertEquals(HubException.Reason.UNREACHABLE, e.reason(), e.getMessage());
        assertInstanceOf(java.net.http.HttpTimeoutException.class, e.getCause());
        assertTrue(e.getMessage().startsWith(said), e.getMessage());
    }

    /** A token that changes is read once for each listing, its redirects included, and the next listing sends the new one. */
    @Test void aTokenThatChangesIsReadOnceForEachRequest() throws IOException {
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        var index = new RepoIndex(RepoIndex.Endpoint.of(() -> URI.create("http://127.0.0.1:" + hub.getAddress().getPort()), RepoIndex.GO_OFFLINE_ENV),
                () -> new HubToken.Found("hf_" + asked.incrementAndGet(), null), null, HubHttp.defaultClient());
        index.info("old/Name", "main");
        index.info("old/Name", "main");
        assertEquals(List.of("/api/models/old/Name/revision/main Bearer hf_1", "/api/models/new/Name/revision/main Bearer hf_1",
                "/api/models/old/Name/revision/main Bearer hf_2", "/api/models/new/Name/revision/main Bearer hf_2"), hubAuth);
    }

    /** A card's base_model: one or a list, each owner/name; anything else passed over (#898). */
    @Test void baseModelsAreTheCardsReposOneOrAList() {
        assertEquals(List.of("Lightricks/LTX-2.5"), RepoIndex.baseModels(org.fornax4j.Json.parse(
                "{\"cardData\": {\"base_model\": \" Lightricks/LTX-2.5 \"}}")));
        assertEquals(List.of("a/b", "Lightricks/LTX-2.5"), RepoIndex.baseModels(org.fornax4j.Json.parse(
                "{\"cardData\": {\"base_model\": [\"a/b\", 3, null, \"no-slash\", \"x/y/z\", \"a/b\", \"Lightricks/LTX-2.5\"]}}")));
        assertEquals(List.of(), RepoIndex.baseModels(org.fornax4j.Json.parse("{\"cardData\": {}}")));
        assertEquals(List.of(), RepoIndex.baseModels(org.fornax4j.Json.parse("{}")));
        StringBuilder many = new StringBuilder("{\"cardData\": {\"base_model\": [");
        for (int i = 0; i < 40; i++) many.append(i == 0 ? "" : ",").append("\"o/m").append(i).append('"');
        assertEquals(RepoIndex.MAX_BASE_MODELS, RepoIndex.baseModels(org.fornax4j.Json.parse(many + "]}}")).size());
    }
}
