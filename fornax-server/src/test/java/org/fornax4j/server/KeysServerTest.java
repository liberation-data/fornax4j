package org.fornax4j.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Named keys end to end, over HTTP: who gets in, what is logged, revoking while the server runs, and failing closed. */
class KeysServerTest {
    static final String CHAT = GuardTest.CHAT;
    @TempDir Path dir;
    final StubEngines engines = new StubEngines();
    final List<String> logged = new CopyOnWriteArrayList<>();
    final HttpClient http = HttpClient.newHttpClient();
    /** The keys file's clock, which {@link #waitForALook} moves on instead of sleeping. */
    final AtomicLong now = new AtomicLong(1_000_000_000_000L);
    FornaxServer server;

    FornaxServer start(FornaxServer.Builder b) throws Exception {
        server = b.port(0).engines(engines).log(logged::add).nanos(now::get).build().start();
        return server;
    }

    @AfterEach void stop() { if (server != null) server.close(); }

    HttpResponse<String> chat(String authorization) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(server.url() + "/chat/completions")).POST(HttpRequest.BodyPublishers.ofString(CHAT));
        if (authorization != null) b.header("Authorization", authorization);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Past the reload window, so the next request looks at the file again. */
    void waitForALook() { now.addAndGet(KeysFile.INTERVAL_NANOS); }

    /**
     * The request lines logged for the chat route, once there are {@code n}: a request's line is logged after its
     * response is sent, so the client can have the answer before the line is there.
     */
    List<String> chatLines(int n) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (true) {
            var lines = logged.stream().filter(l -> l.startsWith("POST /v1/chat/completions ")).toList();
            if (lines.size() >= n || System.nanoTime() > deadline) return lines;
            Thread.sleep(10);
        }
    }

    @Test void twoKeysWorkAndARevokedOneIsRefusedAfterTheNextLook() throws Exception {
        Path f = dir.resolve("keys");
        String laptop = ApiKeys.add(f, "laptop"), phone = ApiKeys.add(f, "phone");
        start(FornaxServer.builder().keysFile(f));
        assertTrue(logged.contains("API keys: 2 (laptop, phone)"), logged.toString());
        assertEquals(200, chat("Bearer " + laptop).statusCode());
        assertEquals(200, chat("Bearer " + phone).statusCode());
        assertEquals(401, chat("Bearer " + laptop + "x").statusCode());
        var lines = chatLines(3);
        assertTrue(lines.get(0).matches("POST /v1/chat/completions 200 \\d+\\.\\d\\ds interactive key=laptop"), lines.get(0));
        assertTrue(lines.get(1).endsWith(" key=phone"), lines.get(1));
        assertTrue(lines.get(2).startsWith("POST /v1/chat/completions 401 ") && !lines.get(2).contains("key="), lines.get(2));
        assertTrue(logged.contains("refused: invalid API key from 127.0.0.1"), logged.toString());

        ApiKeys.revoke(f, "laptop");
        waitForALook();
        var refused = chat("Bearer " + laptop);
        assertEquals(401, refused.statusCode());
        assertTrue(refused.body().contains("\"invalid_api_key\""), refused.body());
        assertEquals(200, chat("Bearer " + phone).statusCode());
        assertTrue(logged.contains("API keys: 1 (phone)"), logged.toString());
        assertTrue(chatLines(5).getLast().endsWith(" key=phone"));
        assertNeverLogged(logged, laptop, phone);
    }

    @Test void noKeysLogsAsBeforeAndTheApiKeyIsDefault() throws Exception {
        start(FornaxServer.builder());
        assertEquals(200, chat(null).statusCode());
        assertTrue(chatLines(1).getFirst().matches("POST /v1/chat/completions 200 \\d+\\.\\d\\ds interactive"), chatLines(1).toString());
        server.close();
        logged.clear();
        start(FornaxServer.builder().apiKey("sk-chosen"));
        assertEquals(200, chat("Bearer sk-chosen").statusCode());
        assertTrue(chatLines(1).getFirst().endsWith(" key=default"), chatLines(1).toString());
        assertEquals(401, chat(null).statusCode());
        assertNeverLogged(logged, "sk-chosen");
    }

    @Test void theApiKeyAndTheFileTogether() throws Exception {
        Path f = dir.resolve("keys");
        String laptop = ApiKeys.add(f, "laptop");
        start(FornaxServer.builder().apiKey("sk-chosen").keysFile(f));
        assertTrue(logged.contains("API keys: 2 (default, laptop)"), logged.toString());
        assertEquals(200, chat("Bearer sk-chosen").statusCode());
        assertEquals(200, chat("Bearer " + laptop).statusCode());
        assertEquals(401, chat("Bearer other").statusCode());
        assertEquals(List.of("default", "laptop"), chatLines(3).stream().limit(2).map(l -> l.substring(l.indexOf("key=") + 4)).toList());
    }

    @Test void anEmptyOrCommentsOnlyFileRefusesEveryRequest() throws Exception {
        for (String content : List.of("", "# no keys yet\n")) {
            Path f = KeysFileTest.write(dir.resolve("keys"), content);
            start(FornaxServer.builder().keysFile(f));
            for (String a : new String[]{null, "Bearer ", "Bearer x", "Bearer fxk_" + "A".repeat(43)})
                assertEquals(401, chat(a).statusCode(), content + ": " + a);
            assertTrue(engines.requests.isEmpty());
            server.close();
            server = null;
        }
    }

    @Test void aBadFileAtStartIsAnErrorAndNothingStarts() throws Exception {
        Path f = dir.resolve("keys");
        var e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().port(0).engines(engines).keysFile(f).build());
        assertEquals("the API keys file " + f + " doesn't exist", e.getMessage());
        Files.writeString(f, "laptop sha512:abc created=2026-12-06\n");
        e = assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().port(0).engines(engines).keysFile(f).build());
        assertTrue(e.getMessage().endsWith("an unknown hash tag (only sha256: is known)"), e.getMessage());
    }

    @Test void aFileThatTurnsBadIs503LoggedOnceAndRecovers() throws Exception {
        Path f = dir.resolve("keys");
        String laptop = ApiKeys.add(f, "laptop");
        String good = Files.readString(f);
        start(FornaxServer.builder().keysFile(f).corsOrigin("https://app.example"));
        Files.writeString(f, good.replace("sha256:", "sha3:"));
        waitForALook();
        for (int i = 0; i < 4; i++) {
            var r = chat("Bearer " + laptop);
            assertEquals(503, r.statusCode());
            assertTrue(r.body().contains("the server's API keys couldn't be read"), r.body());
            assertTrue(r.body().contains("\"server_error\""), r.body());
        }
        assertEquals(1, logged.stream().filter(l -> l.contains("is malformed")).count(), logged.toString());
        // a preflight still needs no key
        var pre = http.send(HttpRequest.newBuilder(URI.create(server.url() + "/chat/completions"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).header("Origin", "https://app.example")
                .header("Access-Control-Request-Method", "POST").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(204, pre.statusCode());
        Files.writeString(f, good);
        waitForALook();
        assertEquals(200, chat("Bearer " + laptop).statusCode());
        assertNeverLogged(logged, laptop);
    }

    /** A request under way when its key is revoked runs to its end: a stream isn't cut off by a revocation. */
    @Test void aStreamUnderWayOutlivesItsRevokedKey() throws Exception {
        Path f = dir.resolve("keys");
        String laptop = ApiKeys.add(f, "laptop");
        start(FornaxServer.builder().keysFile(f));
        engines.pieceDelayMillis = 500;
        var streaming = http.sendAsync(HttpRequest.newBuilder(URI.create(server.url() + "/chat/completions"))
                .header("Authorization", "Bearer " + laptop)
                .POST(HttpRequest.BodyPublishers.ofString("{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        Thread.sleep(200);
        ApiKeys.revoke(f, "laptop");
        waitForALook();
        engines.pieceDelayMillis = 0;
        assertEquals(401, chat("Bearer " + laptop).statusCode(), "refused now");
        var r = streaming.get();
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("[DONE]"), r.body());
    }

    /** No log line, for a success or a refusal, has the header, the token, any part of it, or its hash. */
    @Test void neitherTheTokenNorItsHashIsEverLogged() throws Exception {
        Path f = dir.resolve("keys");
        String laptop = ApiKeys.add(f, "laptop");
        start(FornaxServer.builder().keysFile(f));
        assertEquals(200, chat("Bearer " + laptop).statusCode());
        String wrong = "fxk_" + laptop.substring(4, 20) + "wrongwrongwrong";
        assertEquals(401, chat("Bearer " + wrong).statusCode());
        assertEquals(401, chat("bearer " + laptop.substring(0, 10)).statusCode());
        assertEquals(401, chat("Basic " + laptop).statusCode());
        assertFalse(logged.isEmpty());
        assertNeverLogged(logged, laptop, wrong);
    }

    // ---- a kept prompt belongs to its caller (#1130) ----

    /** A chat's cached_tokens with this authorization, streamed (from its include_usage chunk) or not. */
    long cached(String authorization, boolean stream) throws Exception {
        return cached(stream, "Authorization", authorization);
    }

    /** A chat's cached_tokens with these headers, name then value (none for a null value), streamed or not. */
    long cached(boolean stream, String... headers) throws Exception {
        String body = stream ? "{\"stream\": true, \"stream_options\": {\"include_usage\": true}, " + CHAT.substring(1) : CHAT;
        var b = HttpRequest.newBuilder(URI.create(server.url() + "/chat/completions")).POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) if (headers[i + 1] != null) b.header(headers[i], headers[i + 1]);
        var r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        Object reply = stream ? FornaxServerTest.events(r.body()).getLast() : org.fornax4j.Json.parse(r.body());
        return (Long) org.fornax4j.Json.get(reply, "usage", "prompt_tokens_details", "cached_tokens");
    }

    /**
     * The same prompt from two keys is read whole for the second, cached_tokens 0; from one key twice it is kept. So
     * on both reply shapes, and as two keys' chats interleave on one model: each key's caller is its own.
     */
    @Test void aKeptPromptIsReusedForItsOwnKeyAlone() throws Exception {
        Path f = dir.resolve("keys");
        String laptop = "Bearer " + ApiKeys.add(f, "laptop"), phone = "Bearer " + ApiKeys.add(f, "phone");
        start(FornaxServer.builder().keysFile(f));
        engines.keepsByCaller = true;
        for (boolean stream : new boolean[]{false, true}) {
            assertEquals(0, cached(phone, stream), "the other key's prompt, or none, kept before");
            assertEquals(7, cached(phone, stream), "one key twice: kept");
            assertEquals(0, cached(laptop, stream), "the same prompt from another key: read whole");
            assertEquals(7, cached(laptop, stream));
            assertEquals(0, cached(phone, stream), "interleaved: the other key's kept prompt isn't this one's");
            assertEquals(0, cached(laptop, stream));
        }
        // what the engine saw: a key of its own for each, the same each time, saying nothing of who it is
        var seen = engines.callers;
        assertNotEquals(seen.get(0), seen.get(2));
        assertSame(seen.get(0), seen.get(1));
        assertSame(seen.get(2), seen.get(3));
        for (Object k : seen) {
            assertInstanceOf(org.fornax4j.internal.CallScope.Key.class, k);
            assertFalse(k.toString().contains("laptop") || k.toString().contains("phone"), k.toString());
        }
    }

    /**
     * A server used by one key, or by none, has one caller, whose prompt is kept as before: a keyless server's requests
     * run with no caller bound at all, as an embedded runtime's calls do, whatever they send.
     */
    @Test void oneKeyOrNoneIsOneCaller() throws Exception {
        start(FornaxServer.builder().apiKey("sk-chosen"));
        engines.keepsByCaller = true;
        assertEquals(0, cached("Bearer sk-chosen", false));
        assertEquals(7, cached("Bearer sk-chosen", true));
        assertEquals(7, cached("Bearer sk-chosen", false));
        server.close();
        start(FornaxServer.builder());
        engines.callers.clear();
        assertEquals(0, cached(null, false), "the prompt kept was the key's: no caller isn't that one");
        assertEquals(7, cached("Bearer anything", true), "a keyless server's callers are one, whatever they send");
        assertEquals(7, cached(null, false));
        assertEquals(List.of("none", "none", "none"), engines.callers);
    }

    /** A plugin that names each request's caller by its X-Caller header, and supplies nothing else. */
    static final class Callers implements org.fornax4j.api.plugin.ServerPlugin {
        @Override public String name() { return "callers"; }
        @Override public void start(org.fornax4j.api.plugin.PluginContext context) {}
        @Override public void stop() {}
        @Override public java.util.Optional<org.fornax4j.api.plugin.Identifier> identifier() {
            return java.util.Optional.of(head -> head.header("x-caller") == null ? null
                    : org.fornax4j.api.plugin.Caller.of(head.header("x-caller")));
        }
    }

    /** cached_tokens of a chat for the caller {@code who} names, streamed or not. */
    long cachedFor(String who, boolean stream) throws Exception {
        return cached(stream, "X-Caller", who);
    }

    /**
     * With a plugin that identifies callers, the caller is the one it names (the access rules' caller, bound for the
     * request's work): two identified callers don't share a kept start, and one caller's is kept, on both reply shapes.
     */
    @Test void aKeptPromptIsReusedForItsOwnIdentifiedCallerAlone() throws Exception {
        start(FornaxServer.builder().plugin(new Callers(), new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0),
                java.util.Map.of()).callerFrom("callers"));
        engines.keepsByCaller = true;
        for (boolean stream : new boolean[]{false, true}) {
            String ada = stream ? "ada-streaming" : "ada", bob = stream ? "bob-streaming" : "bob";
            assertEquals(0, cachedFor(ada, stream));
            assertEquals(7, cachedFor(ada, stream), "one caller twice: kept");
            assertEquals(0, cachedFor(bob, stream), "another caller: read whole");
            assertEquals(7, cachedFor(bob, stream));
            assertEquals(0, cachedFor(ada, stream), "interleaved");
        }
        var seen = engines.callers;
        assertSame(seen.get(0), seen.get(1));
        assertNotSame(seen.get(0), seen.get(2));
        assertSame(org.fornax4j.internal.CallScope.of("caller", "ada"), seen.get(0), "the access rules' caller, as bound");
    }

    /**
     * With API keys as well as a plugin that identifies callers, the caller is still the one the plugin names, not the
     * key's: two named callers sending the same prompt with one key don't share a kept start, and one caller's is kept.
     */
    @Test void withKeysAndAnIdentifierAKeptPromptIsForTheNamedCaller() throws Exception {
        Path f = dir.resolve("keys");
        String shared = "Bearer " + ApiKeys.add(f, "laptop");
        start(FornaxServer.builder().keysFile(f).plugin(new Callers(),
                new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), java.util.Map.of()).callerFrom("callers"));
        engines.keepsByCaller = true;
        for (boolean stream : new boolean[]{false, true}) {
            String ada = stream ? "ada-streaming" : "ada", bob = stream ? "bob-streaming" : "bob";
            assertEquals(0, cached(stream, "Authorization", shared, "X-Caller", ada));
            assertEquals(7, cached(stream, "Authorization", shared, "X-Caller", ada), "one named caller twice: kept");
            assertEquals(0, cached(stream, "Authorization", shared, "X-Caller", bob), "another named caller, the same key: read whole");
            assertEquals(7, cached(stream, "Authorization", shared, "X-Caller", bob));
        }
        var seen = engines.callers;
        assertSame(org.fornax4j.internal.CallScope.of("caller", "ada"), seen.get(0), "the named caller, not the key's");
        assertNotSame(seen.get(0), seen.get(2));
    }

    /** A key revoked, and its name given again with a new key, is a new caller: its first chat reads its prompt whole. */
    @Test void aNameGivenANewKeyIsANewCaller() throws Exception {
        Path f = dir.resolve("keys");
        String old = "Bearer " + ApiKeys.add(f, "laptop");
        start(FornaxServer.builder().keysFile(f));
        engines.keepsByCaller = true;
        assertEquals(0, cached(old, false));
        assertEquals(7, cached(old, false));
        ApiKeys.revoke(f, "laptop");
        String renewed = "Bearer " + ApiKeys.add(f, "laptop");
        waitForALook();
        assertEquals(401, chat(old).statusCode());
        assertEquals(0, cached(renewed, false), "the same name, another key: read whole");
        assertEquals(7, cached(renewed, false));
    }

    static void assertNeverLogged(List<String> lines, String... tokens) {
        for (String line : lines) {
            assertFalse(line.contains("Bearer") || line.contains("bearer"), line);
            assertFalse(line.contains("fxk_"), line);
            assertFalse(line.contains("Authorization"), line);
            for (String t : tokens) {
                assertFalse(line.contains(t), line);
                assertFalse(line.contains(HexFormat.of().formatHex(ApiKeys.digest(t))), line);
                assertFalse(line.contains(t.substring(0, Math.min(t.length(), 8))) && t.length() > 8, line);
            }
        }
    }
}
