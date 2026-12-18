package org.fornax4j.server;

import org.fornax4j.ModelPool;
import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.UsageMeter;
import org.fornax4j.api.internal.Metering;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code GET /v1/apps} (#940): which app, by its key's name, used what since the start, with the same checks as every
 * route; and {@link AppUsage}'s figures from the meters the requests carry.
 */
class AppsRouteTest {
    @TempDir Path dir;
    final StubEngines engines = new StubEngines();
    final List<String> logged = new CopyOnWriteArrayList<>();
    final HttpClient http = HttpClient.newHttpClient();
    static final Instant NOW = Instant.parse("2026-12-19T10:15:30Z");
    FornaxServer server;

    FornaxServer start(FornaxServer.Builder b) throws Exception {
        server = b.port(0).engines(engines).log(logged::add).clock(InstantSource.fixed(NOW)).build().start();
        return server;
    }

    @AfterEach void stop() { if (server != null) server.close(); }

    HttpResponse<String> send(String method, String path, String key, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (key != null) b.header("Authorization", "Bearer " + key);
        if (body != null) b.header("Content-Type", "application/json");
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> embed(String key, String model) throws Exception {
        return send("POST", "/v1/embeddings", key, "{\"model\": \"" + model + "\", \"input\": \"a\"}");
    }

    @SuppressWarnings("unchecked")
    Map<String, Map<String, Object>> apps(String key) throws Exception {
        var r = send("GET", "/v1/apps", key, null);
        assertEquals(200, r.statusCode(), r.body());
        var body = (Map<String, Object>) FornaxServerTest.json(r);
        assertEquals("list", body.get("object"));
        var out = new java.util.LinkedHashMap<String, Map<String, Object>>();
        for (Object o : (List<Object>) body.get("data")) {
            var app = (Map<String, Object>) o;
            out.put((String) app.get("name"), app);
        }
        return out;
    }

    static long number(Map<String, Object> app, String field) { return ((Number) app.get(field)).longValue(); }

    static ModelPool.Entry entry(String key, long bytes, boolean loaded) {
        return new ModelPool.Entry(key, bytes, loaded, false, NOW, false, Double.NaN, false);
    }

    /**
     * Each key's requests, the GPU time its calls held and the models its calls loaded that are still loaded, with
     * their memory, and when it last called; a key that hasn't called is listed with nothing used. The pool's key
     * gives each model's id and kind.
     */
    @Test void eachKeysRequestsGpuTimeModelsAndLastUse() throws Exception {
        Path f = dir.resolve("keys");
        String laptop = ApiKeys.create(f, "laptop", org.fornax4j.api.Priority.BATCH).reveal();
        String phone = ApiKeys.add(f, "phone");
        ApiKeys.add(f, "unused");
        // each embedding holds the GPU 250 ms and loads its model, as an in-process call tells its caller's meter
        engines.duringEmbed = model -> {
            Metering.gpuHeld(Duration.ofMillis(250));
            Metering.loadNumbered("EMBEDDING:" + model);
            Metering.modelLoaded("EMBEDDING:" + model, 0);
        };
        engines.pool = List.of(entry("EMBEDDING:m1", 1000, true), entry("EMBEDDING:m2", 2000, true),
                entry("EMBEDDING:gone", 3000, false), entry("CHAT:at-start", 5000, true));
        start(FornaxServer.builder().keysFile(f));
        assertEquals(200, embed(laptop, "m1").statusCode());
        assertEquals(200, embed(laptop, "m1").statusCode());
        assertEquals(200, embed(phone, "m2").statusCode());
        assertEquals(200, embed(phone, "gone").statusCode());   // loaded, since unloaded: not listed
        assertEquals(401, embed("fxk_wrong", "m1").statusCode());   // refused: no app's

        var apps = apps(laptop);
        assertEquals(List.of("laptop", "phone", "unused"), List.copyOf(apps.keySet()), "by name; never the refused one");
        var l = apps.get("laptop");
        assertEquals(2, number(l, "requests"));
        assertEquals(500, number(l, "gpu_ms"));
        assertEquals(List.of(Map.of("id", "m1", "kind", "embedding", "memory_bytes", 1000L)), l.get("models"));
        assertEquals(1000, number(l, "memory_bytes"));
        assertEquals(NOW.toString(), l.get("last_used"));
        var p = apps.get("phone");
        assertEquals(2, number(p, "requests"));
        assertEquals(500, number(p, "gpu_ms"));
        assertEquals(List.of(Map.of("id", "m2", "kind", "embedding", "memory_bytes", 2000L)), p.get("models"));
        assertEquals(2000, number(p, "memory_bytes"));
        var u = apps.get("unused");
        assertEquals(0, number(u, "requests"));
        assertEquals(0, number(u, "gpu_ms"));
        assertEquals(List.of(), u.get("models"));
        assertEquals(0, number(u, "memory_bytes"));
        assertNull(u.get("last_used"));
        assertTrue(u.containsKey("last_used"), "said, as null");

        // a model loaded by another app is that app's from then on; the route's own request is counted once answered
        assertEquals(200, embed(phone, "m1").statusCode());
        apps = apps(phone);
        assertEquals(3, number(apps.get("laptop"), "requests"), "its earlier GET /v1/apps too");
        assertEquals(List.of(), apps.get("laptop").get("models"));
        assertEquals(List.of("m1", "m2"), ((List<?>) apps.get("phone").get("models")).stream()
                .map(m -> ((Map<?, ?>) m).get("id")).toList());
        assertEquals(3000, number(apps.get("phone"), "memory_bytes"));
        assertEquals(750, number(apps.get("phone"), "gpu_ms"));

        KeysServerTest.assertNeverLogged(logged, laptop, phone);
    }

    /** Behind the same checks as every route: a key, when the server takes keys; GET only, and never a key in the reply. */
    @Test void itsChecksAreEveryRoutes() throws Exception {
        Path f = dir.resolve("keys");
        String laptop = ApiKeys.add(f, "laptop");
        start(FornaxServer.builder().keysFile(f));
        assertEquals(401, send("GET", "/v1/apps", null, null).statusCode());
        var refused = send("GET", "/v1/apps", "fxk_" + "A".repeat(43), null);
        assertEquals(401, refused.statusCode());
        assertTrue(refused.body().contains("invalid_api_key"), refused.body());
        var post = send("POST", "/v1/apps", laptop, "{}");
        assertEquals(405, post.statusCode());
        assertEquals("GET, HEAD", post.headers().firstValue("Allow").orElse(null));
        assertEquals(405, send("DELETE", "/v1/apps", laptop, null).statusCode());
        var ok = send("GET", "/v1/apps", laptop, null);
        assertEquals(200, ok.statusCode());
        assertFalse(ok.body().contains(laptop) || ok.body().contains(ApiKeysTest.hex(laptop)) || ok.body().contains("sha256"),
                ok.body());
        assertEquals(200, send("HEAD", "/v1/apps", laptop, null).statusCode());
        assertEquals("GET, HEAD", FornaxServer.allowed("/v1/apps"));
        assertTrue(logged.stream().anyMatch(s -> s.startsWith("GET /v1/apps 200 ") && s.endsWith(" key=laptop")), logged.toString());
    }

    /** A keyless server's callers are one app, (open), listed from the start; a preflight is no app's request. */
    @Test void aKeylessServerListsOpen() throws Exception {
        start(FornaxServer.builder().corsOrigin("https://app.example"));
        var apps = apps(null);
        assertEquals(List.of("(open)"), List.copyOf(apps.keySet()));
        assertEquals(0, number(apps.get("(open)"), "requests"));
        assertEquals(200, embed(null, "m1").statusCode());
        var preflight = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/embeddings"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).header("Origin", "https://app.example")
                .header("Access-Control-Request-Method", "POST").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(204, preflight.statusCode());
        assertEquals(2, number(apps(null).get("(open)"), "requests"), "the first list and the embedding, not the preflight");
    }

    /** --api-key's key is default, and the discovery token's (discovery), as the log names them. */
    @Test void theApiKeyAndTheDiscoveryTokenAreAppsLikeAnyOther() throws Exception {
        start(FornaxServer.builder().apiKey("sk-chosen").dataDir(dir).discovery(true));
        String token = ServerDiscovery.read(ServerDiscovery.hostDir(dir).resolve("server.json")).orElseThrow().token().reveal();
        assertEquals(200, embed(token, "m1").statusCode());
        var apps = apps("sk-chosen");
        assertEquals(List.of("(discovery)", "default"), List.copyOf(apps.keySet()));
        assertEquals(1, number(apps.get("(discovery)"), "requests"));
        assertEquals(0, number(apps.get("default"), "requests"), "its own list is counted once answered");
    }

    /** The figures alone: GPU time summed in nanoseconds and shown in whole milliseconds, a negative hold none. */
    @Test void appUsageCountsWhatItsMetersAreTold() {
        var usage = new AppUsage(InstantSource.fixed(NOW));
        var a = usage.app("a");
        assertSame(a, usage.app("a"), "one per name");
        a.gpu(Duration.ofNanos(1_400_000));
        a.gpu(Duration.ofNanos(700_000));
        a.gpu(Duration.ofMillis(-5));
        UsageMeter.where(a, () -> {   // as the pool tells a load: numbered, then the meter told
            Metering.loadNumbered("STEMS:apps-htdemucs");
            Metering.modelLoaded("STEMS:apps-htdemucs", 1);
            Metering.loadNumbered("apps-no-kind");
            Metering.modelLoaded("apps-no-kind", 1);
        });
        var json = usage.json(List.of(), List.of(entry("STEMS:apps-htdemucs", 7, true), entry("apps-no-kind", 3, true)));
        @SuppressWarnings("unchecked")
        var first = (Map<String, Object>) ((List<?>) json.get("data")).getFirst();
        assertEquals(2, number(first, "gpu_ms"), "2.1 ms, whole");
        assertEquals(0, number(first, "requests"), "a meter's figures are no request");
        var models = (List<?>) first.get("models");
        assertEquals(2, models.size());
        assertEquals(Map.of("id", "apps-htdemucs", "kind", "stems", "memory_bytes", 7L), models.get(0));
        var noKind = (Map<?, ?>) models.get(1);
        assertEquals("apps-no-kind", noKind.get("id"));
        assertTrue(noKind.containsKey("kind") && noKind.get("kind") == null, "a pool key with no kind has none");
        assertEquals(10, number(first, "memory_bytes"));
        var again = usage.json(List.of("a", "b"), List.of());
        @SuppressWarnings("unchecked")
        var data = (List<Map<String, Object>>) again.get("data");
        assertEquals(List.of("a", "b"), data.stream().map(m -> m.get("name")).toList(), "a key not seen yet is listed");
        assertEquals(0, number(data.getFirst(), "memory_bytes"), "nothing loaded now");
    }

    /**
     * A model is the app's whose load it is loaded by now, in a real pool: one evicted and loaded again by a caller with no
     * meter (a plugin, the process the server runs in) is none's, one loaded again by another app's call that app's, and
     * one loading is no app's until its load succeeds, whoever loaded it before.
     */
    @Test void aModelIsTheAppsWhoseLoadItIsLoadedByNow() throws Exception {
        var usage = new AppUsage(InstantSource.fixed(NOW));
        var a = usage.app("a");
        var b = usage.app("b");
        String key = "CHAT:apps-reloaded";
        try (var pool = new ModelPool(100, null)) {
            UsageMeter.where(a, () -> pool.acquire(key, 10, () -> () -> {}).close());
            assertEquals(Map.of("a", List.of("apps-reloaded")), owners(usage, pool));
            assertTrue(pool.unload(key));   // evicted
            assertEquals(Map.of(), owners(usage, pool), "unloaded: nobody's");
            pool.acquire(key, 10, () -> () -> {}).close();   // loaded again with no meter set
            assertEquals(Map.of(), owners(usage, pool), "not a's: a didn't load what is loaded now");
            assertTrue(pool.unload(key));
            UsageMeter.where(b, () -> pool.acquire(key, 10, () -> () -> {}).close());
            assertEquals(Map.of("b", List.of("apps-reloaded")), owners(usage, pool));

            // b's model evicted, a's call loading it again: nobody's until that load succeeds
            assertTrue(pool.unload(key));
            var started = new java.util.concurrent.CountDownLatch(1);
            var finish = new java.util.concurrent.CountDownLatch(1);
            var loading = Thread.ofVirtual().start(() -> UsageMeter.where(a, () -> pool.acquire(key, 10, () -> {
                started.countDown();
                try { finish.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                return () -> {};
            }).close()));
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(pool.entries().stream().anyMatch(e -> e.key().equals(key) && e.loading()), "loading now");
            assertEquals(Map.of(), owners(usage, pool), "loading: not b's, nor a's yet");
            finish.countDown();
            loading.join();
            assertEquals(Map.of("a", List.of("apps-reloaded")), owners(usage, pool));
        }
    }

    /**
     * A load is numbered before the pool shows it loaded: between the two, a model the pool shows as loaded again, by a
     * caller with no meter, would still be the app's whose load was evicted.
     */
    @Test void aModelSeenLoadedIsNeverAnEarlierLoadsApp() throws Exception {
        var usage = new AppUsage(InstantSource.fixed(NOW));
        String key = "CHAT:apps-published";
        try (var pool = new ModelPool(100, null)) {
            UsageMeter.where(usage.app("a"), () -> pool.acquire(key, 10, () -> () -> {}).close());
            assertTrue(pool.unload(key));
            // its load held after the pool shows it loaded, at its progress's close, which waits for this monitor
            var held = new java.util.concurrent.CountDownLatch(1);
            var locked = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            Object[] progress = {null};
            var holder = Thread.ofPlatform().start(() -> {
                try { held.await(); } catch (InterruptedException e) { return; }
                synchronized (progress[0]) {
                    locked.countDown();
                    try { release.await(); } catch (InterruptedException e) { /* let go */ }
                }
            });
            var loading = Thread.ofPlatform().start(() -> pool.acquire(key, 10, () -> {   // no meter
                progress[0] = org.fornax4j.internal.LoadProgress.current().orElseThrow();
                held.countDown();
                try { locked.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                return () -> {};
            }).close());
            try {
                long until = System.nanoTime() + 5_000_000_000L;
                while (loading.getState() != Thread.State.BLOCKED && System.nanoTime() < until) Thread.onSpinWait();
                assertEquals(Thread.State.BLOCKED, loading.getState(), "held at its progress's close");
                assertTrue(pool.entries().stream().anyMatch(e -> e.key().equals(key) && e.loaded()), "shown loaded");
                assertEquals(Map.of(), owners(usage, pool), "not a's: a's load was evicted");
            } finally {
                release.countDown();
                loading.join();
                holder.join();
            }
            assertEquals(Map.of(), owners(usage, pool));
        }
    }

    /** Each app's models' ids, by name, for the apps that have any. */
    @SuppressWarnings("unchecked")
    static Map<String, List<Object>> owners(AppUsage usage, ModelPool pool) {
        var out = new java.util.TreeMap<String, List<Object>>();
        for (var app : (List<Map<String, Object>>) usage.json(List.of(), pool.entries()).get("data")) {
            var ids = ((List<Map<String, Object>>) app.get("models")).stream().map(m -> m.get("id")).toList();
            if (!ids.isEmpty()) out.put((String) app.get("name"), ids);
        }
        return out;
    }
}
