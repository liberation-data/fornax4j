package org.fornax4j.server;

import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.llama.Devices;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code /health}'s devices, listed off the request path (#1280): the server is announced once they are listed, or
 * without them after its wait when a listing hangs, and {@code /health} answers from the last listing, starting the next
 * in the background, one at a time, as each load and unload does.
 */
class DeviceListingTest {
    static final Devices.Device GPU = new Devices.Device("Vulkan0", "Test GPU", "Vulkan", Devices.Type.GPU,
            Optional.empty(), 16_000_000_000L, 12_000_000_000L);

    @TempDir Path data;
    final List<String> logged = new CopyOnWriteArrayList<>();
    final HttpClient http = HttpClient.newHttpClient();
    final List<FornaxServer> servers = new ArrayList<>();

    /** Engines whose listing is counted, and waits, while {@link #hold} is set, until it is let go. */
    static final class Listing extends StubEngines {
        final AtomicInteger listed = new AtomicInteger();
        volatile long sleepMillis;
        volatile CountDownLatch hold;

        @Override public List<Devices.Device> devices() {
            listed.incrementAndGet();
            try {
                if (sleepMillis > 0) Thread.sleep(sleepMillis);
                CountDownLatch h = hold;
                if (h != null) h.await();
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return super.devices();
        }
    }

    FornaxServer start(FornaxServer.Builder b) throws Exception {
        var s = b.build().start();
        servers.add(s);
        return s;
    }

    FornaxServer.Builder builder(Engines engines) {
        return FornaxServer.builder().port(0).engines(engines).log(logged::add).dataDir(data).discovery(true);
    }

    @AfterEach void stop() { servers.forEach(FornaxServer::close); }

    HttpResponse<String> health(FornaxServer s) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + "/health"))
                .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    static Map<String, Object> object(HttpResponse<String> r) {
        return org.fornax4j.api.internal.Json.map(org.fornax4j.api.internal.Json.parse(r.body()));
    }

    static List<Object> devices(HttpResponse<String> r) {
        return org.fornax4j.api.internal.Json.list(object(r).get("devices"));
    }

    /** Waits for {@code done}, 10 s at most. */
    static void until(BooleanSupplier done, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("not in 10 s: " + what);
            Thread.sleep(5);
        }
    }

    /**
     * The regression: listing the devices takes a while the first time (it loads the engine library), and the server
     * was announced before, so the first /health took the listing's time, past what find gives it (2 s, less than this
     * listing's). Now it is announced once they are listed, and answers at once.
     */
    @Test void aSlowListingIsDoneBeforeTheServerIsAnnounced() throws Exception {
        var engines = new Listing();
        engines.sleepMillis = 2500;
        var server = start(builder(engines));
        var found = ServerDiscovery.find(data);
        assertTrue(found.isPresent(), "found as soon as start returns, its /health not waiting on a listing");
        assertEquals(server.port(), found.get().port());
        var r = health(server);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(1, devices(r).size(), r.body());
        assertEquals("CPU", ((Map<?, ?>) devices(r).getFirst()).get("name"));
        assertNotNull(Instant.parse((String) object(r).get("memory_checked_at")), r.body());
        assertTrue(logged.stream().noneMatch(l -> l.contains("device list")), logged.toString());
    }

    /**
     * A listing that never returns (a stuck GPU driver) keeps the server from being announced only for its wait: then
     * it is announced, says why in the log, and /health answers with no devices, until the listing returns.
     */
    @Test void aStuckListingDoesntKeepTheServerFromBeingFound() throws Exception {
        var engines = new Listing();
        var stuck = new CountDownLatch(1);
        engines.hold = stuck;
        try {
            long t0 = System.nanoTime();
            var server = start(builder(engines).announceWait(Duration.ofMillis(300)));
            long tookMillis = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(tookMillis < 8000, "started after its wait, not the listing's: " + tookMillis + " ms");
            assertTrue(Files.exists(ServerDiscovery.hostDir(data).resolve("server.json")), "announced");
            assertTrue(logged.contains("warning: the device list isn't ready after 0.3 s (a GPU driver may be stuck): "
                    + "this server is announced without it, and /health lists the devices once the listing returns"),
                    logged.toString());
            assertTrue(ServerDiscovery.find(data).isPresent(), "found");
            var r = health(server);
            assertEquals(200, r.statusCode(), r.body());
            assertEquals(List.of(), devices(r), r.body());
            assertTrue(object(r).containsKey("memory_checked_at") && object(r).get("memory_checked_at") == null,
                    "none read yet: " + r.body());
            assertEquals(1, engines.listed.get(), "no listing beside the one stuck");
            engines.devices = List.of(GPU);
            stuck.countDown();
            until(() -> {
                try { return devices(health(server)).size() == 1; }
                catch (Exception e) { throw new AssertionError(e); }
            }, "the devices listed once the listing returns");
            assertEquals("Vulkan0", ((Map<?, ?>) devices(health(server)).getFirst()).get("name"));
        } finally {
            stuck.countDown();
        }
    }

    /**
     * Many requests while a listing runs start no other then, and one more once it ends: one at a time, and however
     * often /health is asked meanwhile, one follow-up.
     */
    @Test void healthStartsOneListingAtATime() throws Exception {
        var engines = new Listing();
        var server = start(builder(engines));
        assertEquals(1, engines.listed.get(), "the first, at start");
        var held = new CountDownLatch(1);
        var followUp = new CountDownLatch(1);
        engines.hold = held;
        try {
            assertEquals(200, health(server).statusCode());   // starts the next, which waits
            until(() -> engines.listed.get() == 2, "the next listing started");
            for (int i = 0; i < 20; i++) {
                var r = health(server);
                assertEquals(200, r.statusCode(), r.body());
                assertEquals(1, devices(r).size(), "the last listing's: " + r.body());
            }
            assertEquals(2, engines.listed.get(), "none started while one runs");
            engines.hold = followUp;
            held.countDown();
            until(() -> engines.listed.get() == 3, "one follow-up, once the listing ended");
            followUp.countDown();
            Thread.sleep(200);   // what would start a fourth, were one queued, has had its time
            assertEquals(3, engines.listed.get(), "twenty requests meanwhile, one follow-up");
        } finally {
            held.countDown();
            followUp.countDown();
        }
    }

    /**
     * A load while a listing runs is listed once it ends, without a /health asking: the listing under way may have read
     * the memory before the load.
     */
    @Test void aLoadDuringAListingIsListedOnceItEnds() throws Exception {
        var engines = new Listing();
        var server = start(builder(engines));
        var held = new CountDownLatch(1);
        engines.hold = held;
        try {
            assertEquals(200, health(server).statusCode());   // starts a listing, which waits
            until(() -> engines.listed.get() == 2, "the listing started");
            engines.devices = List.of(GPU);
            var load = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port()
                    + "/v1/models/qwen3-4b/load")).POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, load.statusCode(), load.body());
            assertEquals(2, engines.listed.get(), "none started beside it");
            engines.hold = null;
            held.countDown();
            until(() -> engines.listed.get() == 3, "listed again after the load, no /health asking");
        } finally {
            held.countDown();
        }
        until(() -> {
            try { return devices(health(server)).size() == 1; }
            catch (Exception e) { throw new AssertionError(e); }
        }, "the load's listing returned");
        assertEquals("Vulkan0", ((Map<?, ?>) devices(health(server)).getFirst()).get("name"));
    }

    /**
     * A load while a listing is stuck, from the start (a GPU driver that doesn't answer), completes: the listing it asks
     * for waits its turn in the background, and the load never waits for a listing.
     */
    @Test void aLoadCompletesWhileAListingIsStuck() throws Exception {
        var engines = new Listing();
        var stuck = new CountDownLatch(1);
        engines.hold = stuck;
        try {
            var server = start(builder(engines).announceWait(Duration.ofMillis(300)));
            assertEquals(1, engines.listed.get(), "the start's, stuck");
            var load = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port()
                    + "/v1/models/qwen3-4b/load")).timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.noBody())
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, load.statusCode(), load.body());
            assertEquals(1, engines.listed.get(), "the load's listing waits for the stuck one");
            stuck.countDown();
            until(() -> engines.listed.get() == 2, "the load's listing, once the stuck one returned");   // no /health asked
            assertEquals(200, health(server).statusCode());
        } finally {
            stuck.countDown();
        }
    }

    /** A listing that fails keeps the last that returned: its devices, and when their memory was read. */
    @Test void aFailedListingKeepsTheLast() throws Exception {
        var engines = new Listing();
        var server = start(builder(engines));
        engines.devices = null;   // the next listing throws
        var first = health(server);   // the start's listing, and the next started
        assertEquals(1, devices(first).size(), first.body());
        Object checked = object(first).get("memory_checked_at");
        assertNotNull(checked, first.body());
        until(() -> {
            try { return health(server).statusCode() == 200 && engines.listed.get() >= 3; }
            catch (Exception e) { throw new AssertionError(e); }
        }, "two more listings, the first of them done");
        var r = health(server);
        assertEquals(devices(first), devices(r), r.body());
        assertEquals(checked, object(r).get("memory_checked_at"), r.body());
    }

    /** A load or an unload lists the devices again, in the background, without a /health asking. */
    @Test void aLoadListsTheDevicesAgain() throws Exception {
        var engines = new Listing();
        var server = start(builder(engines));
        assertEquals(1, engines.listed.get());
        engines.devices = List.of(GPU);
        var load = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port()
                + "/v1/models/qwen3-4b/load")).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, load.statusCode(), load.body());
        until(() -> engines.listed.get() == 2, "listed after the load");
        until(() -> {
            try { return devices(health(server)).size() == 1 && engines.listed.get() >= 2; }
            catch (Exception e) { throw new AssertionError(e); }
        }, "the load's listing returned");
        assertEquals("Vulkan0", ((Map<?, ?>) devices(health(server)).getFirst()).get("name"));
    }

    /** The server's own engines tell of each load and unload: their pool's ({@code ModelPool.onChange}). */
    @Test void theEnginesPoolTellsOfEachLoadAndUnload(@TempDir Path models) throws Exception {
        var server = TestEngines.builder(models, "qwen3-0.6b").port(0).log(s -> {}).build();
        servers.add(server);
        var told = new AtomicInteger();
        server.engines().onLoadsChanged(told::incrementAndGet);   // beside the server's own listing
        server.engines().manage("qwen3-0.6b", LocalProvider.Action.LOAD);
        assertEquals(1, told.get(), "the load");
        server.engines().manage("qwen3-0.6b", LocalProvider.Action.UNLOAD);
        assertEquals(2, told.get(), "the unload");
    }

    /**
     * A close while the start waits for a stuck listing ends the wait: the start returns at once, the server not
     * announced, and without the warning that it is announced without its devices.
     */
    @Test void aCloseEndsTheStartsWait() throws Exception {
        var engines = new Listing();
        var stuck = new CountDownLatch(1);
        engines.hold = stuck;
        try {
            var server = builder(engines).announceWait(Duration.ofSeconds(30)).build();
            servers.add(server);
            var started = new CompletableFuture<FornaxServer>();
            Thread.ofPlatform().daemon().start(() -> {
                try { started.complete(server.start()); } catch (Throwable t) { started.completeExceptionally(t); }
            });
            until(() -> {
                try { return health(server).statusCode() == 200; } catch (Exception e) { return false; }
            }, "serving, its start waiting for the listing");
            server.close();
            started.get(5, TimeUnit.SECONDS);
            assertFalse(Files.exists(ServerDiscovery.hostDir(data).resolve("server.json")), "not announced");
            assertTrue(logged.stream().noneMatch(l -> l.contains("device list")), logged.toString());
        } finally {
            stuck.countDown();
        }
    }

    static void await(CountDownLatch latch) {
        try { latch.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** A follow-up asked for while a listing runs isn't listed once closed, and no listing starts after. */
    @Test void aCloseStartsNoMoreListings() throws Exception {
        var count = new AtomicInteger();
        var held = new CountDownLatch(1);
        var listing = new DeviceListing(() -> {
            count.incrementAndGet();
            await(held);
            return List.of(GPU);
        }, InstantSource.system());
        listing.start();
        until(() -> count.get() == 1, "the first listing started");
        listing.refresh();   // queued, for once it ends
        listing.close();
        assertTrue(listing.awaitFirst(Duration.ZERO), "a close ends the wait for the first");
        held.countDown();
        until(() -> listing.last() != null, "the listing under way returned");
        listing.refresh();
        Thread.sleep(200);   // what would start another has had its time
        assertEquals(1, count.get(), "no follow-up, and no listing, once closed");
    }

    /**
     * A listing that throws an Error other than a LinkageError ends: the first is then of no devices, and a later
     * listing still starts.
     */
    @Test void anErrorInAListingDoesntStopTheNext() throws Exception {
        var count = new AtomicInteger();
        var listing = new DeviceListing(() -> {
            if (count.incrementAndGet() == 1) throw new AssertionError("a test's Error, on purpose");
            return List.of(GPU);
        }, InstantSource.system());
        listing.start();
        assertEquals(List.of(), listing.first().get(5, TimeUnit.SECONDS));
        until(() -> { listing.refresh(); return listing.last() != null; }, "listed again after the Error");
        assertEquals(List.of(GPU), listing.last().devices());
    }

    /**
     * An engine library that can't be loaded lists no devices, and the follow-up asked for meanwhile still runs;
     * {@code memory_checked_at} is the clock's, to the millisecond.
     */
    @Test void aLinkageErrorListsNoneAndTheFollowUpRuns() throws Exception {
        var count = new AtomicInteger();
        var held = new CountDownLatch(1);
        var listing = new DeviceListing(() -> {
            if (count.incrementAndGet() == 1) {
                await(held);
                throw new UnsatisfiedLinkError("no engine library");
            }
            return List.of(GPU);
        }, InstantSource.fixed(Instant.parse("2026-12-25T09:14:03.512345Z")));
        listing.start();
        until(() -> count.get() == 1, "the first listing started");
        listing.refresh();   // queued, for once it ends
        held.countDown();
        assertEquals(List.of(), listing.first().get(5, TimeUnit.SECONDS));
        until(() -> listing.last() != null, "the follow-up listed");
        assertEquals(List.of(GPU), listing.last().devices());
        assertEquals(Instant.parse("2026-12-25T09:14:03.512Z"), listing.last().at());
        assertEquals(2, count.get());
    }

    /** An interrupt ends the start's wait for the first listing, and is kept. */
    @Test void anInterruptEndsTheWaitAndIsKept() {
        var held = new CountDownLatch(1);
        var listing = new DeviceListing(() -> { await(held); return List.of(); }, InstantSource.system());
        try {
            listing.start();
            Thread.currentThread().interrupt();
            long t0 = System.nanoTime();
            assertFalse(listing.awaitFirst(Duration.ofSeconds(30)));
            assertTrue(Thread.interrupted(), "kept");
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5), "at once");
        } finally {
            held.countDown();
            listing.close();
        }
    }

    /** The wait as the log says it. */
    @Test void secondsAsTheLogSaysThem() {
        assertEquals("10", FornaxServer.seconds(FornaxServer.ANNOUNCE_WAIT));
        assertEquals("0.3", FornaxServer.seconds(Duration.ofMillis(300)));
        assertEquals("1.25", FornaxServer.seconds(Duration.ofMillis(1250)));
    }
}
