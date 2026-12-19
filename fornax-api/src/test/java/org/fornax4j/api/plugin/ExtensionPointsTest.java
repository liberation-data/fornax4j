package org.fornax4j.api.plugin;

import org.fornax4j.api.Fornax;
import org.fornax4j.api.Priority;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The extension points' public types: what each refuses to carry, and the defaults an older server or plugin gets
 * (a plugin that supplies none, a guard and a context that know nothing of callers).
 */
class ExtensionPointsTest {

    @Test void aCallerHasANameOnOneLineAndReadOnlyAttributes() {
        assertThrows(IllegalArgumentException.class, () -> Caller.of(""));
        assertThrows(IllegalArgumentException.class, () -> Caller.of("x".repeat(Caller.MAX_NAME + 1)));
        assertThrows(IllegalArgumentException.class, () -> Caller.of("a\nb"));
        var given = new HashMap<>(Map.of("team", "a"));
        var c = Caller.of("a", Priority.BATCH, given);
        given.put("team", "b");
        assertEquals(Map.of("team", "a"), c.attributes(), "copied as given");
        assertThrows(UnsupportedOperationException.class, () -> c.attributes().put("x", "y"));
        assertEquals(Map.of(), Caller.of("a").attributes());
        assertNull(Caller.of("a").priority());
    }

    @Test void aDecisionIsAllowedOrRefusedWithAReasonToShow() {
        assertTrue(Decision.allow().allowed());
        assertEquals("not today", Decision.refuse("not today").reason());
        assertThrows(IllegalArgumentException.class, () -> Decision.refuse(" "));
        assertThrows(IllegalArgumentException.class, () -> Decision.refuse(null));
        assertThrows(IllegalArgumentException.class, () -> Decision.refuse("a\nb"));
        assertThrows(IllegalArgumentException.class, () -> Decision.refuse("x".repeat(Decision.MAX_REASON + 1)));
        assertThrows(IllegalArgumentException.class, () -> new Decision(true, "why"));
    }

    @Test void anActionsSha256IsLowerCaseHexOrNone() {
        assertNull(Action.of(Action.CHAT, "m").sha256());
        assertEquals("ab".repeat(32), Action.of(Action.CHAT, "m", "ab".repeat(32), null).sha256());
        assertThrows(IllegalArgumentException.class, () -> Action.of(Action.CHAT, "m", "AB".repeat(32), null));
        assertThrows(IllegalArgumentException.class, () -> Action.of(Action.CHAT, "m", "not-a-sha", null));
        List<String> kinds = new ArrayList<>();
        for (var f : Action.class.getFields()) if (f.getType() == String.class) kinds.add(f.getName());
        assertEquals(17, kinds.size(), kinds.toString());
    }

    @Test void aRequestHeadsHeaderIsOneValueInAnyCase() {
        var head = new RequestHead("GET", "/", Map.of("Authorization", List.of("a"), "X-Twice", List.of("1", "2")), null, null);
        assertEquals("a", head.header("authorization"));
        assertEquals("a", head.header("AUTHORIZATION"));
        assertNull(head.header("x-twice"), "a header sent twice is none");
        assertNull(head.header("absent"));
        assertEquals(List.of("1", "2"), head.headers().get("x-twice"));
        assertThrows(UnsupportedOperationException.class, () -> head.headers().put("x", List.of()));
    }

    @Test void onlyAnAdmittedRequestHasACaller() {
        var refusal = new Admission.Refusal(401, "invalid_api_key", "no");
        assertThrows(IllegalArgumentException.class, () -> new Admission(null, Map.of(), true, Caller.of("c")));
        assertThrows(IllegalArgumentException.class, () -> new Admission(refusal, Map.of(), false, Caller.of("c")));
        assertNull(new Admission(null, Map.of(), false).caller());
    }

    @Test void aPluginSuppliesNoPointByDefault() {
        ServerPlugin p = new ServerPlugin() {
            @Override public String name() { return "p"; }
            @Override public void start(PluginContext context) {}
            @Override public void stop() {}
        };
        assertEquals(Optional.empty(), p.identifier());
        assertEquals(Optional.empty(), p.accessPolicy());
        assertEquals(Optional.empty(), p.usageRecorder());
        assertEquals(Optional.empty(), p.allowedModels());
    }

    @Test void anOlderGuardAdmitsAHeadByItsThreeHeadersWithNoCaller() {
        List<String> asked = new ArrayList<>();
        PluginGuard older = new PluginGuard() {
            @Override public Admission admit(String method, String host, String origin, String authorization) {
                asked.add(method + " " + host + " " + origin + " " + authorization);
                return new Admission(null, Map.of(), false);
            }

            @Override public Admission admitOrigin(String method, String host, String origin) { throw new AssertionError(); }
        };
        var a = older.admit(new RequestHead("POST", "/x", Map.of("Host", List.of("h"), "Authorization", List.of("k")),
                new InetSocketAddress(0), null));
        assertNull(a.caller());
        assertEquals(List.of("POST h null k"), asked);
    }

    @Test void anOlderContextRunsOnBehalfOfACallerAtItsClass() {
        PluginContext older = new PluginContext() {
            @Override public Fornax fornax() { return null; }
            @Override public Map<String, String> config() { return Map.of(); }
            @Override public System.Logger log() { return null; }
            @Override public PluginAuth auth() { return null; }
            @Override public InetSocketAddress listenAddress() { return null; }
            @Override public PluginGuard guard() { return null; }
        };
        assertEquals(Optional.of(Priority.BACKGROUND),
                older.onBehalfOf(Caller.of("c", Priority.BACKGROUND, Map.of()), Priority::requested));
        assertEquals(Optional.empty(), older.onBehalfOf(Caller.of("c"), Priority::requested));
    }

    @Test void theFactoriesMakeWhatTheConstructorsDo() {
        assertEquals(new Caller("a", null, Map.of()), Caller.of("a"));
        assertEquals(new Caller("a", Priority.BATCH, Map.of("team", "x")), Caller.of("a", Priority.BATCH, Map.of("team", "x")));
        assertEquals(new Action(Action.CHAT, "m", null, null, null), Action.of(Action.CHAT, "m"));
        assertNull(Action.of(Action.CHAT, "m", null, "p").request(), "the server fills in a request's id");
        assertEquals("p", Action.of(Action.CHAT, "m", null, "p").via());
        assertThrows(IllegalArgumentException.class, () -> Action.of(Action.CHAT, "m", null, ""));
        assertThrows(IllegalArgumentException.class, () -> Action.of(Action.CHAT, "m", null, "a\nb"));
    }

    @Test void anEventHasEveryActionAndAnEnd() {
        var now = java.time.Instant.now();
        var a = Action.of(Action.CHAT, "m");
        var b = Action.of(Action.IMAGES, "e");
        var e = Event.of(Caller.of("c"), new ArrayList<>(List.of(a, b)), Event.Outcome.COMPLETED, 200, now, now);
        assertEquals(List.of(a, b), e.actions());
        assertEquals(a, e.action(), "the first");
        assertThrows(UnsupportedOperationException.class, () -> e.actions().add(a));
        assertNull(Event.of(null, null, Event.Outcome.REFUSED, 401, now, now).action());
        assertThrows(NullPointerException.class, () -> Event.of(null, List.of(a), Event.Outcome.COMPLETED, 200, now, null));
        assertNull(e.request(), "the server fills in a request's id");
    }

    @Test void aRequestsIdIsOneLineAndNotEmpty() {
        var now = java.time.Instant.now();
        assertEquals("r1", new Action(Action.CHAT, "m", null, null, "r1").request());
        assertEquals("r1", new Event(null, List.of(), Event.Outcome.COMPLETED, 200, now, now, null, "r1").request());
        for (String bad : List.of("", "a\nb")) {
            assertThrows(IllegalArgumentException.class, () -> new Action(Action.CHAT, "m", null, null, bad));
            assertThrows(IllegalArgumentException.class,
                    () -> new Event(null, List.of(), Event.Outcome.COMPLETED, 200, now, now, null, bad));
        }
    }

    @Test void aRecorderTakesADropCountAndIgnoresItByDefault() throws Exception {
        var written = new ArrayList<Event>();
        UsageRecorder r = written::add;
        r.dropped(3);
        assertTrue(written.isEmpty());
    }

    @Test void anIdentifierRefusesWith401Or403AReasonAndPerhapsAChallenge() {
        var e = new IdentificationRefusedException(401, "sign in", "Bearer realm=\"x\"");
        assertEquals(401, e.status());
        assertEquals("sign in", e.getMessage());
        assertEquals("Bearer realm=\"x\"", e.challenge());
        assertNull(new IdentificationRefusedException(403, "not you").challenge());
        assertThrows(IllegalArgumentException.class, () -> new IdentificationRefusedException(500, "no"));
        assertThrows(IllegalArgumentException.class, () -> new IdentificationRefusedException(401, " "));
        assertThrows(IllegalArgumentException.class, () -> new IdentificationRefusedException(401, "a\nb"));
        assertThrows(IllegalArgumentException.class, () -> new IdentificationRefusedException(401, "no", "a\r\nb"));
    }

    @Test void aRequestHeadsBodyDigestIsHexAsAnActionsIs() {
        var head = new RequestHead("POST", "/", Map.of(), null, () -> "ab".repeat(32));
        assertEquals("ab".repeat(32), head.bodySha256().get());
    }
}
