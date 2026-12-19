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
        assertThrows(IllegalArgumentException.class, () -> new Caller(""));
        assertThrows(IllegalArgumentException.class, () -> new Caller("x".repeat(Caller.MAX_NAME + 1)));
        assertThrows(IllegalArgumentException.class, () -> new Caller("a\nb"));
        var given = new HashMap<>(Map.of("team", "a"));
        var c = new Caller("a", Priority.BATCH, given);
        given.put("team", "b");
        assertEquals(Map.of("team", "a"), c.attributes(), "copied as given");
        assertThrows(UnsupportedOperationException.class, () -> c.attributes().put("x", "y"));
        assertEquals(Map.of(), new Caller("a").attributes());
        assertNull(new Caller("a").priority());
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
        assertNull(new Action(Action.CHAT, "m", null).sha256());
        assertEquals("ab".repeat(32), new Action(Action.CHAT, "m", "ab".repeat(32)).sha256());
        assertThrows(IllegalArgumentException.class, () -> new Action(Action.CHAT, "m", "AB".repeat(32)));
        assertThrows(IllegalArgumentException.class, () -> new Action(Action.CHAT, "m", "not-a-sha"));
        List<String> kinds = new ArrayList<>();
        for (var f : Action.class.getFields()) if (f.getType() == String.class) kinds.add(f.getName());
        assertEquals(15, kinds.size(), kinds.toString());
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
        assertThrows(IllegalArgumentException.class, () -> new Admission(null, Map.of(), true, new Caller("c")));
        assertThrows(IllegalArgumentException.class, () -> new Admission(refusal, Map.of(), false, new Caller("c")));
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
                older.onBehalfOf(new Caller("c", Priority.BACKGROUND, Map.of()), Priority::requested));
        assertEquals(Optional.empty(), older.onBehalfOf(new Caller("c"), Priority::requested));
    }
}
