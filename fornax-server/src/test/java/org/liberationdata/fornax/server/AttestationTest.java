package org.liberationdata.fornax.server;

import com.sun.net.httpserver.Headers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.api.ModelFailedException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Answering a key holder's challenge ({@link Attestation}): the published vectors, Desk's five checks for a backend,
 * named keys, and the answer on every kind of response, refusals and streams included, while it never lets anyone in.
 * Requests are written by hand ({@link GuardTest#send}), as Java's HttpClient won't send two challenge headers or
 * another Host.
 */
class AttestationTest {
    // The guide's vectors. Recomputed outside Java, with Python's hmac and with openssl dgst -sha256 -mac HMAC, from
    // K = SHA-256 of the key's UTF-8 and the nonce bytes 0x00 to 0x0f.
    static final String NONCE = "AAECAwQFBgcICQoLDA0ODw";
    static final String KEY = "fxk_test";   // K = b8cc9f62f66bc25ef9a193f05f6415698a5677af06fb81f9efb0fa55f98c319c
    static final String CHALLENGE = NONCE + ".YDLHsHeuoVeCMhzX3yG8YehDnNrZrN9SNkYtIvMdydY";
    static final String ANSWER = "R5BgXi6zCQY19u-cX1EYgpvgBFRrddk4vyTF4GdG9Ls";
    static final String OTHER_KEY = "fxk_other";   // K = 775ff490f7c165cfca9ccbcec1e419a9ef76a4e27b5126081c1d79b74fd4ea87
    static final String OTHER_CHALLENGE = NONCE + ".DjAzzU4HAtvH8SIzRVOf_EH4Qj_OJHFON2-DvY5PIPg";
    static final String OTHER_ANSWER = "Wstg4O_iMhVWiaPtfqjUgAXW5bNjMhx75iG78QOX7mI";
    /** Desk's own vector (its spec's): secret 32 bytes of 0x07, labels desk-challenge.v1. and desk-attest.v1. */
    static final String DESK_K = "07".repeat(32);
    static final String DESK_CHALLENGE = NONCE + ".zQw3csr8rrxwtjPoKo_8-sc6u8YnQhMmfNBtE2saLyQ";
    static final String DESK_ANSWER = "i9qQf_yXB0RtVttuXfjE1AiDBdYA39vQ2ZnLazHi2pM";
    /** The same K = 0x07 x 32 with Fornax4j's labels. */
    static final String DESK_K_FORNAX_CHALLENGE = NONCE + ".kIt4LnPmMg6rs_xlXuyJg0J9FPR6bAeRJtWC2_yyU40";
    static final String DESK_K_FORNAX_ANSWER = "yTq0zDMv9qcDfqYfS70Iw0TuX-Ubpqv78Mb9tiX7Wrk";
    /** The challenge made with K = SHA-256 of the empty string, which anyone can compute. */
    static final String EMPTY_K_CHALLENGE = NONCE + ".OCdhCnf2-1f3ZxDZX4Gclts1JsZ98NzuqpC8K0rWcfs";

    static final String CHAT = GuardTest.CHAT;

    @TempDir Path dir;
    final StubEngines engines = new StubEngines();
    final AtomicLong now = new AtomicLong(1_000_000_000_000L);
    FornaxServer server;

    FornaxServer start(FornaxServer.Builder b) throws IOException {
        server = b.port(0).engines(engines).log(s -> {}).nanos(now::get).build().start();
        return server;
    }

    @AfterEach void stop() { if (server != null) server.close(); }

    static Headers challenge(String... values) {
        Headers h = new Headers();
        for (String v : values) h.add(Attestation.CHALLENGE, v);
        return h;
    }

    static KeySet keys(String... keys) {
        StringBuilder file = new StringBuilder();
        for (int i = 0; i < keys.length; i++) file.append(ApiKeysTest.line("k" + i, keys[i])).append('\n');
        return KeySet.of(null, ApiKeys.parse(file.toString().getBytes(StandardCharsets.UTF_8)));
    }

    /** A keys file of one line per digest (hex), for a K that isn't any key's hash. */
    static KeySet digests(String... hex) {
        StringBuilder file = new StringBuilder();
        for (int i = 0; i < hex.length; i++)
            file.append("d").append(i).append(" sha256:").append(hex[i]).append(" created=2026-12-06\n");
        return KeySet.of(null, ApiKeys.parse(file.toString().getBytes(StandardCharsets.UTF_8)));
    }

    String host() { return "Host: 127.0.0.1:" + server.port(); }

    String send(String method, String path, String body, String... headers) throws IOException {
        return GuardTest.send(server.port(), method, path, body, headers);
    }

    /** Every value of the answer header in a reply: a host accepts exactly one. */
    static List<String> answers(String reply) {
        List<String> out = new ArrayList<>();
        String prefix = Attestation.ANSWER.toLowerCase(Locale.ROOT) + ":";
        for (String line : reply.substring(0, reply.indexOf("\r\n\r\n")).split("\r\n"))
            if (line.toLowerCase(Locale.ROOT).startsWith(prefix)) out.add(line.substring(prefix.length()).strip());
        return out;
    }

    /** Answered once, and kept out of every cache: a stored copy would carry an answer to a nonce already used. */
    static void assertAnswered(String expected, String reply) {
        assertEquals(List.of(expected), answers(reply), reply);
        String cache = GuardTest.header(reply, "Cache-Control");   // a stream's adds no-transform
        assertTrue(cache != null && List.of(cache.split("\\s*,\\s*")).contains("no-store"), reply);
    }

    static void assertUnanswered(String reply) { assertEquals(List.of(), answers(reply), reply); }

    // ---- the scheme ----

    @Test void thePublishedVectors() {
        assertEquals("b8cc9f62f66bc25ef9a193f05f6415698a5677af06fb81f9efb0fa55f98c319c", ApiKeysTest.hex(KEY));
        assertEquals(ANSWER, Attestation.answer(challenge(CHALLENGE), keys(KEY)));
        assertEquals(OTHER_ANSWER, Attestation.answer(challenge(OTHER_CHALLENGE), keys(OTHER_KEY)));
        assertEquals(ANSWER, keys(KEY).attest(NONCE, CHALLENGE.substring(23).getBytes(StandardCharsets.US_ASCII)));
        // the API key's digest is K the same way
        assertEquals(ANSWER, Attestation.answer(challenge(CHALLENGE), KeySet.of(ApiKeys.digest(KEY), List.of())));
    }

    /** Desk's labels differ, so its own vector gets no answer here, while the same K with Fornax4j's labels does. */
    @Test void desksOwnVectorGetsNoAnswer() {
        KeySet desk = digests(DESK_K);
        assertNull(Attestation.answer(challenge(DESK_CHALLENGE), desk));
        assertNull(Attestation.answer(challenge(NONCE + "." + DESK_ANSWER), desk));
        assertEquals(DESK_K_FORNAX_ANSWER, Attestation.answer(challenge(DESK_K_FORNAX_CHALLENGE), desk));
    }

    @Test void anAnswerIsNeverTakenForAChallenge() {
        assertNull(Attestation.answer(challenge(NONCE + "." + ANSWER), keys(KEY)));
        assertNull(Attestation.answer(challenge(NONCE + "." + OTHER_ANSWER), keys(OTHER_KEY)));
    }

    @Test void aMalformedOrMissingChallengeGetsNoAnswer() {
        KeySet set = keys(KEY);
        assertNull(Attestation.answer(new Headers(), set));
        String mac = CHALLENGE.substring(23);
        for (String bad : List.of("", ".", NONCE, NONCE + ".", "." + mac, NONCE + mac, NONCE + ":" + mac,
                NONCE + ".." + mac, NONCE + "=." + mac, NONCE + "." + mac + "=", NONCE.substring(1) + "." + mac,
                NONCE + "A." + mac, NONCE + "." + mac.substring(1), NONCE + "." + mac + "A", CHALLENGE + ".x",
                " " + CHALLENGE, CHALLENGE + " ", CHALLENGE + "\t",
                CHALLENGE.toUpperCase(Locale.ROOT), CHALLENGE + "," + CHALLENGE, "\u00c1" + CHALLENGE.substring(1)))
            assertNull(Attestation.answer(challenge(bad), set), bad);
        // base64 rather than base64url: OTHER_CHALLENGE's mac has both - and _
        String plain = OTHER_CHALLENGE.replace('-', '+').replace('_', '/');
        assertNotEquals(OTHER_CHALLENGE, plain);
        assertNull(Attestation.answer(challenge(plain), keys(OTHER_KEY)));
        // a mac one character off, in every place
        for (int i = 23; i < CHALLENGE.length(); i++) {
            char c = CHALLENGE.charAt(i);
            String bad = CHALLENGE.substring(0, i) + (c == 'A' ? 'B' : 'A') + CHALLENGE.substring(i + 1);
            assertNull(Attestation.answer(challenge(bad), set), bad);
        }
        // another nonce with this mac
        assertNull(Attestation.answer(challenge("AAECAwQFBgcICQoLDA0ODx" + CHALLENGE.substring(22)), set));
    }

    /**
     * The mac's last character holds 2 spare bits: "Y" and "Z" spell the same 32 bytes as base64. The mac is compared as
     * text, as Desk's rule says, so only the spelling the client's encoder gives is taken.
     */
    @Test void aMacIsComparedAsTextNotAsItsBytes() {
        String mac = CHALLENGE.substring(23);
        char last = mac.charAt(42);
        assertEquals('Y', last);
        String other = NONCE + "." + mac.substring(0, 42) + 'Z';
        var decoder = java.util.Base64.getUrlDecoder();
        assertArrayEquals(decoder.decode(mac), decoder.decode(other.substring(23)), "the same bytes");
        assertNull(Attestation.answer(challenge(other), keys(KEY)));
    }

    @Test void twoChallengesGetNoAnswerEvenIfBothAreRight() {
        assertNull(Attestation.answer(challenge(CHALLENGE, CHALLENGE), keys(KEY)));
        assertNull(Attestation.answer(challenge(CHALLENGE, OTHER_CHALLENGE), keys(KEY, OTHER_KEY)));
        assertNull(Attestation.answer(challenge(CHALLENGE, "junk"), keys(KEY)));
    }

    @Test void theEmptyStringsDigestAnswersNothing() {
        assertNull(Attestation.answer(challenge(EMPTY_K_CHALLENGE), keys("")), "K = SHA-256(\"\") is anyone's");
        assertEquals(ANSWER, Attestation.answer(challenge(CHALLENGE), keys("", KEY)), "the other keys still answer");
    }

    @Test void noKeysNoAnswer() {
        assertNull(Attestation.answer(challenge(CHALLENGE), keys()));
    }

    /**
     * Every key is compared, whichever matches (KeySet.attest has no early exit; reviewed, as timing can't be tested
     * here): so a challenge from the last of many keys is answered, from the first too, and with its own K.
     */
    @Test void everyKeyIsComparedTheLastOneToo() {
        String[] many = new String[200];
        for (int i = 0; i < many.length; i++) many[i] = "fxk_filler_" + i;
        many[many.length - 1] = KEY;
        assertEquals(ANSWER, Attestation.answer(challenge(CHALLENGE), keys(many)));
        many[many.length - 1] = "fxk_filler_last";
        many[0] = OTHER_KEY;
        assertEquals(OTHER_ANSWER, Attestation.answer(challenge(OTHER_CHALLENGE), keys(many)));
        assertNull(Attestation.answer(challenge(CHALLENGE), keys(many)));
    }

    @Test void namedKeysAnswerWithTheMatchingKeysDigest() {
        KeySet set = keys(OTHER_KEY, KEY);
        assertEquals(ANSWER, Attestation.answer(challenge(CHALLENGE), set), "B's challenge, B's answer");
        assertEquals(OTHER_ANSWER, Attestation.answer(challenge(OTHER_CHALLENGE), set), "A's challenge, A's answer");
    }

    @Test void theGuardAnswersOnlyPastHostAndOrigin() {
        KeySet set = keys(KEY);
        Guard g = new Guard(true, Set.of("https://app.example"), () -> set);
        Headers ok = challenge(CHALLENGE);
        ok.add("Host", "127.0.0.1:8080");
        ok.add("Authorization", "Bearer " + KEY);
        assertEquals(new Guard.Verdict(null, "k0", ANSWER), g.check(ok, 8080, false));
        assertEquals(new Guard.Verdict(null, null, ANSWER), g.check(ok, 8080, true), "a preflight is answered");
        var wrongHost = g.check(ok, 9090, false);
        assertEquals(403, wrongHost.refusal().status);
        assertNull(wrongHost.answer());
        Headers page = challenge(CHALLENGE);
        page.add("Host", "127.0.0.1:8080");
        page.add("Origin", "https://evil.example");
        assertNull(g.check(page, 8080, false).answer());
        Headers noKey = challenge(CHALLENGE);
        noKey.add("Host", "127.0.0.1:8080");
        var refused = g.check(noKey, 8080, false);
        assertEquals(401, refused.refusal().status);
        assertEquals(ANSWER, refused.answer(), "a refusal for the key is answered");
        assertEquals(new Guard.Verdict(null, null, null), new Guard(true, Set.of(), () -> null).check(ok, 8080, true),
                "keys that can't be read: a preflight goes on, unanswered");
        assertNull(new Guard(true, Set.of(), () -> null).check(ok, 8080, false).answer());
        assertEquals(Guard.Verdict.IN, new Guard(true, Set.of(), null).check(ok, 8080, false), "no keys: no answer");
    }

    // ---- over HTTP: Desk's five checks ----

    @Test void theRightChallengeIsAnsweredOnce() throws Exception {
        start(FornaxServer.builder().apiKey(KEY));
        String reply = send("POST", "/v1/chat/completions", CHAT, host(), "Authorization: Bearer " + KEY,
                Attestation.CHALLENGE + ": " + CHALLENGE);
        assertEquals(200, GuardTest.status(reply));
        assertAnswered(ANSWER, reply);
        // and without a challenge, as before
        reply = send("POST", "/v1/chat/completions", CHAT, host(), "Authorization: Bearer " + KEY);
        assertEquals(200, GuardTest.status(reply));
        assertUnanswered(reply);
    }

    @Test void aWrongMacAnAnswerAsAChallengeOrTwoChallengesGetNoAnswerAndAreServedAsUsual() throws Exception {
        start(FornaxServer.builder().apiKey(KEY));
        String wrongMac = CHALLENGE.substring(0, CHALLENGE.length() - 1) + "Z";
        for (String[] challenges : List.of(new String[]{wrongMac}, new String[]{NONCE + "." + ANSWER},
                new String[]{CHALLENGE, CHALLENGE}, new String[]{CHALLENGE, OTHER_CHALLENGE},
                new String[]{DESK_CHALLENGE})) {
            List<String> headers = new ArrayList<>(List.of(host(), "Authorization: Bearer " + KEY));
            for (String c : challenges) headers.add(Attestation.CHALLENGE + ": " + c);
            String reply = send("POST", "/v1/chat/completions", CHAT, headers.toArray(String[]::new));
            assertEquals(200, GuardTest.status(reply), String.join(", ", challenges));
            assertUnanswered(reply);
        }
        // the header's name in another case is the same header: two of them are two challenges
        String reply = send("POST", "/v1/chat/completions", CHAT, host(), "Authorization: Bearer " + KEY,
                "x-desk-challenge: " + CHALLENGE, "X-DESK-CHALLENGE: " + CHALLENGE);
        assertUnanswered(reply);
    }

    @Test void aHostOrOriginRefusalGetsNoAnswer() throws Exception {
        start(FornaxServer.builder().apiKey(KEY));
        String c = Attestation.CHALLENGE + ": " + CHALLENGE, auth = "Authorization: Bearer " + KEY;
        String reply = send("POST", "/v1/chat/completions", CHAT, "Host: attacker.example:" + server.port(), auth, c);
        assertEquals(403, GuardTest.status(reply));
        assertUnanswered(reply);
        reply = send("POST", "/v1/chat/completions", CHAT, host(), "Origin: https://evil.example", auth, c);
        assertEquals(403, GuardTest.status(reply));
        assertUnanswered(reply);
        reply = send("GET", "/health", null, host(), "Origin: https://evil.example", c);
        assertEquals(403, GuardTest.status(reply));
        assertUnanswered(reply);
    }

    // ---- an answer on every response, and never a way in ----

    /**
     * A challenge isn't a key: no bearer token, or a wrong one (the challenge, the answer, K itself), is still refused,
     * but its client learns whose server it is.
     */
    @Test void aRefusalForTheKeyIsAnsweredAndTheChallengeLetsNoOneIn() throws Exception {
        start(FornaxServer.builder().apiKey(KEY));
        String c = Attestation.CHALLENGE + ": " + CHALLENGE;
        for (String auth : new String[]{null, "Authorization: Bearer fxk_wrong", "Authorization: Bearer " + CHALLENGE,
                "Authorization: Bearer " + ANSWER, "Authorization: Bearer " + ApiKeysTest.hex(KEY)}) {
            String reply = auth == null ? send("POST", "/v1/chat/completions", CHAT, host(), c)
                    : send("POST", "/v1/chat/completions", CHAT, host(), auth, c);
            assertEquals(401, GuardTest.status(reply), auth);
            assertTrue(reply.contains("\"invalid_api_key\""), reply);
            assertAnswered(ANSWER, reply);
        }
        // the guide's probe, made before the key is sent
        String probe = send("GET", "/health", null, host(), c);
        assertEquals(401, GuardTest.status(probe));
        assertAnswered(ANSWER, probe);
        assertTrue(engines.requests.isEmpty(), "nothing reached the engine");
    }

    /**
     * The guide's recipe: the probe's 401 keeps the connection open, so the key goes on the connection the answer came
     * on, which a process that took the port after a crash can't be on; each request carries its own nonce.
     */
    @Test void theKeyGoesOnTheConnectionTheProbeWasAnsweredOn() throws Exception {
        start(FornaxServer.builder().apiKey(KEY));
        String nonce = "EBESExQVFhcYGRobHB0eHw";   // bytes 0x10 to 0x1f
        byte[] k = ApiKeys.digest(KEY);
        String second = nonce + "." + new String(Attestation.mac(Attestation.hmac(), k, Attestation.CHALLENGE_LABEL,
                nonce), StandardCharsets.US_ASCII);
        String secondAnswer = new String(Attestation.mac(Attestation.hmac(), k, Attestation.ANSWER_LABEL, nonce),
                StandardCharsets.US_ASCII);
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(ask("GET", "/health", "", Attestation.CHALLENGE + ": " + CHALLENGE));
            String probe = reply(in);
            assertEquals(401, GuardTest.status(probe));
            assertAnswered(ANSWER, probe);
            assertNull(GuardTest.header(probe, "Connection"), probe);
            out.write(ask("POST", "/v1/chat/completions", CHAT, "Authorization: Bearer " + KEY,
                    Attestation.CHALLENGE + ": " + second));
            String served = reply(in);
            assertEquals(200, GuardTest.status(served), "the same connection carries the key");
            assertAnswered(secondAnswer, served);
        }
    }

    /** A request that keeps its connection open. */
    byte[] ask(String method, String path, String body, String... headers) {
        StringBuilder req = new StringBuilder(method + " " + path + " HTTP/1.1\r\n" + host() + "\r\n");
        for (String h : headers) req.append(h).append("\r\n");
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        req.append("Content-Length: ").append(b.length).append("\r\n\r\n").append(body);
        return req.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** One reply read off a kept-open connection: its head, then as many bytes of body as its Content-Length says. */
    static String reply(InputStream in) throws IOException {
        var head = new java.io.ByteArrayOutputStream();
        while (!head.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) {
            int c = in.read();
            if (c < 0) throw new IOException("closed after: " + head);
            head.write(c);
        }
        String text = head.toString(StandardCharsets.ISO_8859_1);
        String length = GuardTest.header(text, "Content-Length");
        return text + new String(in.readNBytes(length == null ? 0 : Integer.parseInt(length)), StandardCharsets.UTF_8);
    }

    @Test void namedKeysOverHttpAnswerWithTheMatchingKey() throws Exception {
        Path f = KeysFileTest.write(dir.resolve("keys"),
                ApiKeysTest.line("a", OTHER_KEY) + "\n" + ApiKeysTest.line("b", KEY) + "\n");
        start(FornaxServer.builder().keysFile(f));
        String reply = send("POST", "/v1/chat/completions", CHAT, host(), "Authorization: Bearer " + OTHER_KEY,
                Attestation.CHALLENGE + ": " + CHALLENGE);
        assertEquals(200, GuardTest.status(reply), "a's key gets in; b's challenge is answered with b's K");
        assertAnswered(ANSWER, reply);
    }

    /**
     * A revoked key's hash is gone from the set, so its challenge gets no answer: its client can't tell this server from
     * an impostor, and should take it for one.
     */
    @Test void aRevokedKeysChallengeGetsNoAnswer() throws Exception {
        Path f = KeysFileTest.write(dir.resolve("keys"),
                ApiKeysTest.line("a", OTHER_KEY) + "\n" + ApiKeysTest.line("b", KEY) + "\n");
        start(FornaxServer.builder().keysFile(f));
        String c = Attestation.CHALLENGE + ": " + CHALLENGE;
        assertAnswered(ANSWER, send("POST", "/v1/chat/completions", CHAT, host(), c));
        Files.writeString(f, ApiKeysTest.line("a", OTHER_KEY) + "\n");
        now.addAndGet(KeysFile.INTERVAL_NANOS);
        String reply = send("POST", "/v1/chat/completions", CHAT, host(), c);
        assertEquals(401, GuardTest.status(reply));
        assertUnanswered(reply);
        reply = send("POST", "/v1/chat/completions", CHAT, host(), "Authorization: Bearer " + OTHER_KEY, c);
        assertEquals(200, GuardTest.status(reply), "another key still gets in");
        assertUnanswered(reply);
        assertNull(GuardTest.header(reply, "Cache-Control"), "an unanswered reply is as before");
    }

    @Test void anUnreadableKeysFileGivesA503WithNoAnswer() throws Exception {
        Path f = KeysFileTest.write(dir.resolve("keys"), ApiKeysTest.line("b", KEY) + "\n");
        start(FornaxServer.builder().keysFile(f));
        Files.writeString(f, "b sha3:00 created=2026-12-06\n");
        now.addAndGet(KeysFile.INTERVAL_NANOS);
        String reply = send("POST", "/v1/chat/completions", CHAT, host(), "Authorization: Bearer " + KEY,
                Attestation.CHALLENGE + ": " + CHALLENGE);
        assertEquals(503, GuardTest.status(reply));
        assertUnanswered(reply);
    }

    @Test void aServerWithoutKeysNeverAnswers() throws Exception {
        start(FornaxServer.builder());
        String reply = send("POST", "/v1/chat/completions", CHAT, host(), Attestation.CHALLENGE + ": " + CHALLENGE);
        assertEquals(200, GuardTest.status(reply));
        assertUnanswered(reply);
    }

    @Test void aStreamIsAnswered() throws Exception {
        start(FornaxServer.builder().apiKey(KEY));
        String reply = send("POST", "/v1/chat/completions", "{\"stream\": true, " + CHAT.substring(1), host(),
                "Authorization: Bearer " + KEY, Attestation.CHALLENGE + ": " + CHALLENGE);
        assertEquals(200, GuardTest.status(reply));
        assertTrue(GuardTest.header(reply, "Content-Type").startsWith("text/event-stream"), reply);
        assertTrue(reply.contains("data: [DONE]"), reply);
        assertAnswered(ANSWER, reply);
    }

    /**
     * Every other kind of reply: error bodies (400, 404, 405, 413, a 503 from a failed model), HEAD, a preflight, the GET
     * routes, and an allowed origin's.
     */
    @Test void everyOtherReplyIsAnswered() throws Exception {
        start(FornaxServer.builder().apiKey(KEY).corsOrigin("https://app.example").maxBodyBytes(1 << 10));
        String c = Attestation.CHALLENGE + ": " + CHALLENGE, auth = "Authorization: Bearer " + KEY;
        record Case(int status, String method, String path, String body, String... extra) {}
        List<Case> cases = List.of(
                new Case(200, "GET", "/health", null),
                new Case(200, "HEAD", "/health", null),
                new Case(200, "GET", "/v1/models", null),
                new Case(404, "GET", "/v1/models/nope", null),
                new Case(404, "GET", "/nowhere", null),
                new Case(405, "GET", "/v1/chat/completions", null),
                new Case(400, "POST", "/v1/chat/completions", "{not json"),
                new Case(404, "POST", "/v1/chat/completions", "{\"model\": \"missing\", " + CHAT.substring(1)),
                new Case(413, "POST", "/v1/chat/completions", "x".repeat(2 << 10)),
                new Case(200, "POST", "/v1/chat/completions", CHAT, "Origin: https://app.example"));
        for (Case k : cases) {
            List<String> headers = new ArrayList<>(List.of(host(), auth, c));
            headers.addAll(List.of(k.extra()));
            String reply = send(k.method(), k.path(), k.body(), headers.toArray(String[]::new));
            assertEquals(k.status(), GuardTest.status(reply), k.method() + " " + k.path());
            assertAnswered(ANSWER, reply);
        }
        String preflight = send("OPTIONS", "/v1/chat/completions", null, host(), c, "Origin: https://app.example",
                "Access-Control-Request-Method: POST");
        assertEquals(204, GuardTest.status(preflight));
        assertAnswered(ANSWER, preflight);
        engines.failure = new ModelFailedException("the model went away");
        String failed = send("POST", "/v1/chat/completions", CHAT, host(), auth, c);
        assertEquals(503, GuardTest.status(failed));
        assertTrue(failed.contains("\"model_failed\""), failed);
        assertAnswered(ANSWER, failed);
    }
}
