package org.fornax4j.server;

import org.fornax4j.ModelPool;
import org.fornax4j.api.UsageMeter;
import org.fornax4j.api.internal.Metering;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Which app, by the name of the key it calls with, used what since the server started, for {@code GET /v1/apps}
 * (#940): the requests it was let in for, the GPU time its calls held, the models its calls loaded that are still loaded,
 * and when it last called. In memory only: a restart starts it again. A keyless server's callers are one app,
 * {@value #OPEN}; the discovery token's is {@value Discovery#KEY_NAME}, and {@code --api-key}'s
 * {@value ApiKeys#DEFAULT_NAME}, as the log names them.
 *
 * <p>The GPU time and the loads reach it through the request's meter ({@link UsageMeter#where}), set around the route
 * on the request's thread and carried by the engines to the threads that run its calls: each call's turn of the GPU
 * gate, less its waits ({@link UsageMeter#gpu}), and each model a call loaded ({@link UsageMeter#loaded}). A model is
 * the app's whose call made the load it is loaded by now ({@link Metering#loads} tells one load from the next): one
 * loaded since by anything with no meter (at start by {@code -m} or a pin restored, by a plugin, by the process the
 * server runs in, by another pool in it) is none's, as is one loading until its load succeeds. Its memory is the
 * pool's figure for it now, so a model unloaded since is no longer listed.
 */
final class AppUsage {
    /** The name a keyless server's callers go by: one no key can have. */
    static final String OPEN = "(open)";

    private final InstantSource clock;
    private final Map<String, App> apps = new ConcurrentHashMap<>();
    /** Each model's pool key, as {@code CHAT:qwen3-4b}, to the app whose call loaded it last, and which load that was. */
    private final Map<String, Load> loadedBy = new ConcurrentHashMap<>();

    /** A load an app's call made: its app's name, and its number among the model's loads ({@link Metering#loads}). */
    private record Load(String app, long number) {}

    AppUsage(InstantSource clock) { this.clock = clock; }

    /**
     * One app's counts, and its meter. The names it is made for are bounded: the keys the server takes, and the two
     * names above, so a caller can't grow the map.
     */
    final class App implements UsageMeter {
        final String name;
        final AtomicLong requests = new AtomicLong();
        final AtomicLong gpuNanos = new AtomicLong();
        volatile Instant lastUsed;

        App(String name) { this.name = name; }

        @Override public void gpu(Duration held) { gpuNanos.addAndGet(Math.max(0, held.toNanos())); }

        /** Told on the loading thread, right after the load is numbered, under the pool's lock on the model's loads. */
        @Override public void loaded(String model, long bytes) { loadedBy.put(model, new Load(name, Metering.loads(model))); }

        /** A request of its was let in: counted, whatever its answer, and its time kept. */
        void served() {
            requests.incrementAndGet();
            lastUsed = clock.instant();
        }
    }

    /** The app of this name, made the first time it is asked for. */
    App app(String name) { return apps.computeIfAbsent(name, App::new); }

    /**
     * {@code GET /v1/apps}'s body: {@code {"object": "list", "data": [...]}}, an entry per app, by name, for each app
     * that has called since the start and each key the server takes now ({@code keys}, which a key that hasn't called
     * yet is listed by, with nothing used): its {@code name}, {@code requests}, {@code gpu_ms} (its calls' turns of the
     * GPU, wall time less their waits), {@code models} ({@code id}, {@code kind} and {@code memory_bytes} of each model
     * its calls loaded that is loaded now, by that load, by the pool's {@code pooled} entries), {@code memory_bytes} (theirs
     * summed), and {@code last_used} (an ISO-8601 instant, null for never).
     */
    Map<String, Object> json(Collection<String> keys, List<ModelPool.Entry> pooled) {
        Map<String, App> all = new TreeMap<>(apps);
        for (String k : keys) all.computeIfAbsent(k, App::new);   // listed, not kept: the map stays the callers'
        Map<String, List<Map<String, Object>>> models = new TreeMap<>();
        for (ModelPool.Entry e : pooled) {
            // loaded, and by the load an app made: none loaded since, by a caller with no meter either
            Load load = loadedBy.get(e.key());
            if (load == null || !e.loaded() || load.number() != Metering.loads(e.key())) continue;
            String by = load.app();
            int colon = e.key().indexOf(':');
            String id = colon < 0 ? e.key() : e.key().substring(colon + 1);
            String kind = colon < 0 ? null : e.key().substring(0, colon).toLowerCase(Locale.ROOT);
            models.computeIfAbsent(by, k -> new ArrayList<>()).add(Json.obj("id", id, "kind", kind,
                    "memory_bytes", e.sizeBytes()));
        }
        List<Object> data = new ArrayList<>();
        for (App a : all.values()) {
            List<Map<String, Object>> mine = models.getOrDefault(a.name, List.of());
            long bytes = mine.stream().mapToLong(m -> ((Number) m.get("memory_bytes")).longValue()).sum();
            Instant last = a.lastUsed;
            data.add(Json.obj("name", a.name, "requests", a.requests.get(), "gpu_ms", a.gpuNanos.get() / 1_000_000,
                    "models", mine, "memory_bytes", bytes, "last_used", last == null ? null : last.toString()));
        }
        return Json.obj("object", "list", "data", data);
    }
}
