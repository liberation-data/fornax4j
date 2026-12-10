package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.plugin.Admission;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A plugin's guard ({@code PluginContext.guard()}): the server's {@link Guard} rules on a plugin's listener, with
 * {@code admit} checking the key and {@code admitOrigin} not.
 */
class PluginGuardTest {
    static final int PORT = 8095;
    static final String HOST = "127.0.0.1:" + PORT, ORIGIN = "https://app.example";
    final AtomicReference<KeySet> keys = new AtomicReference<>(KeySet.of(ApiKeys.digest("sk-good"), List.of()));
    final HostedPlugin.Checks guard = new HostedPlugin.Checks(true, Set.of(ORIGIN), keys::get, () -> PORT);

    @Test void admitRefusesAMissingOrBadKeyAndTakesAGoodOne() {
        for (String auth : new String[]{null, "", "Bearer ", "Bearer sk-bad", "sk-good", "Basic sk-good"}) {
            Admission a = guard.admit("POST", HOST, null, auth);
            assertFalse(a.admitted(), auth);
            assertEquals(new Admission.Refusal(401, "invalid_api_key", "a valid API key is required (Authorization: Bearer <key>)"),
                    a.refusal());
        }
        Admission in = guard.admit("POST", HOST, null, "Bearer sk-good");
        assertTrue(in.admitted());
        assertFalse(in.preflight());
        assertEquals(java.util.Map.of(), in.headers());
    }

    @Test void admitOriginChecksNoKeyButHostAndOrigin() {
        assertTrue(guard.admitOrigin("GET", HOST, null).admitted());
        assertTrue(guard.admitOrigin("GET", "localhost:" + PORT, ORIGIN).admitted());
        assertEquals("https://app.example", guard.admitOrigin("GET", HOST, ORIGIN).headers().get("Access-Control-Allow-Origin"));
        for (String host : new String[]{null, "evil.example:" + PORT, "127.0.0.1:" + (PORT + 1), "127.0.0.1"})
            assertEquals(403, guard.admitOrigin("GET", host, null).refusal().status(), host);
        Admission page = guard.admitOrigin("GET", HOST, "https://evil.example");
        assertEquals("forbidden", page.refusal().code());
        assertTrue(page.headers().isEmpty(), "no CORS headers for an origin not allowed");
        // and admit, the same
        assertEquals(403, guard.admit("POST", "evil.example:" + PORT, null, "Bearer sk-good").refusal().status());
        assertEquals(403, guard.admit("POST", HOST, "https://evil.example", "Bearer sk-good").refusal().status());
    }

    @Test void aPreflightFromAnAllowedOriginIsAnsweredWithoutAKey() {
        Admission a = guard.admit("OPTIONS", HOST, ORIGIN, null);
        assertTrue(a.admitted());
        assertTrue(a.preflight());
        assertEquals(ORIGIN, a.headers().get("Access-Control-Allow-Origin"));
        assertEquals("GET, POST, DELETE, OPTIONS", a.headers().get("Access-Control-Allow-Methods"));
        assertEquals("Authorization, Content-Type", a.headers().get("Access-Control-Allow-Headers"));
        assertEquals("Origin", a.headers().get("Vary"));
        Admission refused = guard.admit("OPTIONS", HOST, "https://evil.example", null);
        assertFalse(refused.admitted());
        assertFalse(refused.preflight());
        assertFalse(guard.admit("OPTIONS", HOST, null, null).preflight(), "no Origin: not a preflight");
    }

    @Test void aRefusalFromAnAllowedOriginCarriesItsCorsHeaders() {
        Admission a = guard.admit("POST", HOST, ORIGIN, null);
        assertEquals(401, a.refusal().status());
        assertEquals(ORIGIN, a.headers().get("Access-Control-Allow-Origin"));
    }

    @Test void refusalsEchoNothingSent() {
        String host = "rebound-name.example:" + PORT, origin = "https://page-name.example", key = "Bearer sk-secret-sent";
        for (Admission a : List.of(guard.admit("POST", host, null, key), guard.admit("POST", HOST, origin, key),
                guard.admit("POST", HOST, null, key), guard.admitOrigin("GET", host, origin))) {
            String m = a.refusal().message() + " " + a.refusal().code() + " " + a.headers();
            for (String sent : List.of("rebound-name", "page-name", "sk-secret-sent")) assertFalse(m.contains(sent), m);
        }
    }

    @Test void keysThatCantBeReadRefuseEveryRequestButAPreflight() {
        keys.set(null);
        Admission a = guard.admit("POST", HOST, null, "Bearer sk-good");
        assertEquals(new Admission.Refusal(503, "server_error", "the server's API keys couldn't be read"), a.refusal());
        assertTrue(guard.admit("OPTIONS", HOST, ORIGIN, null).preflight());
        assertTrue(guard.admitOrigin("GET", HOST, null).admitted(), "admitOrigin takes no key");
        assertFalse(new HostedPlugin.Auth(keys::get).accepts("sk-good"));
    }

    @Test void theKeysAreReadAsEachRequestIsChecked() {
        assertTrue(guard.admit("POST", HOST, null, "Bearer sk-good").admitted());
        keys.set(KeySet.of(ApiKeys.digest("sk-next"), List.of()));
        assertFalse(guard.admit("POST", HOST, null, "Bearer sk-good").admitted());
        assertTrue(guard.admit("POST", HOST, null, "Bearer sk-next").admitted());
    }

    @Test void pastLoopbackAnyHostIsTakenAndTheKeyKeepsCallersOut() {
        var open = new HostedPlugin.Checks(false, Set.of(), keys::get, () -> PORT);
        assertTrue(open.admit("POST", "voice.example:" + PORT, null, "Bearer sk-good").admitted());
        assertEquals(401, open.admit("POST", "voice.example:" + PORT, null, null).refusal().status());
    }

    @Test void aListenerOnPortZeroIsCheckedAgainstThePortItGot() {
        var unknown = new HostedPlugin.Checks(true, Set.of(), null, () -> -1);
        assertEquals(403, unknown.admitOrigin("GET", HOST, null).refusal().status(), "no port yet: nothing is let in");
        assertEquals(403, unknown.admitOrigin("GET", "127.0.0.1:-1", null).refusal().status(), "not even its sentinel");
        assertTrue(new HostedPlugin.Checks(true, Set.of(), null, () -> PORT).admitOrigin("GET", HOST, null).admitted());
    }

    @Test void headerNamesAreInTheirUsualCase() {
        assertEquals("Access-Control-Allow-Origin", HostedPlugin.Checks.headerCase("Access-control-allow-origin"));
        assertEquals("Vary", HostedPlugin.Checks.headerCase("vary"));
    }
}
