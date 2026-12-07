package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.DoubleSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.liberationdata.fornax.Json.get;

/**
 * A real llama.cpp load, as the server lists it and as its start reports it: Qwen3 4B, skipped unless it is in the
 * Hugging Face cache. llama.cpp reports how far its load has got, so the fraction is seen to rise from 0 to 1.
 */
class LoadStateIT {
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static final String MODEL = "qwen3-4b";

    static void assumeDownloaded() {
        assumeTrue(FornaxHub.standard().status(ModelCatalog.byName(MODEL).orElseThrow()).available(), "not downloaded: fornax pull " + MODEL);
    }

    /** Reads {@code fraction} every few milliseconds until {@code done} completes: what a progress bar would show. */
    static List<Double> sample(DoubleSupplier fraction, CompletableFuture<?> done) {
        List<Double> seen = new ArrayList<>();
        while (!done.isDone()) {
            double f = fraction.getAsDouble();
            if (!Double.isNaN(f)) seen.add(f);
            try { Thread.sleep(5); } catch (InterruptedException e) { throw new RuntimeException(e); }
        }
        return seen;
    }

    static void rising(List<Double> seen) {
        assertFalse(seen.isEmpty(), "llama.cpp said how far its load had got");
        for (int i = 0; i < seen.size(); i++) {
            assertTrue(seen.get(i) >= 0 && seen.get(i) <= 1, seen::toString);
            if (i > 0) assertTrue(seen.get(i) >= seen.get(i - 1), seen::toString);
        }
        // It rises, unless the load was over before the first sample: on Metal the weights are mapped rather than
        // copied, and llama.cpp's report goes from part way to 1 within a millisecond, so every sample can be 1
        assertTrue(seen.getLast() > seen.getFirst() || seen.size() == 1 || seen.getFirst() == 1.0, seen::toString);
    }

    @Test void theStartSaysWhichModelLoadsAndHowFar() throws Exception {
        assumeDownloaded();
        List<String> told = new CopyOnWriteArrayList<>();
        var fractions = new CompletableFuture<DoubleSupplier>();
        var started = new CompletableFuture<Void>();
        var seen = CompletableFuture.supplyAsync(() -> sample(fractions.join(), started), Thread::startVirtualThread);
        try (var server = FornaxServer.builder().port(0).model(MODEL)
                .preloading((model, index, count, fraction) -> { told.add(model + " " + index + "/" + count); fractions.complete(fraction); })
                .build()) {
            server.start();
            started.complete(null);
            assertEquals(List.of(MODEL + " 0/1"), told);
            rising(seen.get());
            Object m = Json.parse(HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models/" + MODEL))
                    .build(), HttpResponse.BodyHandlers.ofString()).body());
            assertEquals(Map.of("status", "loaded"), get(m, "state"));
        }
    }

    /** A load a request starts is listed as loading, with its progress, by the time it is loaded. */
    @Test void aRequestsLoadIsListedAsLoadingThenLoaded() throws Exception {
        assumeDownloaded();
        try (var server = FornaxServer.builder().port(0).build().start()) {
            String base = "http://127.0.0.1:" + server.port() + "/v1";
            Map<?, ?> before = state(base);
            assertEquals("not_loaded", before.get("status"));
            var answered = HTTP.sendAsync(HttpRequest.newBuilder(URI.create(base + "/chat/completions")).POST(HttpRequest.BodyPublishers
                    .ofString("{\"model\": \"" + MODEL + "\", \"max_tokens\": 1, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            // the state before the request, as the load may start before the first poll below (#492)
            List<Map<?, ?>> states = new ArrayList<>(List.of(before));
            while (!answered.isDone()) {
                Map<?, ?> s = state(base);
                if (states.isEmpty() || !states.getLast().equals(s)) states.add(s);
                Thread.sleep(5);
            }
            assertEquals(200, answered.get().statusCode(), answered.get().body());
            assertEquals("loaded", state(base).get("status"));
            List<Object> statuses = states.stream().map(s -> (Object) s.get("status")).distinct().toList();
            assertEquals(List.of("not_loaded", "loading", "loaded"), statuses.subList(0, Math.min(3, statuses.size())), states::toString);
            rising(states.stream().filter(s -> s.containsKey("progress")).map(s -> ((Number) s.get("progress")).doubleValue()).toList());
        }
    }

    static Map<?, ?> state(String base) throws Exception {
        var r = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/models/" + MODEL)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        return (Map<?, ?>) get(Json.parse(r.body()), "state");
    }
}
