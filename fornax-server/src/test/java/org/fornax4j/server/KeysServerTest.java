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
        assertTrue(lines.get(0).matches("POST /v1/chat/completions 200 \\d+\\.\\d\\ds key=laptop"), lines.get(0));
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
        assertTrue(chatLines(1).getFirst().matches("POST /v1/chat/completions 200 \\d+\\.\\d\\ds"), chatLines(1).toString());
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

    HttpResponse<String> embed(String key, String priority) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(server.url() + "/embeddings")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"input\": \"a\"}"));
        if (key != null) b.header("Authorization", "Bearer " + key);
        if (priority != null) b.header("X-Fornax-Priority", priority);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * A key's class is its requests' default (#940): a request that sends no {@code X-Fornax-Priority} runs at it, one
     * that sends one runs at its own instead; either way a call's own kind's class is never raised (an embedding is
     * interactive, so a live key's embeddings stay interactive). A key without one, as before. Changed in the file, it
     * holds from the server's next look.
     */
    @Test void aKeysPriorityIsItsRequestsDefaultAndARequestsOwnWins() throws Exception {
        Path f = dir.resolve("keys");
        String indexer = ApiKeys.create(f, "indexer", org.fornax4j.api.Priority.BATCH).reveal();
        String voice = ApiKeys.create(f, "voice", org.fornax4j.api.Priority.LIVE).reveal();
        String plain = ApiKeys.add(f, "plain");
        start(FornaxServer.builder().keysFile(f));
        var at = new java.util.LinkedHashMap<String, org.fornax4j.api.Priority>();
        String[][] asked = {
                {indexer, null}, {indexer, "interactive"}, {indexer, "background"},
                {voice, null}, {voice, "batch"}, {plain, null}, {plain, "batch"}};
        for (String[] a : asked) {
            engines.embedClasses.clear();
            assertEquals(200, embed(a[0], a[1]).statusCode());
            at.put((a[0].equals(indexer) ? "indexer" : a[0].equals(voice) ? "voice" : "plain") + "/" + a[1],
                    engines.embedClasses.getFirst());
        }
        var expected = new java.util.LinkedHashMap<String, org.fornax4j.api.Priority>();
        expected.put("indexer/null", org.fornax4j.api.Priority.BATCH);   // the key's
        expected.put("indexer/interactive", org.fornax4j.api.Priority.INTERACTIVE);   // the request's own, over the key's
        expected.put("indexer/background", org.fornax4j.api.Priority.BACKGROUND);
        expected.put("voice/null", org.fornax4j.api.Priority.INTERACTIVE);   // live raises nothing: an embedding's own
        expected.put("voice/batch", org.fornax4j.api.Priority.BATCH);
        expected.put("plain/null", org.fornax4j.api.Priority.INTERACTIVE);   // none: as before
        expected.put("plain/batch", org.fornax4j.api.Priority.BATCH);
        assertEquals(expected, at);

        ApiKeys.setPriority(f, "plain", org.fornax4j.api.Priority.BATCH);
        ApiKeys.setPriority(f, "indexer", null);
        waitForALook();
        engines.embedClasses.clear();
        assertEquals(200, embed(plain, null).statusCode());
        assertEquals(200, embed(indexer, null).statusCode());
        assertEquals(List.of(org.fornax4j.api.Priority.BATCH, org.fornax4j.api.Priority.INTERACTIVE), engines.embedClasses,
                "changed while it runs, from the next look");
        assertNeverLogged(logged, indexer, voice, plain);
    }
}
