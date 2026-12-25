package org.fornax4j.hub;

import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HubHttpTest {
    private static final URI HUB = URI.create("https://huggingface.co");

    @Test void theTokenGoesToTheHubItself() {
        assertTrue(HubHttp.sendsToken(URI.create("https://huggingface.co/org/repo/resolve/main/a.gguf"), HUB));
        assertTrue(HubHttp.sendsToken(URI.create("HTTPS://HuggingFace.co/x"), HUB));
    }

    /** A found token prints as its kind and where it came from, never its value (#886). */
    @Test void aFoundTokenPrintsNoValue() {
        String token = "hf_" + "Abc123xyz789QRS";
        HubToken.Found found = HubToken.fixed("  " + token + " ", "HF_TOKEN").get();
        assertEquals(token, found.token().reveal(), "trimmed, as before");
        assertEquals("Found[token=hf_…[hidden], from=HF_TOKEN]", found.toString());
    }

    @Test void theTokenIsNotSentInTheClearOnARedirectToHttp() {
        assertFalse(HubHttp.sendsToken(URI.create("http://huggingface.co/org/repo/resolve/main/a.gguf"), HUB));
    }

    /** A refused address is made into a HubHttp, and refused again, with the same words, by a HEAD and a download. */
    @Test void aRefusedEndpointIsRefusedByEachRequest(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var refused = RepoIndex.Endpoint.of(() -> RepoIndex.endpoint("someone:pa55-in-the-endpoint@hub.example"), RepoIndex.GO_OFFLINE_ENV);
        var http = new HubHttp(refused, HubToken.fixed(null, null), HubHttp.defaultClient(), java.time.Duration.ofMillis(1));
        assertEquals("an unusable Hub URL", http.endpoint().toString());
        var source = new ModelSet.Source("o/m", "m.gguf", "main");
        for (org.junit.jupiter.api.function.Executable request : java.util.List.<org.junit.jupiter.api.function.Executable>of(
                () -> http.head(source, new HubHttp.Cancel()),
                () -> http.download(new HubHttp.RemoteFile(source, "0".repeat(40), "e", 1), dir.resolve("part"), b -> {}, new HubHttp.Cancel()))) {
            var e = assertThrows(IllegalArgumentException.class, request);
            assertEquals("HF_ENDPOINT has no host; set it to a URL that starts with https://, such as https://huggingface.co", e.getMessage());
        }
    }

    /**
     * A Hub that can't be reached is named, with how the hub is made offline (#1274): a HEAD at once, a download once
     * its tries are used up, each try a connection refused, as a dropped one is retried; one that comes back between
     * tries is downloaded from.
     */
    @Test void aHubItCantReachIsRetriedThenNamed(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        int port = closedPort();
        var endpoint = RepoIndex.Endpoint.of(() -> URI.create("http://127.0.0.1:" + port), RepoIndex.GO_OFFLINE_ENV);
        var http = new HubHttp(endpoint, HubToken.fixed(null, null), HubHttp.defaultClient(), java.time.Duration.ofMillis(1));
        var source = new ModelSet.Source("o/m", "m.bin", "main");
        var file = new HubHttp.RemoteFile(source, "0".repeat(40), "e", 5);
        String said = "couldn't reach http://127.0.0.1:" + port + " (";
        String advice = "). Check the network connection; with HF_HUB_OFFLINE=1, Fornax4j uses only what is already downloaded.";

        var head = assertThrows(HubException.class, () -> http.head(source, new HubHttp.Cancel()));
        assertEquals(HubException.Reason.UNREACHABLE, head.reason());
        assertInstanceOf(java.net.ConnectException.class, head.getCause());
        assertTrue(head.getMessage().startsWith(said) && head.getMessage().endsWith(advice), head.getMessage());

        var tries = new java.util.concurrent.atomic.AtomicInteger();   // each try says its bytes so far first
        var download = assertThrows(HubException.class, () -> http.download(file, dir.resolve("part"),
                b -> tries.incrementAndGet(), new HubHttp.Cancel()));
        assertEquals(5, tries.get(), "every try made before it is said");
        assertEquals(HubException.Reason.UNREACHABLE, download.reason());
        assertEquals("o/m", download.repo());
        assertInstanceOf(java.net.ConnectException.class, download.getCause());
        assertTrue(download.getMessage().startsWith(said) && download.getMessage().endsWith(advice), download.getMessage());

        // refused once, then there: the second try downloads it
        var back = new java.util.concurrent.atomic.AtomicReference<com.sun.net.httpserver.HttpServer>();
        var seen = new java.util.concurrent.atomic.AtomicInteger();
        try {
            http.download(file, dir.resolve("part"), b -> {
                if (seen.incrementAndGet() == 2) back.set(serving(port, "hello"));   // the second try's start
            }, new HubHttp.Cancel());
            assertEquals("hello", java.nio.file.Files.readString(dir.resolve("part")));
            assertTrue(seen.get() >= 2, "retried: " + seen);
        } finally {
            if (back.get() != null) back.get().stop(0);
        }
    }

    /**
     * A CDN the Hub redirects a download to, that can't be reached, is the one named, by its scheme, host and port
     * only (its address may hold a signature), as where the Hub sent it: not the Hub, which answered (#1274).
     */
    @Test void aCdnItCantReachIsNamedNotTheHub(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        int cdn = closedPort();
        var hub = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", x -> {
            x.getResponseHeaders().add("Location", "http://127.0.0.1:" + cdn + "/blob?X-Amz-Signature=s3cr3t");
            x.sendResponseHeaders(302, -1);
            x.close();
        });
        hub.start();
        try {
            String at = "http://127.0.0.1:" + hub.getAddress().getPort();
            var http = new HubHttp(RepoIndex.Endpoint.of(() -> URI.create(at), RepoIndex.GO_OFFLINE_ENV),
                    HubToken.fixed(null, null), HubHttp.defaultClient(), java.time.Duration.ofMillis(1));
            var file = new HubHttp.RemoteFile(new ModelSet.Source("o/m", "m.bin", "main"), "0".repeat(40), "e", 5);
            var e = assertThrows(HubException.class, () -> http.download(file, dir.resolve("part"), b -> {}, new HubHttp.Cancel()));
            assertEquals(HubException.Reason.UNREACHABLE, e.reason());
            assertTrue(e.getMessage().startsWith("couldn't reach http://127.0.0.1:" + cdn + ", where " + at + " sent it ("),
                    e.getMessage());
            assertFalse(e.getMessage().contains("s3cr3t") || e.getMessage().contains("/blob"), e.getMessage());
        } finally {
            hub.stop(0);
        }
    }

    private static int closedPort() throws java.io.IOException {
        try (var s = new java.net.ServerSocket(0)) { return s.getLocalPort(); }   // closed again: nothing listens
    }

    /** A server on {@code port} that answers every GET with {@code body}. */
    private static com.sun.net.httpserver.HttpServer serving(int port, String body) {
        try {
            var s = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", port), 0);
            s.createContext("/", x -> {
                byte[] b = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                x.sendResponseHeaders(200, b.length);
                try (var out = x.getResponseBody()) { out.write(b); }
            });
            s.start();
            return s;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test void theTokenIsNotSentToAnotherHostOrPort() {
        assertFalse(HubHttp.sendsToken(URI.create("https://cdn-lfs.huggingface.co/x"), HUB));
        assertFalse(HubHttp.sendsToken(URI.create("https://huggingface.co:8443/x"), HUB));
    }

    /**
     * A token that changes is read once for each request: every hop of a renamed repo's redirects sends the same one,
     * and a refusal names where the one it sent came from.
     */
    @Test void aRequestsRedirectsAllSendTheTokenItStartedWith() throws Exception {
        try (var fake = new FakeHub()) {
            fake.add("new/Repo", "a.gguf", 10, true);
            fake.gate("new/Repo");
            fake.rename("old/Repo", "new/Repo");
            var asked = new java.util.concurrent.atomic.AtomicInteger();
            java.util.function.Supplier<HubToken.Found> token = () -> asked.getAndIncrement() == 0
                    ? new HubToken.Found(fake.token, "the app's settings") : new HubToken.Found("hf_later", "the new settings");
            var http = new HubHttp(RepoIndex.Endpoint.of(fake::endpoint, RepoIndex.GO_OFFLINE_ENV), token, HubHttp.defaultClient(), java.time.Duration.ofMillis(1));
            var source = new ModelSet.Source("old/Repo", "a.gguf", "main");
            assertEquals(10, http.head(source, new HubHttp.Cancel()).size());
            var refused = assertThrows(HubException.class, () -> http.head(source, new HubHttp.Cancel()));
            assertTrue(refused.getMessage().contains("The token from the new settings was sent"), refused.getMessage());
            assertFalse(refused.getMessage().contains("hf_later"), refused.getMessage());
        }
    }
}
