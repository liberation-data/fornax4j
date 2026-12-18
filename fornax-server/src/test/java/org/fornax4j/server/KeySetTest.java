package org.fornax4j.server;

import com.sun.net.httpserver.Headers;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Matching a presented token to a key's name, and the Guard's verdicts on a request's Authorization header. */
class KeySetTest {
    static List<ApiKeys.Line> file(String... nameAndKey) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < nameAndKey.length; i += 2) b.append(ApiKeysTest.line(nameAndKey[i], nameAndKey[i + 1])).append('\n');
        return ApiKeys.parse(b.toString().getBytes(StandardCharsets.UTF_8));
    }

    static Headers auth(String value) {
        Headers h = new Headers();
        if (value != null) h.add("Authorization", value);
        return h;
    }

    @Test void aMatchGivesItsName() {
        var set = KeySet.of(null, file("laptop", "fxk_one", "phone", "fxk_two"));
        assertEquals("laptop", set.match("fxk_one"));
        assertEquals("phone", set.match("fxk_two"));
        assertEquals(List.of("laptop", "phone"), set.names());
        for (String wrong : List.of("fxk_on", "fxk_one ", "FXK_ONE", "fxk_onee", "fxk_", "x", "\u0000"))
            assertNull(set.match(wrong), wrong);
    }

    @Test void theEmptyTokenMatchesNothingEvenTheEmptyStringsHash() {
        assertNull(KeySet.of(null, file("a", "x")).match(""));
        assertNull(KeySet.of(null, file("empty", "")).match(""), "a line holding sha256(\"\") lets nothing in");
        assertNull(KeySet.of(null, List.of()).match(""));
    }

    @Test void tokensOfEveryLengthAreComparedAsDigests() {
        Random r = new Random(42);
        String key = "fxk_" + "k".repeat(43);
        var set = KeySet.of(ApiKeys.digest("a"), file("laptop", key));
        for (int len : new int[]{0, 1, 2, 31, 32, 33, 46, 47, 48, 64, 255, 256, 4096, 65536}) {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < len; i++) b.append((char) ('!' + r.nextInt(90)));
            assertNull(set.match(b.toString()), "length " + len);
            // a token that starts with the key, or is a prefix of it, is another digest altogether
            if (len > 0) assertNull(set.match(key + b), "the key and " + len + " more");
            if (len > 0 && len < key.length()) assertNull(set.match(key.substring(0, len)), "a prefix of " + len);
        }
        // a key of any length matches: what is compared is always the two 32-byte digests
        for (int len : new int[]{1, 7, 32, 100, 10_000}) {
            String k = "z".repeat(len);
            assertEquals(ApiKeys.DEFAULT_NAME, KeySet.of(ApiKeys.digest(k), List.of()).match(k), "length " + len);
        }
    }

    @Test void theApiKeyIsDefaultAndCombinesWithTheFile() {
        var both = KeySet.of(ApiKeys.digest("sk-mine"), file("laptop", "fxk_one"));
        assertEquals(List.of("default", "laptop"), both.names());
        assertEquals("default", both.match("sk-mine"));
        assertEquals("laptop", both.match("fxk_one"));
        assertNull(both.match("fxk_two"));
        var alone = KeySet.of(ApiKeys.digest("sk-mine"), List.of());
        assertEquals(1, alone.size());
        assertEquals("default", alone.match("sk-mine"));
        assertEquals(0, KeySet.of(null, file()).size());
    }

    @Test void theGuardsVerdicts() {
        var set = KeySet.of(ApiKeys.digest("sk-mine"), file("laptop", "fxk_one"));
        Guard g = new Guard(false, Set.of(), () -> set);
        assertEquals(new Guard.Verdict(null, "laptop", null), g.check(auth("Bearer fxk_one"), 0, false));
        assertEquals("laptop", g.check(auth("bEaReR fxk_one"), 0, false).key(), "the scheme in any case");
        assertEquals("laptop", g.check(auth("Bearer   fxk_one  "), 0, false).key(), "spaces round the token");
        assertEquals("default", g.check(auth("Bearer sk-mine"), 0, false).key());
        for (String bad : new String[]{null, "", "Bearer", "Bearer ", "Bearer wrong", "Basic fxk_one", "fxk_one", "Bearerfxk_one",
                "Bearer fxk_one2", "Token fxk_one"}) {
            var v = g.check(auth(bad), 0, false);
            assertNull(v.key(), bad);
            assertEquals(401, v.refusal().status, bad);
            assertEquals("invalid_api_key", v.refusal().code);
            assertTrue(v.badKey());
        }
        // header variants that must not get in: a tab for the space, a comma-joined pair, a NUL, a space inside
        for (String bad : new String[]{"Bearer\tfxk_one", "Bearer fxk_one, Bearer sk-mine", "Bearer fxk_one\u0000",
                "Bearer fxk _one", "Bearer fxk_one"})
            assertEquals(401, g.check(auth(bad), 0, false).refusal().status, bad);
        // two Authorization headers: the first is the one checked, so a wrong first refuses even with a right second
        Headers two = auth("Bearer wrong");
        two.add("Authorization", "Bearer fxk_one");
        assertEquals(401, g.check(two, 0, false).refusal().status);
        assertEquals(Guard.Verdict.IN, g.check(auth(null), 0, true), "a preflight carries no key");
        assertEquals(Guard.Verdict.IN, new Guard(false, Set.of(), null).check(auth(null), 0, false), "no keys: anyone");
        assertEquals(Guard.Verdict.IN, new Guard(false, Set.of(), null).check(auth("Bearer anything"), 0, false));
    }

    @Test void anUnreadableKeysFileRefusesEveryRequestWith503() {
        Guard g = new Guard(false, Set.of(), () -> null);
        for (String a : new String[]{null, "Bearer fxk_one", "Bearer "}) {
            var v = g.check(auth(a), 0, false);
            assertEquals(503, v.refusal().status);
            assertEquals("server_error", v.refusal().type);
            assertEquals("the server's API keys couldn't be read", v.refusal().getMessage());
            assertFalse(v.badKey(), "not logged as a bad key");
        }
        assertEquals(Guard.Verdict.IN, g.check(auth(null), 0, true), "a preflight still needs no key");
    }

    /** A wrong Host or Origin is refused before its key is looked at, even a valid one, and isn't logged as a bad key. */
    @Test void aHostOrOriginRefusalComesFirstAndIsntABadKey() {
        var set = KeySet.of(null, file("laptop", "fxk_one"));
        Guard g = new Guard(true, Set.of(), () -> set);
        Headers host = auth("Bearer fxk_one");
        host.add("Host", "evil.example:8080");
        Headers origin = auth("Bearer fxk_one");
        origin.add("Host", "127.0.0.1:8080");
        origin.add("Origin", "https://evil.example");
        for (Headers h : List.of(host, origin)) {
            var v = g.check(h, 8080, false);
            assertEquals(403, v.refusal().status, h.toString());
            assertNull(v.key());
            assertFalse(v.badKey(), "not logged as an invalid API key");
        }
    }

    @Test void anEmptyKeySetRefusesEverything() {
        Guard g = new Guard(false, Set.of(), () -> KeySet.of(null, List.of()));
        for (String a : new String[]{null, "", "Bearer ", "Bearer x", "Bearer fxk_" + "A".repeat(43)})
            assertEquals(401, g.check(auth(a), 0, false).refusal().status, a);
    }

    /** Each key's class, by its name once matched: the file's, none for --api-key's and the discovery token's (#940). */
    @Test void aKeysPriorityGoesWithItsName() {
        String text = ApiKeysTest.line("laptop", "fxk_one") + "\n" + ApiKeysTest.line("indexer", "fxk_two") + " priority=batch\n";
        var set = KeySet.of(ApiKeys.digest("sk-mine"), ApiKeys.parse(text.getBytes(StandardCharsets.UTF_8)))
                .plus(Discovery.KEY_NAME, ApiKeys.digest("token"));
        assertEquals(org.fornax4j.api.Priority.BATCH, set.priority("indexer"));
        assertNull(set.priority("laptop"));
        assertNull(set.priority(ApiKeys.DEFAULT_NAME));
        assertNull(set.priority(Discovery.KEY_NAME));
        assertNull(set.priority("nobody"));
        Guard g = new Guard(false, Set.of(), () -> set);
        assertEquals(new Guard.Verdict(null, "indexer", null, org.fornax4j.api.Priority.BATCH),
                g.check(auth("Bearer fxk_two"), 0, false));
        assertNull(g.check(auth("Bearer fxk_one"), 0, false).priority());
        assertNull(g.check(auth("Bearer fxk_wrong"), 0, false).priority(), "a refusal has none");
    }
}
