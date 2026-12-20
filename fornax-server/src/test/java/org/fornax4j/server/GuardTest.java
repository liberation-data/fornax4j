package org.fornax4j.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Who may call the server: not a DNS-rebound name (a foreign Host) while it is on loopback, not a web page (an Origin)
 * unless its origin is allowed, and with an API key, only what carries it. Requests are written by hand: Java's
 * HttpClient won't send another Host.
 */
class GuardTest {
    static final String CHAT = "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";
    private final StubEngines engines = new StubEngines();
    private FornaxServer server;

    FornaxServer start(FornaxServer.Builder b) throws IOException {
        server = b.port(0).engines(engines).log(s -> {}).build().start();
        return server;
    }

    @AfterEach void stop() { if (server != null) server.close(); }

    /** The status line, headers and body of a request written as it is given: method, path, then header lines. */
    String send(String method, String path, String body, String... headers) throws IOException {
        return send(server.port(), method, path, body, headers);
    }

    /** {@link #send} to the server on {@code port}: for other tests that need a header Java's HttpClient won't send. */
    static String send(int port, String method, String path, String body, String... headers) throws IOException {
        return send(InetAddress.getLoopbackAddress(), port, method, path, body, headers);
    }

    /** {@link #send} to the server on {@code port} at {@code address}. */
    static String send(InetAddress address, int port, String method, String path, String body, String... headers)
            throws IOException {
        try (Socket s = new Socket(address, port)) {
            StringBuilder req = new StringBuilder(method + " " + path + " HTTP/1.1\r\n");
            for (String h : headers) req.append(h).append("\r\n");
            byte[] b = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            req.append("Content-Length: ").append(b.length).append("\r\nConnection: close\r\n\r\n");
            OutputStream out = s.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.UTF_8));
            out.write(b);
            out.flush();
            InputStream in = s.getInputStream();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    String host() { return "Host: 127.0.0.1:" + server.port(); }

    static int status(String reply) { return Integer.parseInt(reply.substring(9, 12)); }

    static String header(String reply, String name) {
        for (String line : reply.substring(0, reply.indexOf("\r\n\r\n")).split("\r\n"))
            if (line.toLowerCase(Locale.ROOT).startsWith(name.toLowerCase(Locale.ROOT) + ":")) return line.substring(name.length() + 1).strip();
        return null;
    }

    /**
     * Who an admitted request is for (#1130): its key's caller, the same for the same key and another for another, and
     * opaque; none for a refused request, or for any request to a server without keys, whose callers are one.
     */
    @Test void aRequestIsForItsKeysCaller() {
        var keyed = new Guard(false, java.util.Set.of(), () -> KeySet.of(ApiKeys.digest("sk-one"), List.of()));
        var open = new Guard(false, java.util.Set.of(), null);
        java.util.function.Function<String, com.sun.net.httpserver.Headers> bearer = k -> {
            var h = new com.sun.net.httpserver.Headers();
            if (k != null) h.add("Authorization", "Bearer " + k);
            return h;
        };
        var one = keyed.check(bearer.apply("sk-one"), 0, false);
        assertNull(one.refusal());
        assertNotNull(one.caller());
        assertSame(one.caller(), keyed.check(bearer.apply("sk-one"), 0, false).caller(), "the same key, the same caller");
        assertSame(one.caller(), Guard.caller("sk-one"));
        assertNotSame(one.caller(), Guard.caller("sk-two"), "another key, another caller");
        assertFalse(one.caller().toString().contains("sk-one"));
        assertNull(keyed.check(bearer.apply("sk-wrong"), 0, false).caller(), "refused: no one");
        assertNull(keyed.check(bearer.apply(null), 0, false).caller());
        assertNull(open.check(bearer.apply("sk-one"), 0, false).caller(), "no keys: one caller, bound as none");
        assertNull(open.check(bearer.apply(null), 0, false).caller());
    }

    @Test void itsOwnLoopbackNamesAreServed() throws Exception {
        start(FornaxServer.builder());
        for (String h : List.of(host(), "Host: localhost:" + server.port(), "Host: LOCALHOST:" + server.port(), "Host: [::1]:" + server.port()))
            assertEquals(200, status(send("POST", "/v1/chat/completions", CHAT, h)), h);
    }

    @Test void anyAddressIn127IsLoopbackToo() throws Exception {
        start(FornaxServer.builder());
        int p = server.port();
        for (String h : List.of("Host: 127.0.0.2:" + p, "Host: 127.255.255.254:" + p, "Host: 127.1.2.3:" + p))
            assertEquals(200, status(send("POST", "/v1/chat/completions", CHAT, h)), h);
        for (String h : List.of("Host: 127.256.0.1:" + p, "Host: 127.0.0.01x:" + p, "Host: 1127.0.0.1:" + p, "Host: 127.0.0.1.5:" + p))
            assertEquals(403, status(send("POST", "/v1/chat/completions", CHAT, h)), h);
    }

    @Test void aRebindingHostIsRefused() throws Exception {
        start(FornaxServer.builder());
        int p = server.port();
        for (String h : List.of("Host: attacker.example:" + p, "Host: 127.0.0.1", "Host: 127.0.0.1:1", "Host: 127.0.0.1.attacker.example:" + p,
                "Host: 0.0.0.0:" + p, "Host: 127.1:" + p, "Host: localhost.:" + p, "Host: :" + p, "Host:")) {
            String reply = send("POST", "/v1/chat/completions", CHAT, h);
            assertEquals(403, status(reply), h + ": " + reply);
            assertTrue(reply.contains("wrong Host"), reply);
            assertTrue(reply.contains("\"permission_error\""), reply);
        }
        assertEquals(403, status(send("GET", "/v1/models", null, "Host: attacker.example:" + p)));
        // No Host, or two: newer JDKs' HttpServer answer such an HTTP/1.1 request themselves (a 400) before any
        // handler runs; ours answers 403. Either way it's refused, and nothing reaches a model (checked below).
        // These two go bodiless: the JDK answers them without reading a body, and one left unread resets the connection.
        String none = send("POST", "/v1/chat/completions", null);
        assertTrue(status(none) >= 400 && status(none) < 500, "no Host at all: " + none);
        String two = send("POST", "/v1/chat/completions", null, host(), "Host: attacker.example:" + p);   // the JDK may refuse it first, as above
        assertTrue(status(two) >= 400 && status(two) < 500, "two Hosts: " + two);
        assertEquals(403, status(send("DELETE", "/v1/nothing", null, "Host: attacker.example:" + p)), "before routing");
        assertTrue(engines.requests.isEmpty(), "nothing reached a model");
    }

    /** A refused request's body is read before the 403, so the reply arrives rather than a reset; every time. */
    @Test void aRefusedRequestGetsItsReplyNotAReset() throws Exception {
        start(FornaxServer.builder());
        String body = "{\"messages\": [{\"role\": \"user\", \"content\": \"" + "a".repeat(FornaxServer.DRAIN_BYTES - 100) + "\"}]}";
        for (int i = 0; i < 50; i++) {
            String reply = send("POST", "/v1/chat/completions", body, host(), "Origin: https://evil.example", "Content-Type: text/plain");
            assertEquals(403, status(reply), "try " + i);
            assertNull(header(reply, "Connection"), "the connection may stay open: the body was all read");
        }
        assertTrue(engines.requests.isEmpty());
    }

    /** Past the drain, the 403 says the connection closes; a client still sending may then see a reset instead. */
    @Test void aRefusedBodyPastTheDrainClosesTheConnection() throws Exception {
        start(FornaxServer.builder());
        int replies = 0;
        for (int i = 0; i < 20; i++) {
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                s.setSoTimeout(5000);
                OutputStream out = s.getOutputStream();
                int length = FornaxServer.DRAIN_BYTES * 2;   // more than the drain: all of it sent, as a real client would
                out.write(("POST /v1/chat/completions HTTP/1.1\r\n" + host() + "\r\nOrigin: https://evil.example\r\nContent-Length: "
                        + length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(new byte[length]);
                out.flush();
                String reply = new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertEquals(403, status(reply), reply);
                assertEquals("close", header(reply, "Connection"));
                replies++;
            } catch (java.net.SocketException reset) { /* accepted past the drain */ }
        }
        assertTrue(replies > 0, "the 403 arrived at least once in 20");
        assertTrue(engines.requests.isEmpty());
    }

    @Test void onIpv6LoopbackItsOwnUrlIsServed() throws Exception {
        try { start(FornaxServer.builder().host("::1")); }
        catch (IOException e) { org.junit.jupiter.api.Assumptions.abort("no IPv6 loopback here: " + e); }
        var r = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(server.url() + "/models")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), server.url() + ": " + r.body());
    }

    /**
     * Sent to an address of this machine's other than loopback, where only a socket on all addresses listens: on
     * macOS (where Java's server sockets reuse addresses) another test's server on 127.0.0.1 may have the same port,
     * and a request to loopback goes to it (#649).
     */
    @Test void onAnotherAddressAnyHostIsServed() throws Exception {
        InetAddress lan = lanAddress();
        assumeTrue(lan != null, "this machine has no address but loopback");
        start(FornaxServer.builder().host("0.0.0.0"));
        assertEquals(200, status(send(lan, server.port(), "POST", "/v1/chat/completions", CHAT, "Host: fornax.lan:" + server.port())));
        assertEquals(1, engines.requests.size(), "this test's server answered");
    }

    /** An IPv4 address of this machine's, on an interface that is up, other than loopback; null if it has none. */
    static InetAddress lanAddress() throws SocketException {
        return NetworkInterface.networkInterfaces().filter(GuardTest::isUp)
                .flatMap(NetworkInterface::inetAddresses)
                .filter(a -> a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress())
                .findFirst().orElse(null);
    }

    private static boolean isUp(NetworkInterface i) {
        try { return i.isUp(); } catch (SocketException e) { return false; }
    }

    @Test void aWebPagesRequestIsRefused() throws Exception {
        start(FornaxServer.builder());
        // a "simple" POST a page can send with no preflight: text/plain, from another origin
        String reply = send("POST", "/v1/chat/completions", CHAT, host(), "Origin: https://evil.example", "Content-Type: text/plain");
        assertEquals(403, status(reply));
        assertTrue(reply.contains("--cors"), reply);
        assertFalse(reply.contains("evil.example"), "what was sent isn't repeated");
        assertNull(header(reply, "Access-Control-Allow-Origin"));
        for (String o : List.of("Origin: null", "Origin:", "Origin: http://localhost:" + server.port()))
            assertEquals(403, status(send("POST", "/v1/chat/completions", CHAT, host(), o)), o);
        assertEquals(403, status(send("OPTIONS", "/v1/chat/completions", null, host(), "Origin: https://evil.example",
                "Access-Control-Request-Method: POST")), "no preflight answer either");
        assertTrue(engines.requests.isEmpty());
    }

    @Test void anAllowedOriginGetsCorsHeadersAndItsPreflightAnswered() throws Exception {
        start(FornaxServer.builder().corsOrigin("https://app.example/"));
        String pre = send("OPTIONS", "/v1/chat/completions", null, host(), "Origin: https://app.example",
                "Access-Control-Request-Method: POST", "Access-Control-Request-Headers: authorization, content-type, x-stainless-os");
        assertEquals(204, status(pre), pre);
        assertEquals("https://app.example", header(pre, "Access-Control-Allow-Origin"));
        assertTrue(header(pre, "Access-Control-Allow-Methods").contains("POST"));
        assertEquals("authorization, content-type, x-stainless-os", header(pre, "Access-Control-Allow-Headers"));
        // DELETE /v1/models/{id}/pin is a method a page can't send without the preflight allowing it
        String unpin = send("OPTIONS", "/v1/models/qwen3-4b/pin", null, host(), "Origin: https://app.example",
                "Access-Control-Request-Method: DELETE");
        assertEquals(204, status(unpin), unpin);
        assertTrue(header(unpin, "Access-Control-Allow-Methods").contains("DELETE"), unpin);
        String reply = send("POST", "/v1/chat/completions", CHAT, host(), "Origin: https://app.example");
        assertEquals(200, status(reply));
        assertEquals("https://app.example", header(reply, "Access-Control-Allow-Origin"));
        assertEquals("Origin", header(reply, "Vary"));
        // another origin, and two Origins, are still refused
        assertEquals(403, status(send("POST", "/v1/chat/completions", CHAT, host(), "Origin: https://other.example")));
        assertEquals(403, status(send("POST", "/v1/chat/completions", CHAT, host(), "Origin: https://app.example", "Origin: https://other.example")));
    }

    @Test void anyOriginWithAStar() throws Exception {
        start(FornaxServer.builder().corsOrigin("*"));
        String reply = send("GET", "/v1/models", null, host(), "Origin: https://anywhere.example");
        assertEquals(200, status(reply));
        assertEquals("https://anywhere.example", header(reply, "Access-Control-Allow-Origin"));
    }

    @Test void anApiKeyIsRequiredWhenSet() throws Exception {
        String key = "sk-fornax-0123456789abcdef";
        start(FornaxServer.builder().apiKey(key).corsOrigin("https://app.example"));
        for (String auth : List.of("", "Authorization: Bearer wrong", "Authorization: Bearer " + key.substring(0, 10),
                "Authorization: Bearer ", "Authorization: Basic " + key, "Authorization: " + key)) {
            String[] headers = auth.isEmpty() ? new String[]{host()} : new String[]{host(), auth};
            String reply = send("POST", "/v1/chat/completions", CHAT, headers);
            assertEquals(401, status(reply), auth + ": " + reply);
            assertTrue(reply.contains("\"invalid_api_key\""), reply);
            assertFalse(reply.contains(key), "the key isn't repeated");
        }
        assertEquals(401, status(send("GET", "/v1/models", null, host())));
        assertEquals(401, status(send("GET", "/health", null, host())));
        assertEquals(200, status(send("POST", "/v1/chat/completions", CHAT, host(), "Authorization: Bearer " + key)));
        assertEquals(200, status(send("POST", "/v1/chat/completions", CHAT, host(), "Authorization: bearer " + key)));
        // a preflight carries no credentials, so it needs none; the request after it does
        assertEquals(204, status(send("OPTIONS", "/v1/chat/completions", null, host(), "Origin: https://app.example",
                "Access-Control-Request-Method: POST")));
        String refused = send("POST", "/v1/chat/completions", CHAT, host(), "Origin: https://app.example");
        assertEquals(401, status(refused));
        assertEquals("https://app.example", header(refused, "Access-Control-Allow-Origin"), "the page can read why");
        assertEquals(1 + 1, engines.requests.size());
    }

    /** The key as given is stripped, and a blank one is no key, as before it was held as a {@code Secret} (#886). */
    @Test void anApiKeyIsStrippedAndABlankOneIsNone() throws Exception {
        start(FornaxServer.builder().apiKey(" \tk \n"));
        assertEquals(200, status(send("GET", "/v1/models", null, host(), "Authorization: Bearer k")));
        assertEquals(401, status(send("GET", "/v1/models", null, host(), "Authorization: Bearer kk")));
        server.close();
        start(FornaxServer.builder().apiKey(" \t"));
        assertEquals(200, status(send("GET", "/v1/models", null, host())));
    }

    @Test void theHostIsCheckedBeforeTheKey() throws Exception {
        start(FornaxServer.builder().apiKey("k"));
        assertEquals(403, status(send("POST", "/v1/chat/completions", CHAT, "Host: attacker.example:" + server.port(), "Authorization: Bearer k")));
    }
}
