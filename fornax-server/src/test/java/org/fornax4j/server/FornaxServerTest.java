package org.fornax4j.server;

import org.fornax4j.gpu.WorkClass;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.fornax4j.Audio;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.PullListener;
import org.fornax4j.llama.Devices;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.fornax4j.Json.get;

/** The routes, with stand-in engines: what goes to the engine, and what comes back in OpenAI's shapes. */
class FornaxServerTest {
    private final StubEngines engines = new StubEngines();
    private FornaxServer server;
    /** What the server logged: what a caller isn't told is here. */
    private final List<String> logged = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach void start() throws Exception {
        server = FornaxServer.builder().port(0).engines(engines).log(logged::add).maxBodyBytes(1 << 20).build().start();
    }

    @AfterEach void stop() { server.close(); }

    /** A close that fails still releases await(), or {@code fornax server} would wait for ever; the failure is thrown. */
    @Test void aCloseThatFailsStillReleasesAwait() throws Exception {
        var failing = new StubEngines();
        failing.closeFails = new IllegalStateException("a provider's close failed");
        var other = FornaxServer.builder().port(0).engines(failing).log(s -> {}).build().start();
        var awaited = new java.util.concurrent.CountDownLatch(1);
        Thread waiter = Thread.ofVirtual().start(() -> {
            try { other.await(); awaited.countDown(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        assertSame(failing.closeFails, assertThrows(IllegalStateException.class, other::close));
        assertTrue(awaited.await(5, java.util.concurrent.TimeUnit.SECONDS), "await() returned");
        waiter.join();
    }

    /**
     * A port in use fails the build with a BindException, which a caller can tell apart and try another port after
     * (Fornax4j Studio's server in its backend, #734): so the model pool the build made is closed, its reaper thread
     * with it, and no try leaves one behind.
     */
    @Test void aPortInUseFailsTheBuildAndLeavesNoModelPool() throws Exception {
        long before = reapers();
        try (var taken = new java.net.ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            var b = FornaxServer.builder().port(taken.getLocalPort()).budgetBytes(1L << 30)
                    .idleTimeout(Duration.ofMinutes(5)).log(s -> {});
            assertThrows(java.net.BindException.class, b::build);
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);   // shutdownNow() ends the thread soon after
        while (reapers() > before && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(before, reapers(), "the failed build's model pool was closed");
    }

    /** The model pools' reaper threads alive in this JVM. */
    private static long reapers() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().equals("fornax-model-pool-reaper")).count();
    }

    HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> getPath(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    static Object json(HttpResponse<String> r) { return org.fornax4j.Json.parse(r.body()); }

    /** The data: lines of a stream, parsed, up to (not including) [DONE], which must end it. */
    static List<Object> events(String body) {
        List<Object> out = new ArrayList<>();
        boolean done = false;
        for (String block : body.split("\n\n")) {
            if (block.isBlank() || block.startsWith(":")) continue;
            assertTrue(block.startsWith("data: "), block);
            assertFalse(done, "nothing after [DONE]");
            String data = block.substring(6);
            if (data.equals("[DONE]")) { done = true; continue; }
            out.add(org.fornax4j.Json.parse(data));
        }
        assertTrue(done, "the stream ends with data: [DONE]");
        return out;
    }

    /**
     * /health's answer once one satisfies {@code ok}: each request starts the devices' next listing, in the background,
     * for a later one to say (#1280).
     */
    HttpResponse<String> healthUntil(java.util.function.Predicate<HttpResponse<String>> ok) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        HttpResponse<String> r;
        do {
            r = getPath("/health");
            if (ok.test(r)) return r;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        return fail("not seen in 10 s: " + r.body());
    }

    /**
     * /health names the devices models run on: each one's backend, type, driver (null where its backend can't say),
     * memory and label; with free memory read again after each request, in the background, and when it was read.
     */
    @Test void healthNamesTheDevices() throws Exception {
        engines.devices = List.of(
                new Devices.Device("Vulkan0", "AMD Radeon 8060S Graphics", "Vulkan", Devices.Type.INTEGRATED_GPU,
                        Optional.of(new Devices.Driver("radv", "Mesa 26.2.8")), 96_000_000_000L, 90_000_000_000L),
                new Devices.Device("CPU", "AMD RYZEN AI MAX+ 395", "CPU", Devices.Type.CPU, Optional.empty(), 128_000_000_000L, 1));
        var r = healthUntil(h -> ((List<?>) get(json(h), "devices")).size() == 2);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(2, ((List<?>) get(json(r), "devices")).size(), r.body());
        assertEquals("Vulkan0", get(json(r), "devices", 0, "name"));
        assertEquals("AMD Radeon 8060S Graphics", get(json(r), "devices", 0, "description"));
        assertEquals("Vulkan", get(json(r), "devices", 0, "backend"));
        assertEquals("integrated_gpu", get(json(r), "devices", 0, "type"));
        assertEquals("radv", get(json(r), "devices", 0, "driver", "name"));
        assertEquals("Mesa 26.2.8", get(json(r), "devices", 0, "driver", "info"));
        assertEquals(96_000_000_000L, ((Number) get(json(r), "devices", 0, "memory_total")).longValue());
        assertEquals(90_000_000_000L, ((Number) get(json(r), "devices", 0, "memory_free")).longValue());
        assertEquals("AMD Radeon 8060S Graphics (Vulkan, radv Mesa 26.2.8, 96 GB)", get(json(r), "devices", 0, "label"));
        assertEquals("cpu", get(json(r), "devices", 1, "type"));
        var cpu = (java.util.Map<?, ?>) get(json(r), "devices", 1);
        assertTrue(cpu.containsKey("driver") && cpu.get("driver") == null, "said absent, not left out: " + r.body());
        var checked = java.time.Instant.parse((String) get(json(r), "memory_checked_at"));
        engines.devices = List.of(new Devices.Device("CPU", "AMD RYZEN AI MAX+ 395", "CPU", Devices.Type.CPU, Optional.empty(), 128_000_000_000L, 7));
        var again = healthUntil(h -> ((Number) get(json(h), "devices", 0, "memory_free")).longValue() == 7L);
        assertFalse(java.time.Instant.parse((String) get(json(again), "memory_checked_at")).isBefore(checked),
                "read again, later: " + again.body());
    }

    /**
     * {@code GET /v1/info} (#1187): the version as server.json says it, its line by {@code CompatibilityLine} (null for
     * {@code dev}, a build run outside its jar), the plugins (none here) and {@code installed}, {@code unknown} until an
     * install records it, and {@code installed_version}, null with no {@link FornaxServer.Builder#installedVersion};
     * those fields alone, in that order. HEAD answers as GET does, without the body; another method is a 405 saying GET
     * and HEAD.
     */
    @Test void infoSaysTheVersionLinePluginsAndHowItWasInstalled() throws Exception {
        var r = getPath("/v1/info");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.headers().firstValue("Content-Type").orElse("").startsWith("application/json"), r.headers().toString());
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) json(r);
        assertEquals(List.of("version", "line", "plugins", "installed", "installed_version"),
                List.copyOf(body.keySet()), r.body());
        assertEquals(FornaxServer.version(), body.get("version"));
        assertEquals(org.fornax4j.api.CompatibilityLine.of(FornaxServer.version()).orElse(null), body.get("line"));
        assertEquals(List.of(), body.get("plugins"));
        assertEquals("unknown", body.get("installed"));
        assertTrue(body.containsKey("installed_version") && body.get("installed_version") == null, r.body());

        var head = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/info"))
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, head.statusCode());
        assertEquals("", head.body());
        var wrong = post("/v1/info", "{}");
        assertEquals(405, wrong.statusCode(), wrong.body());
        assertEquals("GET, HEAD", wrong.headers().firstValue("Allow").orElseThrow());
        assertEquals("method_not_allowed", get(json(wrong), "error", "code"));
    }

    /** {@code /v1/info}'s body for a version: a release's line, none for {@code dev}; each plugin's name and version alone. */
    @Test void infoForAVersionAndPlugins() {
        var plugins = List.of(Json.obj("name", "echo", "version", "1.2.3", "url", "http://127.0.0.1:5000"),
                Json.obj("name", "quiet", "version", null, "url", null));
        var released = FornaxServer.info("0.4.7", plugins, "unknown", null);
        assertEquals("0.4.7", released.get("version"));
        assertEquals("0.4", released.get("line"));
        assertEquals(List.of(Json.obj("name", "echo", "version", "1.2.3"), Json.obj("name", "quiet", "version", null)),
                released.get("plugins"), "without the listener's URL; a version a jar doesn't say is null");
        assertEquals("0.4", FornaxServer.info("0.4.8-SNAPSHOT", List.of(), "unknown", null).get("line"));
        var dev = FornaxServer.info("dev", List.of(), "unknown", null);
        assertTrue(dev.containsKey("line") && dev.get("line") == null, "said absent, not left out: " + dev);
        assertEquals("unknown", dev.get("installed"));
        assertEquals("install.sh", FornaxServer.info("0.4.7", List.of(), "install.sh", null).get("installed"));
        assertEquals("0.4.16", FornaxServer.info("0.4.15", List.of(), "install.sh", "0.4.16").get("installed_version"));
    }

    /**
     * {@code installed_version} (#1451): what {@link FornaxServer.Builder#installedVersion} answers, asked at each
     * request, so it changes when the install does while this server runs on; null when it says none, when it
     * throws, which never fails {@code /v1/info}, and when it isn't a version, as a record may say anything.
     */
    @Test void infoSaysTheInstalledVersionAskedAtEachRequest() throws Exception {
        var answer = new java.util.concurrent.atomic.AtomicReference<Object>("0.4.16");
        server.close();
        server = FornaxServer.builder().port(0).engines(engines).log(logged::add).installedVersion(() -> {
            Object a = answer.get();
            if (a instanceof RuntimeException e) throw e;
            return (String) a;
        }).build().start();
        var r = getPath("/v1/info");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("0.4.16", get(json(r), "installed_version"), r.body());

        answer.set("0.4.17");
        r = getPath("/v1/info");
        assertEquals("0.4.17", get(json(r), "installed_version"), "read again: " + r.body());

        answer.set(null);
        r = getPath("/v1/info");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(((Map<?, ?>) json(r)).containsKey("installed_version"), r.body());
        assertNull(get(json(r), "installed_version"), r.body());

        answer.set(new IllegalStateException("no account home"));
        r = getPath("/v1/info");
        assertEquals(200, r.statusCode(), r.body());
        assertNull(get(json(r), "installed_version"), r.body());
        assertFalse(r.body().contains("no account home"), r.body());

        answer.set("0.4.18");
        assertEquals("0.4.18", get(json(getPath("/v1/info")), "installed_version"), "and after a failure");

        // the install record's version is repeated only when it reads as one: never a path, or words to show
        for (String notAVersion : List.of("/home/alex/.local/bin/fornax", "0.4.16 (restart now)", "dev", "")) {
            answer.set(notAVersion);
            r = getPath("/v1/info");
            assertEquals(200, r.statusCode(), r.body());
            assertNull(get(json(r), "installed_version"), r.body());
        }
        answer.set(" 0.4.19-SNAPSHOT\n");
        assertEquals("0.4.19-SNAPSHOT", get(json(getPath("/v1/info")), "installed_version"), "stripped");
    }

    /** {@code installedVersion} takes a supplier, never null: its default answers null. */
    @Test void installedVersionIsASupplier() {
        var b = FornaxServer.builder();
        assertSame(b, b.installedVersion(() -> "0.4.16"));
        assertThrows(NullPointerException.class, () -> FornaxServer.builder().installedVersion(null));
    }

    /**
     * {@code installed}, which {@code fornax server} sets from the install record (#1189): an installer's short name,
     * or null for {@code unknown}; anything else is refused rather than said to clients.
     */
    @Test void installedIsAnInstallersNameOrUnknown() {
        var b = FornaxServer.builder();
        assertSame(b, b.installed("install.sh"));
        b.installed(null);
        b.installed("dnf");
        for (String bad : List.of("", "Install.sh", "a b", "x".repeat(33), "-x", "../x"))
            assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().installed(bad), bad);
    }

    /**
     * A server whose engine library can't be loaded still answers /health, with no devices, and no time their memory
     * was read.
     */
    @Test void healthWithDevicesThatCantBeListedHasNone() throws Exception {
        server.close();
        engines.devices = null;
        server = FornaxServer.builder().port(0).engines(engines).log(logged::add).build().start();
        var r = getPath("/health");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(List.of(), get(json(r), "devices"));
        assertNull(get(json(r), "memory_checked_at"), r.body());
        assertEquals("ok", get(json(r), "status"));
    }

    /** /health says the budget and where it came from: worked out from this machine unless set (#247). */
    @Test void healthSaysTheBudget() throws Exception {
        var machine = org.fornax4j.Budget.ofThisMachine();
        var r = json(getPath("/health"));
        assertEquals(machine.bytes(), ((Number) get(r, "budget", "bytes")).longValue());
        assertEquals(machine.source().name().toLowerCase(java.util.Locale.ROOT), get(r, "budget", "source"));
        assertEquals(machine.reason(), get(r, "budget", "reason"));
        assertTrue(logged.contains(machine.describe()) || logged.contains("warning: " + machine.describe()), logged.toString());
        try (var set = FornaxServer.builder().port(0).engines(new StubEngines()).budgetBytes(10L << 30).log(l -> {}).build().start()) {
            var h = json(java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                    java.net.URI.create("http://127.0.0.1:" + set.port() + "/health")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString()));
            assertEquals(Map.of("bytes", 10L << 30, "source", "set", "reason", "set"),
                    Map.of("bytes", ((Number) get(h, "budget", "bytes")).longValue(), "source", get(h, "budget", "source"),
                            "reason", get(h, "budget", "reason")));
        }
    }

    /** /health says each device's GPU gate: what runs on it now, its turns and its batch work's parks (#914). */
    @Test void healthSaysTheGpuGate() throws Exception {
        try (var t = org.fornax4j.gpu.GpuGate.of("0").enter(WorkClass.LIVE, "a test's")) {
            var r = json(getPath("/health"));
            assertEquals("live", get(r, "gpu", "0", "state"));
            assertTrue(((Number) get(r, "gpu", "0", "live_running")).intValue() >= 1, r.toString());
            assertTrue(((Number) get(r, "gpu", "0", "live_turns")).longValue() >= 1, r.toString());
            for (String k : List.of("interactive_running", "interactive_reading", "batch_running", "batch_parked",
                    "batch_waiting", "interactive_turns", "batch_turns", "parks", "yields", "parked_ms", "longest_park_ms",
                    "max_park_steps", "starved_steps", "last_job"))
                assertTrue(((Map<?, ?>) get(r, "gpu", "0")).containsKey(k), k + " in " + r);
        }
    }

    /**
     * /health says a background call holding the batch turn, and background calls waiting, under background's names
     * (#975).
     */
    @Test void healthSaysBackgroundWork() throws Exception {
        var gate = org.fornax4j.gpu.GpuGate.of("0");
        long before = ((Number) get(json(getPath("/health")), "gpu", "0", "background_turns")).longValue();
        var t = gate.enter(WorkClass.BACKGROUND, "a test's index");
        try {
            var waiting = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> gate.enter(WorkClass.BACKGROUND, "another test's index"));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (gate.stats().backgroundWaiting() < 1) {
                assertTrue(System.nanoTime() < deadline, "never queued: " + gate.stats());
                Thread.sleep(5);
            }
            var r = json(getPath("/health"));
            assertEquals("background", get(r, "gpu", "0", "state"));
            assertEquals(true, get(r, "gpu", "0", "background_running"));
            assertEquals(false, get(r, "gpu", "0", "background_parked"));
            assertEquals(1L, ((Number) get(r, "gpu", "0", "background_waiting")).longValue());
            assertEquals(false, get(r, "gpu", "0", "batch_running"), "batch's own, not background's");
            assertEquals(before + 1, ((Number) get(r, "gpu", "0", "background_turns")).longValue());
            t.close();
            waiting.get(10, TimeUnit.SECONDS).close();
        } finally {
            t.close();   // idempotent: given back on a failure too, for the tests after
        }
    }

    /**
     * {@code X-Fornax-Priority} sets the class a request's engine calls run at, lowered to it from their own, never
     * raised: an embedding is interactive, so {@code batch} and {@code background} lower it, and {@code live} is taken
     * as asking for no more than its own, as a client may send one header on every request (#975).
     */
    @Test void thePriorityHeaderLowersARequestsCallsNeverRaisesThem() throws Exception {
        var sent = new java.util.LinkedHashMap<String, org.fornax4j.api.Priority>();
        sent.put("live", org.fornax4j.api.Priority.INTERACTIVE);
        sent.put("interactive", org.fornax4j.api.Priority.INTERACTIVE);
        sent.put("batch", org.fornax4j.api.Priority.BATCH);
        sent.put("background", org.fornax4j.api.Priority.BACKGROUND);
        sent.put("Background", org.fornax4j.api.Priority.BACKGROUND);
        for (var e : sent.entrySet()) {
            engines.embedClasses.clear();
            var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/embeddings"))
                    .header("Content-Type", "application/json").header("X-Fornax-Priority", e.getKey())
                    .POST(HttpRequest.BodyPublishers.ofString("{\"input\": \"a\"}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            assertEquals(List.of(e.getValue()), engines.embedClasses, e.getKey());
        }
        engines.embedClasses.clear();
        assertEquals(200, post("/v1/embeddings", "{\"input\": \"a\"}").statusCode());
        assertEquals(List.of(org.fornax4j.api.Priority.INTERACTIVE), engines.embedClasses, "none sent: its own");
    }

    /** A class the header doesn't know is the request's mistake: a 400 that names the header, before any work. */
    @Test void aBadPriorityHeaderIsA400NamingIt() throws Exception {
        engines.embedClasses.clear();
        var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/embeddings"))
                .header("Content-Type", "application/json").header("X-Fornax-Priority", "urgent")
                .POST(HttpRequest.BodyPublishers.ofString("{\"input\": \"a\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(400, r.statusCode(), r.body());
        assertEquals("X-Fornax-Priority", get(json(r), "error", "param"));
        assertEquals("X-Fornax-Priority is urgent: it takes live, interactive, batch or background",
                get(json(r), "error", "message"));
        assertEquals(List.of(), engines.embedClasses, "no work done");
    }

    /**
     * The header takes its four names and nothing else: spaces or tabs around one are HTTP's own, but a value with
     * nothing in it (empty, blank, only commas, an empty item in a list) or with more than a name (a parameter, a second
     * word) is a 400, not a class guessed at, and not the request's own class either (#975).
     */
    @Test void thePriorityHeaderTakesItsNamesAloneWithSpacesAround() {
        java.util.function.Function<List<String>, org.fornax4j.api.Priority> read = lines -> {
            var h = new com.sun.net.httpserver.Headers();
            lines.forEach(l -> h.add("x-fornax-priority", l));
            return FornaxServer.requestedPriority(h);
        };
        assertNull(read.apply(List.of()), "none sent: the route's own class");
        assertEquals(org.fornax4j.api.Priority.BACKGROUND, read.apply(List.of("\tbackground ")));
        assertEquals(org.fornax4j.api.Priority.BATCH, read.apply(List.of(" live ,\tbatch")));
        for (String bad : List.of("", "   ", "\t", ",", " , ", "background,", ",background", "batch, ,live",
                "batch;q=1", "batch junk", "back ground", "background\u0000")) {
            var e = assertThrows(ApiError.class, () -> read.apply(List.of(bad)), "[" + bad + "]");
            assertEquals(400, e.status, bad);
            assertEquals("X-Fornax-Priority", e.param, bad);
        }
        var e = assertThrows(ApiError.class, () -> read.apply(List.of("background", "")), "an empty line after a good one");
        assertEquals(400, e.status);
    }

    /** An embedding request with these {@code X-Fornax-Priority} lines, each its own header line. */
    HttpResponse<String> embedAt(String body, String... classes) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/embeddings"))
                .header("Content-Type", "application/json");
        for (String c : classes) b.header("X-Fornax-Priority", c);
        return http.send(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * Sent twice, or as a list, the header is the lowest of its values, not the first: a proxy that adds
     * {@code background} after a client's own {@code live} keeps the request background. Any value that is none is
     * still a 400 (#975).
     */
    @Test void aPriorityHeaderSentTwiceIsTheLowestOfThem() throws Exception {
        engines.embedClasses.clear();
        assertEquals(200, embedAt("{\"input\": \"a\"}", "live", "background").statusCode());
        assertEquals(200, embedAt("{\"input\": \"a\"}", "interactive, batch").statusCode());
        assertEquals(List.of(org.fornax4j.api.Priority.BACKGROUND, org.fornax4j.api.Priority.BATCH),
                engines.embedClasses);
        var r = embedAt("{\"input\": \"a\"}", "background", "urgent");
        assertEquals(400, r.statusCode(), r.body());
        assertEquals("X-Fornax-Priority is urgent: it takes live, interactive, batch or background",
                get(json(r), "error", "message"));
        assertEquals(2, engines.embedClasses.size(), "no work done");
    }

    /** A long value is echoed cut short, as any 400's message is ({@link ApiError#MAX_MESSAGE}), never whole. */
    @Test void aLongBadPriorityHeaderIsEchoedCutShort() throws Exception {
        var r = embedAt("{\"input\": \"a\"}", "x".repeat(20_000));
        assertEquals(400, r.statusCode(), r.body());
        String message = (String) get(json(r), "error", "message");
        assertTrue(message.startsWith("X-Fornax-Priority is xxx") && message.length() <= ApiError.MAX_MESSAGE + 3,
                message.length() + " chars");
    }

    /**
     * A request's class holds for that request alone: the server's pooled threads keep none of it for the next request
     * they serve, however the request ended (here a 400 its route threw, inside the class), so a request that sends no
     * header runs at its own class even on a thread that just ran a background one (#975).
     */
    @Test void aRequestsClassDoesntOutliveItOnAPooledThread() throws Exception {
        engines.embedClasses.clear();
        engines.embedThreads.clear();
        var background = new java.util.HashSet<Thread>();
        boolean reused = false;
        for (int i = 0; i < 20; i++) {
            assertEquals(200, embedAt("{\"input\": \"a\"}", "background").statusCode());
            background.add(engines.embedThreads.getLast());
            assertEquals(400, embedAt("{\"input\": \"\"}", "background").statusCode(), "thrown inside the class");
            assertEquals(200, embedAt("{\"input\": \"a\"}").statusCode());
            assertEquals(org.fornax4j.api.Priority.INTERACTIVE, engines.embedClasses.getLast(), "request " + i);
            reused |= background.contains(engines.embedThreads.getLast());
        }
        assertTrue(reused, "no plain request ran on a thread a background one had: the test proved nothing");
    }

    /** /health's last_job is the last batch call's yields, as an object of figures, not its log line; null for none. */
    @Test void theLastBatchJobIsAnObjectOfFigures() {
        assertNull(FornaxServer.job(null));
        var j = new org.fornax4j.gpu.GpuGate.Job("IMAGE:flux2-klein", 16, 5, java.time.Duration.ofMillis(3200),
                java.time.Duration.ofMillis(1100), 0, 2, 6, java.time.Duration.ofMillis(2900));
        assertEquals(Map.of("what", "IMAGE:flux2-klein", "yield_points", 16L, "yields", 5L, "waited_ms", 3200.0,
                "longest_park_ms", 1100.0, "max_park_steps", 0L, "starved_steps", 2L, "parks", 6L, "parked_ms", 2900.0),
                FornaxServer.job(j));
        assertEquals("{\"what\":\"IMAGE:flux2-klein\",\"yield_points\":16,\"yields\":5,\"waited_ms\":3200.0,"
                + "\"longest_park_ms\":1100.0,\"max_park_steps\":0,\"starved_steps\":2,\"parks\":6,\"parked_ms\":2900.0}",
                Json.write(FornaxServer.job(j)));
    }

    /** A client that sent it again by itself would fail the model's replacement too, and that is the last one. */
    @Test void aFailedModelsAnswerAsksNoClientToSendItAgain() throws Exception {
        engines.failure = new org.fornax4j.ModelFailedException("a computation failed in /home/someone/models/m.gguf");
        var r = post("/v1/chat/completions", "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(503, r.statusCode(), r.body());
        assertEquals("model_failed", get(json(r), "error", "code"));
        assertEquals(org.fornax4j.api.ModelFailedException.FAILED, get(json(r), "error", "message"),
                "the in-process message: no path, file or pid, which the log has");
        assertFalse(r.body().contains("m.gguf"), r.body());
        assertEquals("false", r.headers().firstValue("x-should-retry").orElseThrow());
        assertTrue(r.headers().firstValue("Retry-After").isEmpty());
        assertTrue(logged.stream().anyMatch(l -> l.contains("/home/someone/models/m.gguf")),
                "the detail is logged: " + logged);
    }

    /**
     * A failed model's 503 has the fixed message whatever the engine's said: a pool key (a path), a worker's pid, the
     * backend's words. Not cut to file names, as a 500's is: none of it is the caller's.
     */
    @Test void aFailedModelsErrorSaysNothingOfTheMachine() {
        var e = ApiError.server(new org.fornax4j.ModelFailedException(
                "/home/someone/models/m.gguf doesn't fit beside a failed model's memory (worker fornax-1, pid 4242;"
                + " the cause: vk::DeviceLostError)"));
        assertEquals(503, e.status);
        assertEquals("model_failed", e.code);
        assertEquals(org.fornax4j.api.ModelFailedException.FAILED, e.getMessage());
        assertEquals(org.fornax4j.api.ModelFailedException.FAILED, get(e.body(), "error", "message"));
    }

    /**
     * The detail is logged before the error goes out, so a client that has its error finds it in the log: with the log
     * held, the reply waits for it. A failed model's 503 and a 500 (an ApiError, caught on its own) both.
     */
    @Test void aFailuresDetailIsLoggedBeforeItsReply() throws Exception {
        assertLoggedBeforeReply(new org.fornax4j.ModelFailedException("a computation failed in /home/someone/models/m.gguf"), 503);
        assertLoggedBeforeReply(ApiError.server("qwen3-4b: /home/someone/models/m.gguf: permission denied"), 500);
    }

    private void assertLoggedBeforeReply(RuntimeException failure, int status) throws Exception {
        var holding = new java.util.concurrent.CountDownLatch(1);
        var held = new java.util.concurrent.CountDownLatch(1);
        var lines = new java.util.concurrent.CopyOnWriteArrayList<String>();
        try (var s = FornaxServer.builder().port(0).engines(engines).maxBodyBytes(1 << 20).log(l -> {
                lines.add(l);
                if (l.contains("/home/someone/models/m.gguf")) {
                    held.countDown();
                    try { holding.await(30, java.util.concurrent.TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
            }).build().start()) {
            engines.failure = failure;
            var client = java.net.http.HttpClient.newHttpClient();
            var reply = client.sendAsync(java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create("http://127.0.0.1:" + s.port() + "/v1/chat/completions"))
                    .header("Content-Type", "application/json")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}"))
                    .build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            assertTrue(held.await(30, java.util.concurrent.TimeUnit.SECONDS), "the detail was logged: " + lines);
            Thread.sleep(500);
            assertFalse(reply.isDone(), "the reply waited for the log");
            holding.countDown();
            assertEquals(status, reply.get(30, java.util.concurrent.TimeUnit.SECONDS).statusCode());
        } finally {
            holding.countDown();
        }
    }

    /**
     * The pool refusing a load for want of memory is a 409 that says why, naming models by id, never by pool key or
     * directory; OpenAI's SDKs, which would send a 409 again by themselves, are told not to.
     */
    @Test void aModelThatDoesntFitIsA409SayingWhy() throws Exception {
        org.fornax4j.NoRoomException refused;
        try (var pool = new org.fornax4j.ModelPool(100, null, 0, 50)) {
            pool.acquire("CHAT:qwen3-4b", 60, () -> () -> {}).close();
            // where models load only when told to: nothing unloaded, and the budget decides before the memory is read
            refused = assertThrows(org.fornax4j.NoRoomException.class, () -> pool.hold(
                    "CHAT:/home/someone/models/big.gguf", 50, org.fornax4j.ModelPool.Admission.EXISTING));
        }
        engines.failure = refused;
        var r = post("/v1/chat/completions", "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertEquals("model", get(json(r), "error", "param"));
        String message = (String) get(json(r), "error", "message");
        assertTrue(message.startsWith("big.gguf needs "), message);
        assertTrue(message.contains(": qwen3-4b (loaded, "), message);
        assertFalse(r.body().contains("/home/someone") || r.body().contains("CHAT:"), r.body());
        assertEquals("false", r.headers().firstValue("x-should-retry").orElseThrow());
        // the figures beside the error, for a client that shows them its own way (fornax-api's NoRoomException)
        assertEquals(50, ((Number) get(json(r), "needed_bytes")).longValue());
        assertEquals(40, ((Number) get(json(r), "available_bytes")).longValue());
        assertEquals(1, ((List<?>) get(json(r), "holders")).size(), r.body());
        assertEquals("qwen3-4b", get(json(r), "holders", 0, "id"));
        assertEquals(60, ((Number) get(json(r), "holders", 0, "resident_bytes")).longValue());
        assertEquals(false, get(json(r), "holders", 0, "pinned"));
        assertEquals(false, get(json(r), "holders", 0, "in_use"));
    }

    /**
     * A holder named by a path is named by its file in the 409's message, and whole in its figures, as
     * {@code GET /v1/models} lists it, so that a client can unload it by that name.
     */
    @Test void aHolderNamedByAPathIsNamedByItsFile() throws Exception {
        org.fornax4j.NoRoomException refused;
        try (var pool = new org.fornax4j.ModelPool(100, null, 0, 50)) {
            pool.acquire("CHAT:/home/someone/models/held.gguf", 60, () -> () -> {}).close();
            refused = assertThrows(org.fornax4j.NoRoomException.class, () -> pool.hold(
                    "CHAT:qwen3-4b", 50, org.fornax4j.ModelPool.Admission.EXISTING));
        }
        engines.failure = refused;
        var r = post("/v1/chat/completions", "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("/home/someone/models/held.gguf", get(json(r), "holders", 0, "id"));
        String message = (String) get(json(r), "error", "message");
        assertTrue(message.contains(": held.gguf (loaded, "), r.body());
        assertFalse(message.contains("/home/someone"), message);
    }

    /** A failure mid-stream is told the same short message, in an error event; the detail goes to the server's log. */
    @Test void aFailedModelMidStreamIsToldTheSameMessage() throws Exception {
        engines.failure = new org.fornax4j.ModelFailedException("a computation failed in /home/someone/models/m.gguf");
        engines.failAfter = 2;
        var r = post("/v1/chat/completions", "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(200, r.statusCode());
        assertFalse(r.body().contains("m.gguf"), r.body());
        String[] blocks = r.body().strip().split("\n\n");
        Object last = org.fornax4j.Json.parse(blocks[blocks.length - 1].substring(6));
        assertEquals("model_failed", get(last, "error", "code"));
        assertEquals(org.fornax4j.api.ModelFailedException.FAILED, get(last, "error", "message"));
        assertTrue(logged.stream().anyMatch(l -> l.contains("/home/someone/models/m.gguf")), logged.toString());
    }

    /** The pool's refusal once the device is lost, which every request that needs a model loaded gets: it says to restart. */
    @Test void aLostDeviceSaysToRestartTheServer() throws Exception {
        String lost = "the model failed (rc=17): ggml_vulkan: the GPU device was lost; restart the application"
                + " (an isolation worker restarts itself)";
        engines.failure = new org.fornax4j.ModelFailedException(lost);
        var r = post("/v1/chat/completions", "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(503, r.statusCode(), r.body());
        assertEquals("model_failed", get(json(r), "error", "code"));
        assertEquals(org.fornax4j.api.ModelFailedException.DEVICE_LOST, get(json(r), "error", "message"),
                "the in-process message, which says to restart; the backend's own words are in the log");
        assertEquals("false", r.headers().firstValue("x-should-retry").orElseThrow());
    }

    @Test void aChatCompletion() throws Exception {
        var r = post("/v1/chat/completions", "{\"model\": \"qwen3-4b\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}], \"temperature\": 0.2, \"seed\": 7, \"max_tokens\": 30}");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("application/json", r.headers().firstValue("Content-Type").orElseThrow());
        Object j = json(r);
        assertEquals("chat.completion", get(j, "object"));
        assertTrue(((String) get(j, "id")).startsWith("chatcmpl-"));
        assertEquals("qwen3-4b", get(j, "model"));
        assertEquals("assistant", get(j, "choices", 0, "message", "role"));
        assertEquals("Hello!", get(j, "choices", 0, "message", "content"));
        assertEquals("stop", get(j, "choices", 0, "finish_reason"));
        assertEquals(7L, get(j, "usage", "prompt_tokens"));
        assertEquals(3L, get(j, "usage", "completion_tokens"));
        assertEquals(10L, get(j, "usage", "total_tokens"));
        Object req = org.fornax4j.Json.parse(engines.requests.get(0));
        assertEquals("Hi", get(req, "messages", 0, "content"));
        assertEquals(0.2, get(req, "temperature"));
        assertEquals(7L, get(req, "seed"));
        assertEquals(30L, get(req, "max_tokens"));
    }

    @Test void withoutAModelTheDefaultAnswers() throws Exception {
        var r = post("/v1/chat/completions", "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("qwen3-4b", get(json(r), "model"));
    }

    @Test void toolCallsPassThrough() throws Exception {
        engines.pieces = List.of();
        engines.finish = "tool_calls";
        engines.toolCalls = "[{\"id\": \"call_0\", \"type\": \"function\", \"function\": {\"name\": \"weather\", \"arguments\": \"{\\\"city\\\":\\\"Nashville\\\"}\"}}]";
        String tools = "[{\"type\": \"function\", \"function\": {\"name\": \"weather\", \"parameters\": {\"type\": \"object\"}}}]";
        var r = post("/v1/chat/completions", "{\"messages\": [{\"role\": \"user\", \"content\": \"Weather?\"}], \"tools\": " + tools + "}");
        Object j = json(r);
        assertEquals("tool_calls", get(j, "choices", 0, "finish_reason"));
        assertEquals("weather", get(j, "choices", 0, "message", "tool_calls", 0, "function", "name"));
        assertEquals("{\"city\":\"Nashville\"}", get(j, "choices", 0, "message", "tool_calls", 0, "function", "arguments"));
        // the engine's call_0 becomes an id of its own, so the next round of calls doesn't repeat it
        String id = (String) get(j, "choices", 0, "message", "tool_calls", 0, "id");
        assertTrue(id.matches("call_[0-9a-f]{24}"), id);
        String again = (String) get(json(post("/v1/chat/completions", "{\"messages\": [{\"role\": \"user\", \"content\": \"Weather?\"}], \"tools\": " + tools + "}")),
                "choices", 0, "message", "tool_calls", 0, "id");
        assertNotEquals(id, again);
        assertEquals("weather", get(org.fornax4j.Json.parse(engines.requests.get(0)), "tools", 0, "function", "name"));

        // streamed, from an engine that doesn't stream its calls: each comes whole, indexed, before the finish
        var s = post("/v1/chat/completions", "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Weather?\"}], \"tools\": " + tools + "}");
        List<Object> ev = events(s.body());
        Object calls = ev.stream().filter(e -> get(e, "choices", 0, "delta", "tool_calls") != null).findFirst().orElseThrow();
        assertEquals(0L, get(calls, "choices", 0, "delta", "tool_calls", 0, "index"));
        assertTrue(((String) get(calls, "choices", 0, "delta", "tool_calls", 0, "id")).matches("call_[0-9a-f]{24}"));
        assertEquals("function", get(calls, "choices", 0, "delta", "tool_calls", 0, "type"));
        assertEquals("weather", get(calls, "choices", 0, "delta", "tool_calls", 0, "function", "name"));
        assertEquals("tool_calls", get(ev.get(ev.size() - 1), "choices", 0, "finish_reason"));
    }

    @Test void toolCallsStreamAsTheyComeOneCallAtATime() throws Exception {
        engines.pieces = List.of();
        engines.finish = "tool_calls";
        // the engine streams two calls, then ends the second's arguments only in its whole reply
        engines.toolPieces = List.of(
                "{\"index\": 0, \"name\": \"weather\", \"arguments\": \"{\\\"ci\"}",
                "{\"index\": 0, \"arguments\": \"ty\\\":\\\"Oslo\\\"}\"}",
                "{\"index\": 1, \"name\": \"time\", \"arguments\": \"{\\\"city\"}",
                "{\"index\": 0, \"arguments\": \"late\"}");   // out of turn: the engine doesn't, and it isn't sent
        engines.toolCalls = "[{\"id\": \"call_0\", \"type\": \"function\", \"function\": {\"name\": \"weather\", \"arguments\": \"{\\\"city\\\":\\\"Oslo\\\"}\"}},"
                + " {\"id\": \"call_1\", \"type\": \"function\", \"function\": {\"name\": \"time\", \"arguments\": \"{\\\"city\\\":\\\"Tokyo\\\"}\"}},"
                + " {\"id\": \"call_2\", \"type\": \"function\", \"function\": {\"name\": \"weather\", \"arguments\": \"{}\"}}]";
        String tools = "[{\"type\": \"function\", \"function\": {\"name\": \"weather\", \"parameters\": {\"type\": \"object\"}}},"
                + " {\"type\": \"function\", \"function\": {\"name\": \"time\", \"parameters\": {\"type\": \"object\"}}}]";
        var s = post("/v1/chat/completions", "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Weather and time?\"}], \"tools\": " + tools + "}");
        assertEquals(Boolean.TRUE, get(org.fornax4j.Json.parse(engines.requests.get(0)), "stream_tool_calls"));
        List<Object> deltas = new ArrayList<>();
        for (Object e : events(s.body())) {
            List<Object> calls = Json.list(get(e, "choices", 0, "delta", "tool_calls"));
            if (calls != null) {
                assertEquals(1, calls.size(), "one call a delta");
                deltas.add(calls.get(0));
            }
        }
        // OpenAI's order: a call's index, id, type and name with no arguments, then its arguments in pieces
        List<Long> order = deltas.stream().map(d -> (Long) get(d, "index")).toList();
        assertEquals(List.of(0L, 0L, 0L, 1L, 1L, 1L, 2L), order, "each call's deltas before the next call's");
        String[] ids = new String[3], names = new String[3];
        StringBuilder[] args = {new StringBuilder(), new StringBuilder(), new StringBuilder()};
        for (Object d : deltas) {
            int i = ((Long) get(d, "index")).intValue();
            if (get(d, "id") instanceof String id) {
                assertNull(ids[i], "an id only on a call's first delta");
                ids[i] = id;
                names[i] = (String) get(d, "function", "name");
                assertEquals("function", get(d, "type"));
            } else assertNull(get(d, "function", "name"), "a name only on a call's first delta");
            args[i].append((String) get(d, "function", "arguments"));
        }
        for (String id : ids) assertTrue(id.matches("call_[0-9a-f]{24}"), id);
        assertEquals(3, java.util.Set.of(ids).size());
        assertArrayEquals(new String[] {"weather", "time", "weather"}, names);
        assertEquals("{\"city\":\"Oslo\"}", args[0].toString());
        assertEquals("{\"city\":\"Tokyo\"}", args[1].toString(), "the rest of the last streamed call from the whole reply");
        assertEquals("{}", args[2].toString(), "a call the engine didn't stream, whole");
        List<Object> ev = events(s.body());
        assertEquals("tool_calls", get(ev.get(ev.size() - 1), "choices", 0, "finish_reason"));
    }

    @Test void aStreamedChatIsOpenAIsChunksThenDone() throws Exception {
        var r = post("/v1/chat/completions", "{\"model\": \"qwen3-4b\", \"stream\": true, \"stream_options\": {\"include_usage\": true}, "
                + "\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
        List<Object> ev = events(r.body());
        String id = (String) get(ev.get(0), "id");
        for (Object e : ev) {
            assertEquals(id, get(e, "id"), "one id for the stream");
            assertEquals("chat.completion.chunk", get(e, "object"));
        }
        assertEquals("assistant", get(ev.get(0), "choices", 0, "delta", "role"));
        StringBuilder content = new StringBuilder();
        for (Object e : ev) if (get(e, "choices", 0, "delta", "content") instanceof String c) content.append(c);
        assertEquals("Hello!", content.toString());
        assertEquals("Hel", get(ev.get(1), "choices", 0, "delta", "content"), "each piece as it comes");
        Object finish = ev.get(ev.size() - 2);
        assertEquals("stop", get(finish, "choices", 0, "finish_reason"));
        Object usage = ev.get(ev.size() - 1);
        assertEquals(List.of(), get(usage, "choices"));
        assertEquals(10L, get(usage, "usage", "total_tokens"));
    }

    /**
     * The engine's count of the prompt's tokens kept from the last chat goes out as OpenAI's
     * prompt_tokens_details.cached_tokens, in a reply and in a streamed one's include_usage chunk (#1117).
     */
    @Test void aChatsUsageCarriesTheEnginesCachedTokens() throws Exception {
        engines.cachedTokens = 5;
        String hi = "\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]";
        Object j = json(post("/v1/chat/completions", "{" + hi + "}"));
        assertEquals(Map.of("cached_tokens", 5L), get(j, "usage", "prompt_tokens_details"));
        assertEquals(10L, get(j, "usage", "total_tokens"), "cached tokens are prompt tokens still, counted once");

        List<Object> ev = events(post("/v1/chat/completions",
                "{\"stream\": true, \"stream_options\": {\"include_usage\": true}, " + hi + "}").body());
        Object usage = ev.get(ev.size() - 1);
        assertEquals(List.of(), get(usage, "choices"));
        assertEquals(Map.of("cached_tokens", 5L), get(usage, "usage", "prompt_tokens_details"));
        assertEquals(10L, get(usage, "usage", "total_tokens"));

        engines.cachedTokens = 0;   // nothing kept is still a count, and goes out as one
        assertEquals(Map.of("cached_tokens", 0L),
                get(json(post("/v1/chat/completions", "{" + hi + "}")), "usage", "prompt_tokens_details"));
    }

    /** An engine that counts no cached tokens (all but llama's) gives replies without prompt_tokens_details, as before. */
    @Test void aChatsUsageHasNoPromptTokenDetailsWhenTheEngineGivesNone() throws Exception {
        String hi = "\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]";
        Object j = json(post("/v1/chat/completions", "{" + hi + "}"));
        assertEquals(List.of("prompt_tokens", "completion_tokens", "total_tokens"),
                List.copyOf(((Map<?, ?>) get(j, "usage")).keySet()));

        List<Object> ev = events(post("/v1/chat/completions",
                "{\"stream\": true, \"stream_options\": {\"include_usage\": true}, " + hi + "}").body());
        assertEquals(List.of("prompt_tokens", "completion_tokens", "total_tokens"),
                List.copyOf(((Map<?, ?>) get(ev.get(ev.size() - 1), "usage")).keySet()));
    }

    /**
     * The reasoning streams as it comes, as reasoning_content deltas before the content, when the engine marks it; an
     * engine that doesn't (jitllm) gives it whole, sent once after the content. Never in the content.
     */
    @Test void aStreamedChatSendsItsReasoningAsItComes() throws Exception {
        engines.reasoning = List.of("Greet ", "back.");
        String ask = "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";
        List<Object> ev = events(post("/v1/chat/completions", ask).body());
        assertEquals(true, get(org.fornax4j.Json.parse(engines.requests.getLast()), "stream_reasoning"), "asked of the engine");
        List<String> order = new ArrayList<>();
        for (Object e : ev) {
            if (get(e, "choices", 0, "delta", "reasoning_content") instanceof String r) order.add("r:" + r);
            if (get(e, "choices", 0, "delta", "content") instanceof String c && !c.isEmpty()) order.add("c:" + c);
        }
        assertEquals(List.of("r:Greet ", "r:back.", "c:Hel", "c:lo", "c:!"), order);

        engines.streamsReasoning = false;
        order.clear();
        for (Object e : events(post("/v1/chat/completions", ask).body())) {
            if (get(e, "choices", 0, "delta", "reasoning_content") instanceof String r) order.add("r:" + r);
            if (get(e, "choices", 0, "delta", "content") instanceof String c && !c.isEmpty()) order.add("c:" + c);
        }
        assertEquals(List.of("c:Hel", "c:lo", "c:!", "r:Greet back."), order, "whole, once, after the content");

        var plain = post("/v1/chat/completions", "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertNull(get(org.fornax4j.Json.parse(engines.requests.getLast()), "stream_reasoning"), "not for a reply that isn't streamed");
        assertEquals("Greet back.", get(json(plain), "choices", 0, "message", "reasoning_content"));
    }

    /**
     * Content that begins with a mark's character, which a model can generate, is content: the engine marks it as such
     * where pieces are marked, and the client gets it whole, streamed or not, with logprobs or without (#687).
     */
    @Test void contentThatBeginsWithAMarksCharacterIsContent() throws Exception {
        engines.pieces = List.of("\u0001a", "\u0002b", "\u0003c", "\u0004d", "\u0000e");
        String whole = String.join("", engines.pieces);
        for (String extra : List.of("", ", \"logprobs\": true")) {
            String ask = "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]" + extra + "}";
            StringBuilder content = new StringBuilder();
            for (Object e : events(post("/v1/chat/completions", ask).body())) {
                assertNull(get(e, "choices", 0, "delta", "reasoning_content"), String.valueOf(e));
                assertNull(get(e, "choices", 0, "delta", "tool_calls"), String.valueOf(e));
                if (get(e, "choices", 0, "delta", "content") instanceof String c) content.append(c);
            }
            assertEquals(whole, content.toString(), extra);
            String plain = "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}], \"stop\": [\"zzz\"]" + extra + "}";
            assertEquals(whole, get(json(post("/v1/chat/completions", plain)), "choices", 0, "message", "content"), extra);
        }
    }

    /**
     * A streamed chat that loads its model says so in comments, before any data, with the load's seconds: what other
     * clients skip, as they do keep-alives. One on the model loaded already says nothing, nor does a reply that isn't
     * streamed, which is unchanged.
     */
    @Test void aStreamedChatThatLoadsItsModelSaysSoInComments() throws Exception {
        String ask = "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";
        engines.coldLoad = java.time.Duration.ofMillis(214);
        var cold = post("/v1/chat/completions", ask);
        assertEquals(200, cold.statusCode());
        assertTrue(cold.body().startsWith(": fornax loading\n\n: fornax loaded 0.214\n\ndata: "), cold.body());
        StringBuilder text = new StringBuilder();
        for (Object e : events(cold.body())) if (get(e, "choices", 0, "delta", "content") instanceof String c) text.append(c);
        assertEquals("Hello!", text.toString(), "the data as ever, after the comments");
        var warm = post("/v1/chat/completions", ask);
        assertFalse(warm.body().contains(": fornax load"), warm.body());

        engines.coldLoad = java.time.Duration.ofMillis(1);
        var plain = post("/v1/chat/completions", "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals("Hello!", get(json(plain), "choices", 0, "message", "content"));
        assertFalse(plain.body().contains("loading"), plain.body());
    }

    /**
     * A streamed chat whose load reports what it unloaded says so in a comment just before the load's own (#733), which
     * other clients skip as they skip the rest, and fornax-api's client gives with its LOADING delta.
     */
    @Test void aStreamedChatsLoadReportIsACommentBeforeTheLoads() throws Exception {
        String ask = "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";
        engines.coldLoad = java.time.Duration.ofMillis(5);
        engines.coldReport = new org.fornax4j.api.LoadReport("qwen3-4b", List.of(
                new org.fornax4j.api.LoadReport.Unloaded("bge-m3", 2_000_000L, java.time.Duration.ofMillis(500))),
                java.time.Duration.ofSeconds(2));
        var cold = post("/v1/chat/completions", ask);
        assertEquals(200, cold.statusCode());
        assertTrue(cold.body().startsWith(": fornax load-report {\"model\":\"qwen3-4b\",\"expected_seconds\":2.0,"
                + "\"unloaded\":[{\"id\":\"bge-m3\",\"bytes\":2000000,\"reload_seconds\":0.5,\"expected\":null}]}\n\n"
                + ": fornax loading\n\n: fornax loaded 0.005\n\ndata: "), cold.body());
        StringBuilder text = new StringBuilder();
        for (Object e : events(cold.body())) if (get(e, "choices", 0, "delta", "content") instanceof String c) text.append(c);
        assertEquals("Hello!", text.toString(), "the data as ever, after the comments");
    }

    /**
     * A model that fails as it loads, after the load's comment sent the status: an error event, with no loaded comment
     * and no [DONE].
     */
    @Test void aLoadThatFailsAfterItsCommentIsAnErrorEvent() throws Exception {
        engines.coldLoad = java.time.Duration.ofMillis(1);
        engines.loadFailure = ApiError.badRequest("qwen3-4b: unsupported architecture qwen3vl", "model");
        var r = post("/v1/chat/completions", "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().startsWith(": fornax loading\n\n"), r.body());
        assertFalse(r.body().contains("fornax loaded"), r.body());
        assertFalse(r.body().contains("[DONE]"), r.body());
        assertTrue(r.body().contains("\"message\":\"qwen3-4b: unsupported architecture qwen3vl\""), r.body());
    }

    /**
     * A client that hangs up while the model loads: once it has loaded, the generation doesn't start, as a serial
     * model's cancel() stops only one under way, and would leave the whole reply generated for nobody.
     */
    @Test void aClientThatGoesAwayWhileTheModelLoadsStartsNoGeneration() throws Exception {
        Sse.keepAliveMillis = 50;
        try {
            engines.coldLoad = java.time.Duration.ofMillis(600);
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                byte[] body = "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}".getBytes(StandardCharsets.UTF_8);
                OutputStream out = s.getOutputStream();
                out.write(("POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\nContent-Type: application/json\r\n"
                        + "Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
                assertTrue(s.getInputStream().read(new byte[200]) > 0, "the load's comment");
            }   // and the client hangs up while the model loads
            assertTrue(engines.loadEnded.await(5, TimeUnit.SECONDS));
            assertEquals(0, engines.generated.get(), "no generation for nobody");
        } finally {
            Sse.keepAliveMillis = 3_000;
        }
    }

    @Test void stopSequencesEndTheReplyAndStopTheModel() throws Exception {
        engines.pieces = List.of("one, ", "tw", "o, th", "ree");
        var r = post("/v1/chat/completions", "{\"stop\": [\"two\", \"xyz\"], \"messages\": [{\"role\": \"user\", \"content\": \"Count\"}]}");
        assertEquals("one, ", get(json(r), "choices", 0, "message", "content"));
        assertEquals("stop", get(json(r), "choices", 0, "finish_reason"));
        assertEquals(0, engines.stopped.getCount(), "the generation was stopped");

        var s = post("/v1/chat/completions", "{\"stream\": true, \"stop\": \"two\", \"messages\": [{\"role\": \"user\", \"content\": \"Count\"}]}");
        StringBuilder content = new StringBuilder();
        for (Object e : events(s.body())) if (get(e, "choices", 0, "delta", "content") instanceof String c) content.append(c);
        assertEquals("one, ", content.toString());
    }

    @Test void aClientThatGoesAwayStopsTheGeneration() throws Exception {
        Sse.keepAliveMillis = 50;
        try {
            engines.pieces = java.util.Collections.nCopies(400, "word ");
            engines.pieceDelayMillis = 10;
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                byte[] body = "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Go on\"}]}".getBytes(StandardCharsets.UTF_8);
                OutputStream out = s.getOutputStream();
                out.write(("POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\nContent-Type: application/json\r\n"
                        + "Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
                InputStream in = s.getInputStream();
                byte[] some = new byte[200];
                assertTrue(in.read(some) > 0, "the stream started");
            }   // and the client hangs up, 4 seconds before the reply would end
            assertTrue(engines.stopped.await(3, TimeUnit.SECONDS), "the server stopped the generation");
        } finally {
            Sse.keepAliveMillis = 3_000;
        }
    }

    @Test void aStreamForAModelThatIsntThereIsStillAnErrorStatus() throws Exception {
        var r = post("/v1/chat/completions", "{\"model\": \"missing\", \"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(404, r.statusCode());
        assertEquals("model_not_found", get(json(r), "error", "code"));
        assertEquals("invalid_request_error", get(json(r), "error", "type"));
    }

    /** A failure once the stream has started can't be a status: it is OpenAI's error event, with no [DONE] after it. */
    @Test void aFailureMidStreamIsAnErrorEvent() throws Exception {
        engines.failure = new IllegalStateException("llama chat failed (rc=1) on /home/someone/models/m.gguf: the GPU fell over");
        engines.failAfter = 2;
        var r = post("/v1/chat/completions", "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(200, r.statusCode());
        assertFalse(r.body().contains("[DONE]"), r.body());
        List<Object> data = new ArrayList<>();
        for (String block : r.body().split("\n\n")) if (block.startsWith("data: ")) data.add(org.fornax4j.Json.parse(block.substring(6)));
        assertEquals("Hel", get(data.get(1), "choices", 0, "delta", "content"));
        Object last = data.getLast();
        assertEquals("server_error", get(last, "error", "type"));
        assertEquals("llama chat failed (rc=1) on m.gguf: the GPU fell over", get(last, "error", "message"), "its path cut too");
    }

    /** A 500 names the file that failed but not where it is: the caller doesn't learn the machine's directories. */
    @Test void aServerErrorCutsLocalPathsToTheirFileNames() throws Exception {
        engines.failure = new IllegalStateException("failed to load /home/someone/.cache/huggingface/hub/models--x/blobs/model.gguf: bad magic");
        engines.failAfter = 0;
        var r = post("/v1/chat/completions", "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(500, r.statusCode());
        assertEquals("failed to load model.gguf: bad magic", get(json(r), "error", "message"), r.body());
    }

    /** Only the caller's body is cut: whoever runs the server (start's failure, a model that won't load) sees the path. */
    @Test void aServerErrorKeepsItsPathsForTheOperator() {
        ApiError e = ApiError.server("qwen3-4b: /home/someone/.cache/m.gguf: permission denied");
        assertEquals("qwen3-4b: /home/someone/.cache/m.gguf: permission denied", e.getMessage());
        assertEquals("qwen3-4b: m.gguf: permission denied", get(e.body(), "error", "message"));
        assertEquals("no /a/b here", get(ApiError.badRequest("no /a/b here", null).body(), "error", "message"), "only a 500");
    }

    /** A model that won't load on a request: the caller gets the file name, the server's log the whole path. */
    @Test void aServerErrorOnARequestIsLoggedWithItsPath() throws Exception {
        var logged = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        engines.failure = ApiError.server("qwen3-4b: /home/someone/.cache/m.gguf: permission denied");
        engines.failAfter = 0;
        try (var logging = FornaxServer.builder().port(0).engines(engines).log(logged::add).build().start()) {
            var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + logging.port() + "/v1/chat/completions"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(500, r.statusCode());
            assertEquals("qwen3-4b: m.gguf: permission denied", get(json(r), "error", "message"));
        }
        assertTrue(logged.stream().anyMatch(s -> s.contains("/home/someone/.cache/m.gguf")), logged.toString());
    }

    /** A directory with a space in it (a Windows user name, macOS's Application Support) is a directory all the same. */
    @Test void notLoadedCutsPathsWhetherOrNotTheProviderToldItAlready() {
        var e = new org.fornax4j.NotLoadedException("CHAT:/home/u/models/m.gguf", 5);
        for (var refused : new org.fornax4j.NotLoadedException[] {e, e.told()}) {
            var error = ApiError.notLoaded(refused);
            assertTrue(error.getMessage().contains("m.gguf is not loaded"), error.getMessage());
            assertFalse(error.getMessage().contains("/home/u"), error.getMessage());
        }
    }

    @Test void withoutPathsCutsDirectoriesWithSpacesAndDriveLetterSlashes() {
        assertEquals("open model.gguf failed", ApiError.withoutPaths("open C:\\Users\\John Smith\\.cache\\model.gguf failed"));
        assertEquals("model.gguf: bad magic", ApiError.withoutPaths("/Users/jb/Library/Application Support/fornax/model.gguf: bad magic"));
        assertEquals("open model.gguf failed", ApiError.withoutPaths("open C:/Users/x/model.gguf failed"));
        // a space-separated word isn't swallowed into a directory across a colon or comma
        assertEquals("model.gguf: bad tensor a/b", ApiError.withoutPaths("/a/model.gguf: bad tensor a/b"));
        assertEquals("m.gguf in 3 layers, 1/2 done", ApiError.withoutPaths("/a/m.gguf in 3 layers, 1/2 done"));
    }

    /** A long message (an engine echoing a prompt) is cut in one pass, not one stack frame per word or directory. */
    @Test void withoutPathsTakesALongMessage() {
        String words = "/a" + " b".repeat(50_000), dirs = "/a/" + "b/".repeat(50_000) + "m.gguf";
        assertEquals(words, ApiError.withoutPaths(words));
        assertEquals("m.gguf", ApiError.withoutPaths(dirs));
        assertEquals("m.gguf" + " b".repeat(50_000), ApiError.withoutPaths("/x/y z/m.gguf" + " b".repeat(50_000)));
    }

    @Test void withoutPathsKeepsWhatIsntALocalPath() {
        assertEquals("model.gguf", ApiError.withoutPaths("/a/b/model.gguf"));
        assertEquals("open model.gguf failed", ApiError.withoutPaths("open C:\\Users\\x\\model.gguf failed"));
        assertEquals("'mmproj.gguf' (No such file)", ApiError.withoutPaths("'/tmp/m/mmproj.gguf' (No such file)"));
        // a refused token's file, as the hub quotes it
        assertEquals("The token from 'token' was sent. Check that you accepted o/m's terms on https://huggingface.co/o/m",
                ApiError.withoutPaths("The token from '/home/u/.cache/huggingface/token' was sent. Check that you accepted o/m's terms on https://huggingface.co/o/m"));
        for (String keep : List.of("see https://fornax4j.org/docs/guides/x", "models/not-there.gguf", "a / b", "rc=1: n/a",
                "unsloth/Qwen3-4B-GGUF:Q4_K_M", "no such model qwen3-4b"))
            assertEquals(keep, ApiError.withoutPaths(keep));
    }

    /** A request that fails before anything is streamed, but after a keep-alive has sent the status, still says why. */
    @Test void aFailureAfterAKeepAliveIsAnErrorEvent() throws Exception {
        Sse.keepAliveMillis = 50;
        try {
            engines.pieceDelayMillis = 300;   // a model loading
            engines.failure = ApiError.server("qwen3-4b: the download failed");
            engines.failAfter = 0;
            engines.pieces = List.of("a", "b");
            var r = post("/v1/chat/completions", "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
            assertEquals(200, r.statusCode());
            assertTrue(r.body().startsWith(": keep-alive"), r.body());
            assertFalse(r.body().contains("[DONE]"), r.body());
            assertTrue(r.body().contains("\"message\":\"qwen3-4b: the download failed\""), r.body());
        } finally {
            Sse.keepAliveMillis = 3_000;
        }
    }

    @Test void imagesGoToAVisionModelOnly() throws Exception {
        String png = ChatRequestTest.png(2, 2);
        String msg = "[{\"role\": \"user\", \"content\": [{\"type\": \"text\", \"text\": \"What is it?\"}, "
                + "{\"type\": \"image_url\", \"image_url\": {\"url\": \"data:image/png;base64," + png + "\"}}]}]";
        assertEquals(200, post("/v1/chat/completions", "{\"model\": \"vision\", \"messages\": " + msg + "}").statusCode());
        var r = post("/v1/chat/completions", "{\"model\": \"qwen3-4b\", \"messages\": " + msg + "}");
        assertEquals(400, r.statusCode());
        assertTrue(((String) get(json(r), "error", "message")).contains("takes no images"));
        var url = post("/v1/chat/completions", "{\"model\": \"vision\", \"messages\": [{\"role\": \"user\", \"content\": "
                + "[{\"type\": \"image_url\", \"image_url\": {\"url\": \"https://example.com/a.png\"}}]}]}");
        assertEquals(400, url.statusCode());
        assertTrue(((String) get(json(url), "error", "message")).contains("data: URI"));
    }

    /**
     * Tools for a model that can't call them are a 400 on tools, streamed or not, rather than dropped; a tool_choice of
     * "none" calls none, so it isn't refused, nor is the same model without tools.
     */
    @Test void toolsGoToAModelThatCanCallThemOnly() throws Exception {
        String tools = "[{\"type\": \"function\", \"function\": {\"name\": \"weather\", \"parameters\": {\"type\": \"object\"}}}]";
        String ask = "\"model\": \"no-tools\", \"messages\": [{\"role\": \"user\", \"content\": \"Weather?\"}]";
        for (String stream : List.of("false", "true")) {
            var r = post("/v1/chat/completions", "{" + ask + ", \"stream\": " + stream + ", \"tools\": " + tools + "}");
            assertEquals(400, r.statusCode(), r.body());
            assertEquals("no-tools can't call tools", get(json(r), "error", "message"));
            assertEquals("tools", get(json(r), "error", "param"));
        }
        var named = post("/v1/chat/completions", "{" + ask + ", \"tools\": " + tools
                + ", \"tool_choice\": {\"type\": \"function\", \"function\": {\"name\": \"weather\"}}}");
        assertEquals(400, named.statusCode(), "one named, which must be called");
        assertEquals(200, post("/v1/chat/completions", "{" + ask + ", \"tools\": " + tools + ", \"tool_choice\": \"none\"}")
                .statusCode());
        assertEquals(200, post("/v1/chat/completions", "{" + ask + "}").statusCode());
        assertEquals(200, post("/v1/chat/completions", "{" + ask.replace("no-tools", "qwen3-4b") + ", \"tools\": " + tools + "}")
                .statusCode());
    }

    /**
     * A parameter the engine doesn't do yet is a 400 naming it, streamed or not, before any model is asked (so before a
     * load); its value that asks for nothing goes on to the model (#393).
     */
    @Test void parametersNotDoneYetAreA400BeforeAnyModelIsAsked() throws Exception {
        String ask = "\"model\": \"qwen3-4b\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]";
        for (String stream : List.of("false", "true"))
            for (String[] bad : new String[][] {{"\"logprobs\": 1", "logprobs"}, {"\"top_logprobs\": 2", "top_logprobs"},
                    {"\"logprobs\": true, \"top_logprobs\": 21", "top_logprobs"}, {"\"frequency_penalty\": 2.5", "frequency_penalty"},
                    {"\"logit_bias\": {\"one\": 5}", "logit_bias"}, {"\"logit_bias\": {\"1\": 500}", "logit_bias"},
                    {"\"modalities\": [\"audio\"]", "modalities"}}) {
                var r = post("/v1/chat/completions", "{" + ask + ", \"stream\": " + stream + ", " + bad[0] + "}");
                assertEquals(400, r.statusCode(), bad[0] + ": " + r.body());
                assertEquals(bad[1], get(json(r), "error", "param"), bad[0]);
                assertEquals("invalid_request_error", get(json(r), "error", "type"), bad[0]);
            }
        assertEquals(List.of(), engines.requests, "no model was asked");
        var fine = post("/v1/chat/completions", "{" + ask + ", \"logprobs\": false, \"top_logprobs\": 0, \"frequency_penalty\": 0,"
                + " \"logit_bias\": {}, \"modalities\": [\"text\"]}");
        assertEquals(200, fine.statusCode(), fine.body());
        assertNull(get(json(fine), "choices", 0, "logprobs"), "top_logprobs 0 alone asks for nothing (#393)");
        assertNull(get(org.fornax4j.Json.parse(engines.requests.getLast()), "top_logprobs"));
    }

    /**
     * logprobs: true gives each token of the content with its logprob and alternatives, as OpenAI's choices[].logprobs
     * ({"content": [...], "refusal": null}): whole when not streamed, and with each piece of content streamed, the
     * engine's tokens before it going out with it; without it, logprobs is null (#667).
     */
    @Test void logprobsComeWithTheContent() throws Exception {
        String ask = "\"model\": \"qwen3-4b\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]";
        Object j = json(post("/v1/chat/completions", "{" + ask + ", \"logprobs\": true, \"top_logprobs\": 1}"));
        assertEquals(true, get(org.fornax4j.Json.parse(engines.requests.getLast()), "logprobs"));
        assertEquals(1L, get(org.fornax4j.Json.parse(engines.requests.getLast()), "top_logprobs"));
        assertEquals(3, ((List<?>) get(j, "choices", 0, "logprobs", "content")).size());
        assertEquals("Hel", get(j, "choices", 0, "logprobs", "content", 0, "token"));
        assertEquals(-0.25, get(j, "choices", 0, "logprobs", "content", 0, "logprob"));
        assertEquals(List.of(72L, 101L, 108L), get(j, "choices", 0, "logprobs", "content", 0, "bytes"));
        assertEquals("?", get(j, "choices", 0, "logprobs", "content", 0, "top_logprobs", 0, "token"));
        assertEquals("!", get(j, "choices", 0, "logprobs", "content", 2, "token"));
        assertTrue(((Map<?, ?>) get(j, "choices", 0, "logprobs")).containsKey("refusal"));
        assertNull(get(j, "choices", 0, "logprobs", "refusal"));
        assertNull(get(json(post("/v1/chat/completions", "{" + ask + "}")), "choices", 0, "logprobs"));

        var s = post("/v1/chat/completions", "{" + ask + ", \"stream\": true, \"logprobs\": true}");
        StringBuilder content = new StringBuilder();
        List<Object> tokens = new ArrayList<>();
        for (Object e : events(s.body())) {
            if (get(e, "choices", 0, "delta", "content") instanceof String c && !c.isEmpty()) {
                content.append(c);
                List<?> those = (List<?>) get(e, "choices", 0, "logprobs", "content");
                assertEquals(1, those.size(), "each piece its token");
                assertEquals(c, get(those.getFirst(), "token"));
                tokens.addAll(those);
            } else assertNull(get(e, "choices", 0, "logprobs"), "a chunk without content has none");
        }
        assertEquals("Hello!", content.toString());
        assertEquals(3, tokens.size());
        assertFalse(content.toString().contains("\u0003"), "the engine's mark never reaches the client");
    }

    /** A stop sequence cuts the logprobs with the content: a token it cut, even in part, goes with what was cut (#667). */
    @Test void aStopSequenceCutsTheLogprobs() throws Exception {
        engines.pieces = List.of("one, ", "tw", "o, th", "ree");
        String ask = "\"stop\": [\"two\"], \"logprobs\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Count\"}]";
        Object j = json(post("/v1/chat/completions", "{" + ask + "}"));
        assertEquals("one, ", get(j, "choices", 0, "message", "content"));
        assertEquals(List.of("one, "), ((List<?>) get(j, "choices", 0, "logprobs", "content")).stream().map(t -> get(t, "token")).toList());

        List<Object> streamed = new ArrayList<>();
        for (Object e : events(post("/v1/chat/completions", "{" + ask + ", \"stream\": true}").body()))
            if (get(e, "choices", 0, "logprobs", "content") instanceof List<?> l) streamed.addAll(l);
        assertEquals(List.of("one, "), streamed.stream().map(t -> get(t, "token")).toList());
    }

    /**
     * Without logprobs: true the engine sends no logprobs, so content that starts with their mark's byte (a model's
     * byte-fallback token can be one) is content, streamed or cut by a stop sequence, not dropped (#667).
     */
    @Test void contentStartingWithTheLogprobsMarkIsContentWithoutLogprobs() throws Exception {
        engines.pieces = List.of("\u0003a", "b. STOP", "c");
        String ask = "\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]";
        StringBuilder streamed = new StringBuilder();
        for (Object e : events(post("/v1/chat/completions", "{" + ask + ", \"stream\": true}").body()))
            if (get(e, "choices", 0, "delta", "content") instanceof String c) streamed.append(c);
        assertEquals("\u0003ab. STOPc", streamed.toString());
        Object j = json(post("/v1/chat/completions", "{" + ask + ", \"stop\": [\"STOP\"]}"));
        assertEquals("\u0003ab. ", get(j, "choices", 0, "message", "content"));
    }

    /** OpenAI's penalties and logit_bias go on to the engine's sampler, streamed or not, where they were a 400 (#666). */
    @Test void penaltiesAndLogitBiasReachTheEngine() throws Exception {
        String ask = "\"model\": \"qwen3-4b\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]";
        for (String stream : List.of("false", "true")) {
            var r = post("/v1/chat/completions", "{" + ask + ", \"stream\": " + stream + ", \"frequency_penalty\": 0.5,"
                    + " \"presence_penalty\": -0.25, \"logit_bias\": {\"9454\": -100, \"15\": 3}}");
            assertEquals(200, r.statusCode(), r.body());
            Object req = org.fornax4j.Json.parse(engines.requests.getLast());
            assertEquals(0.5, get(req, "frequency_penalty"), stream);
            assertEquals(-0.25, get(req, "presence_penalty"), stream);
            assertEquals(-100L, get(req, "logit_bias", "9454"), stream);
            assertEquals(3L, get(req, "logit_bias", "15"), stream);
        }
    }

    /**
     * A server's request reaches the model's catalogue entry as the same request in-process does (#835): the engine is
     * sent MedGemma's frequency penalty for free text that sets none, and not with a JSON response_format (json_object
     * or json_schema) or tools; an explicit value, 0 included, is kept. The server's request, as its engines are given
     * it, through the runtime's catalogue step ({@code LlamaProvider.forCatalogue}), against fornax-api's for the same.
     */
    @Test void aServersRequestTakesTheModelsDefaultAsInProcess() throws Exception {
        String ask = "\"model\": \"medgemma-4b\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]";
        String tool = "{\"type\": \"function\", \"function\": {\"name\": \"weather\", \"description\": \"The weather.\","
                + " \"parameters\": {\"type\": \"object\"}}}";
        var hi = org.fornax4j.api.ChatRequest.of(List.of(org.fornax4j.api.Message.user("Hi")));
        Object[][] cases = {
                {"", hi, 0.3},
                {", \"response_format\": {\"type\": \"text\"}", hi, 0.3},
                {", \"response_format\": {\"type\": \"json_object\"}", hi.withResponseSchema("{\"type\": \"object\"}"), null},
                {", \"response_format\": {\"type\": \"json_schema\", \"json_schema\": {\"name\": \"r\", \"schema\": {\"type\": \"object\"}}}",
                        hi.withResponseSchema("{\"type\": \"object\"}"), null},
                {", \"tools\": [" + tool + "]", hi.withTools(List.of(new org.fornax4j.api.Tool("weather", "The weather.", "{\"type\": \"object\"}"))), null},
                // streamed, as a client streams: the same request, with the engine's stream keys
                {", \"stream\": true", hi, 0.3},
                {", \"stream\": true, \"response_format\": {\"type\": \"json_object\"}", hi.withResponseSchema("{\"type\": \"object\"}"), null},
                // tools it may not call: free text
                {", \"tools\": [" + tool + "], \"tool_choice\": \"none\"", hi.withTools(List.of(new org.fornax4j.api.Tool("weather",
                        "The weather.", "{\"type\": \"object\"}"))).withToolChoice(org.fornax4j.api.ToolChoice.NONE), 0.3},
                {", \"tools\": [" + tool + "], \"tool_choice\": \"required\"", hi.withTools(List.of(new org.fornax4j.api.Tool("weather",
                        "The weather.", "{\"type\": \"object\"}"))).withToolChoice(org.fornax4j.api.ToolChoice.REQUIRED), null},
                {", \"frequency_penalty\": 0", hi.withFrequencyPenalty(0), 0.0},
                {", \"stream\": true, \"frequency_penalty\": 0", hi.withFrequencyPenalty(0), 0.0},
                {", \"frequency_penalty\": 0.5", hi.withFrequencyPenalty(0.5), 0.5}};
        for (Object[] c : cases) {
            var r = post("/v1/chat/completions", "{" + ask + c[0] + "}");
            assertEquals(200, r.statusCode(), c[0] + ": " + r.body());
            assertEquals("medgemma-4b", engines.models.getLast());
            Object served = org.fornax4j.Json.parse(org.fornax4j.llama.LlamaProvider.forCatalogue("medgemma-4b", engines.requests.getLast()));
            Object here = org.fornax4j.Json.parse(org.fornax4j.llama.LlamaProvider.forCatalogue("medgemma-4b",
                    org.fornax4j.llama.LlamaProvider.request((org.fornax4j.api.ChatRequest) c[1])));
            assertEquals(c[2], penalty(served), "served" + c[0]);
            assertEquals(c[2], penalty(here), "in-process" + c[0]);
        }
        var r = post("/v1/chat/completions", "{\"model\": \"qwen3-4b\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}");
        assertEquals(200, r.statusCode(), r.body());
        assertNull(get(org.fornax4j.Json.parse(org.fornax4j.llama.LlamaProvider.forCatalogue("qwen3-4b", engines.requests.getLast())),
                "frequency_penalty"), "a model without one");
    }

    private static Double penalty(Object request) {
        return get(request, "frequency_penalty") instanceof Number n ? n.doubleValue() : null;
    }

    /**
     * A client of a server lists each model with the traits it has in-process, over the same provider: a chat model's
     * template's (tools, thinking) among them, less what the catalogue knows its model hasn't got, so an application
     * picks a model for tools or thinking the same way either side.
     */
    @Test void aServersModelsHaveTheTraitsTheyHaveInProcess(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        for (String id : List.of("qwen3-0.6b", "qwen3-4b", "qwen3-vl-4b")) for (var p : ModelCatalog.require(id).parts()) {
            java.nio.file.Path f = dir.resolve("models").resolve(p.primary().file());
            java.nio.file.Files.createDirectories(f.getParent());
            java.nio.file.Files.write(f, new byte[] {0});
        }
        java.nio.file.Files.write(dir.resolve("models/Qwen3-Embedding-0.6B-Q8_0.gguf"), new byte[] {0});
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(true).build();
        Fake[] fake = {null};
        LocalProvider.Factory factory = (config, shared) -> fake[0] = new Fake(shared);
        var providers = new ProviderEngines(ProviderEnginesTest.settings(hub, List.of(), 0, 1, PullListener.NONE, s -> {}, false),
                FornaxServer.LanguageEngine.LLAMA_CPP, List.of(factory));
        try (var remote = FornaxServer.builder().port(0).engines(providers).log(s -> {}).build().start();
             var client = Fornax.open(FornaxConfig.builder().server(URI.create("http://127.0.0.1:" + remote.port()), null).build())) {
            // Qwen3's template, both: llama.cpp says each thinks, but the catalogue knows Qwen3 4B Instruct 2507 doesn't
            fake[0].template = ProviderEnginesTest::qwen3Template;
            List<ModelInfo> inProcess = fake[0].models();
            // each file a byte, on disk, so sized: a byte in the budget and on disk, the same on both sides
            assertTrue(inProcess.contains(new ModelInfo("qwen3-0.6b", Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING),
                    ModelInfo.State.NOT_LOADED, 0, 1, 1, false, null, -1, -1, "chat")), inProcess.toString());
            assertTrue(inProcess.contains(new ModelInfo("qwen3-4b", Set.of(Capability.CHAT, Capability.TOOLS),
                    ModelInfo.State.NOT_LOADED, 0, 1, 1, false, null, -1, -1, "chat")), inProcess.toString());
            assertEquals(inProcess, client.models());
            assertEquals(Set.of(Capability.CHAT, Capability.TOOLS), client.open("qwen3-4b").capabilities());
            assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING), client.open("qwen3-0.6b").capabilities());
        }
    }

    @Test void badRequestsAreOpenAIErrors() throws Exception {
        for (String body : List.of("not json", "[1, 2]", "{}", "{\"messages\": []}", "{\"messages\": [{\"content\": \"no role\"}]}",
                "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}], \"n\": 2}",
                "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}], \"temperature\": 9}",
                "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}], \"max_tokens\": 0}",
                "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}], \"response_format\": {\"type\": \"yaml\"}}")) {
            var r = post("/v1/chat/completions", body);
            assertEquals(400, r.statusCode(), body);
            Object e = json(r);
            assertEquals("invalid_request_error", get(e, "error", "type"), body);
            assertInstanceOf(String.class, get(e, "error", "message"));
            assertTrue(((Map<?, ?>) get(e, "error")).containsKey("code"));
        }
        assertEquals(404, post("/v1/chat/completions", "{\"model\": \"missing\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}").statusCode());
        assertEquals(404, post("/v1/completions", "{}").statusCode(), "no legacy completions");
        var wrong = getPath("/v1/chat/completions");
        assertEquals(405, wrong.statusCode());
        assertEquals("POST", wrong.headers().firstValue("Allow").orElseThrow());
        tooLarge(() -> post("/v1/chat/completions", "{\"messages\": \"" + "x".repeat(2 << 20) + "\"}"));
    }

    /**
     * The reply to a request past the body limit, which must be a 413. Past the server's drain ({@code DRAIN_BYTES}), a
     * client still sending its body can lose the 413 to the reset as the connection closes, so a reset is sent again,
     * up to 10 times; any other reply is a failure at once.
     */
    static HttpResponse<String> tooLarge(java.util.concurrent.Callable<HttpResponse<String>> send) throws Exception {
        for (int i = 0; i < 10; i++) {
            HttpResponse<String> r;
            try { r = send.call(); }
            catch (java.io.IOException reset) { continue; }
            assertEquals(413, r.statusCode(), r.body());   // any reply that does arrive must be the 413
            return r;
        }
        throw new AssertionError("reset every time");
    }

    /**
     * The model routes take an id with slashes in it (an org/name:TAG reference), as GET /v1/models/{id} does; a GET of
     * {id}/load is still a GET of a model by that id; a method a route doesn't take is a 405 that says which it does;
     * an error says the model and whether it is pinned, beside the error.
     */
    @Test void theModelRoutesTakeAnIdWithSlashes() throws Exception {
        String ref = "someone/some-model-GGUF:Q4_K_M";
        for (var route : List.of(List.of("POST", "load", "LOAD"), List.of("POST", "unload", "UNLOAD"),
                List.of("POST", "pin", "PIN"), List.of("DELETE", "pin", "UNPIN"))) {
            var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models/" + ref + "/" + route.get(1)))
                    .method(route.get(0), HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), route + ": " + r.body());
            assertEquals(ref, get(json(r), "id"));
            assertEquals(route.get(2).equals("PIN"), get(json(r), "pinned"));
            assertEquals(2500L, ((Number) get(json(r), "resident_bytes")).longValue());
            assertEquals(route.get(2) + " " + ref, engines.managed.getLast());
        }
        assertEquals(404, getPath("/v1/models/" + ref + "/load").statusCode(), "a GET is a model by that id");
        var put = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models/" + ref + "/pin"))
                .PUT(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(405, put.statusCode());
        assertEquals("GET, HEAD, POST, DELETE", put.headers().firstValue("Allow").orElseThrow());
        assertEquals("GET, HEAD, POST", FornaxServer.allowed("/v1/models/qwen3-4b/unload"));
        assertEquals("GET, HEAD", FornaxServer.allowed("/v1/models/qwen3-4b"));
        assertEquals("GET, HEAD", FornaxServer.allowed("/v1/models/load"), "a model called load");
        assertNull(FornaxServer.action("POST", "load"), "no id before it: a model called load");
        assertNull(FornaxServer.action("DELETE", "qwen3-4b/load"));
        var missing = post("/v1/models/missing/load", "");
        assertEquals(404, missing.statusCode());
        assertEquals("missing", get(json(missing), "id"));
        assertEquals(false, get(json(missing), "pinned"));
        assertEquals("model_not_found", get(json(missing), "error", "code"));
    }

    /** Before JDK 25, without TCP_NODELAY each reply's body waited on the client's delayed ACK of its headers: 40 ms a reply. */
    @Test void repliesDontWaitForTheClientsAck() throws Exception {
        assertEquals("true", System.getProperty(FornaxServer.NODELAY));
        getPath("/health");   // the connection, opened
        long t0 = System.nanoTime();
        for (int i = 0; i < 100; i++) assertEquals(200, getPath("/health").statusCode());
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms < 2000, "100 replies took " + ms + " ms");
    }

    @Test void theModels() throws Exception {
        var r = getPath("/v1/models");
        assertEquals(200, r.statusCode());
        Object j = json(r);
        assertEquals("list", get(j, "object"));
        assertEquals("qwen3-4b", get(j, "data", 0, "id"));
        assertEquals("model", get(j, "data", 0, "object"));
        assertEquals("fornax", get(j, "data", 0, "owned_by"));
        assertEquals("Qwen3 4B", get(j, "data", 0, "title"), "the model's own name, from its file");
        assertEquals("flux2-klein", get(j, "data", 1, "title"), "none in its file: its id");
        assertEquals(true, get(j, "data", 0, "loaded"));
        assertEquals("loaded", get(j, "data", 0, "state", "status"));
        assertEquals("image", get(j, "data", 1, "kind"));
        assertEquals("chat", get(j, "data", 0, "capabilities", 0));
        assertEquals(8192, ((Number) get(j, "data", 0, "context_length")).intValue(), "the context it was loaded with");
        assertEquals(32768, ((Number) get(j, "data", 0, "max_context_length")).intValue(), "the one it was trained for");
        assertFalse(((Map<?, ?>) get(j, "data", 1)).containsKey("context_length"), "an image model has none");
        assertFalse(r.body().contains("\"dimensions\""), r.body());
        assertEquals(2500L, ((Number) get(j, "data", 0, "size_bytes")).longValue());
        assertEquals(2300L, ((Number) get(j, "data", 0, "disk_bytes")).longValue());
        // sizes not known: left out, not null or -1, as a client takes a size there as known
        Map<?, ?> klein = (Map<?, ?>) get(j, "data", 1);
        assertFalse(klein.containsKey("size_bytes") || klein.containsKey("disk_bytes"), klein.toString());
        assertEquals("gpu", get(j, "data", 0, "runs_on"), "where a loaded model runs (#1436)");
        assertFalse(klein.containsKey("runs_on"), "not known for one not loaded: left out");
        assertEquals(List.of("id", "object", "created", "owned_by", "title", "kind", "loaded", "state", "resident_bytes",
                "size_bytes", "disk_bytes", "pinned", "runs_on", "context_length", "max_context_length", "capabilities"),
                List.copyOf(((Map<?, ?>) get(j, "data", 0)).keySet()), "the sizes beside resident_bytes");
        assertEquals("flux2-klein", get(json(getPath("/v1/models/flux2-klein")), "id"));
        assertEquals(404, getPath("/v1/models/nope").statusCode());
        assertEquals("ok", get(json(getPath("/health")), "status"));
    }

    /** A model's state through a load, as any client's request or the startup makes it: not loaded, loading, loaded. */
    @Test void aModelsStateThroughALoad() throws Exception {
        assertEquals(Map.of("status", "not_loaded"), get(json(getPath("/v1/models/flux2-klein")), "state"));
        assertEquals(false, get(json(getPath("/v1/models/flux2-klein")), "loaded"));
        engines.kleinState = Engines.State.loading(Double.NaN);   // an engine that doesn't say how far
        assertEquals(Map.of("status", "loading"), get(json(getPath("/v1/models/flux2-klein")), "state"));
        engines.kleinState = Engines.State.loading(0.4167);
        Object loading = json(getPath("/v1/models"));
        assertEquals("loading", get(loading, "data", 1, "state", "status"));
        assertEquals(0.417, ((Number) get(loading, "data", 1, "state", "progress")).doubleValue(), 1e-9);
        assertEquals(false, get(loading, "data", 1, "loaded"));
        engines.kleinState = Engines.State.LOADED;
        assertEquals(Map.of("status", "loaded"), get(json(getPath("/v1/models/flux2-klein")), "state"));
        assertEquals(true, get(json(getPath("/v1/models/flux2-klein")), "loaded"));
    }

    /**
     * POST /v1/models/{id}/download: a 202 with the model as listed, downloading, while it runs; a 200 for one on disk;
     * its refusals as the engines give them, the disk's a 409. DELETE stops it: a 200 with the model as listed after.
     * Ids with slashes, as the other model routes take them.
     */
    @Test void theDownloadRoutes() throws Exception {
        String ref = "someone/some-model-GGUF:Q4_K_M";
        var started = post("/v1/models/" + ref + "/download", "");
        assertEquals(202, started.statusCode(), started.body());
        assertEquals(ref, get(json(started), "id"));
        assertEquals(Map.of("status", "downloading", "progress", 0.4, "downloaded_bytes", 40L, "total_bytes", 100L),
                longs(get(json(started), "state")));
        var onDisk = post("/v1/models/qwen3-4b/download", "");
        assertEquals(200, onDisk.statusCode());
        assertEquals("loaded", get(json(onDisk), "state", "status"));
        var stopped = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/models/" + ref + "/download"))
                .DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, stopped.statusCode());
        assertEquals("not_loaded", get(json(stopped), "state", "status"));
        assertEquals(List.of("DOWNLOAD " + ref, "DOWNLOAD qwen3-4b", "CANCEL " + ref), engines.downloads);

        assertEquals("model_not_found", get(json(post("/v1/models/missing/download", "")), "error", "code"));
        engines.downloadFails = ApiError.download(new org.fornax4j.hub.HubException(
                org.fornax4j.hub.HubException.Reason.DISK_SPACE, null, "needs 9 GB more in /home/someone/.cache/hf, which has 2 GB free"));
        var full = post("/v1/models/" + ref + "/download", "");
        assertEquals(409, full.statusCode());
        assertEquals("insufficient_disk", get(json(full), "error", "code"));
        assertFalse(full.body().contains("/home/someone"), "no local paths: " + full.body());

        assertEquals("GET, HEAD, POST, DELETE", FornaxServer.allowed("/v1/models/qwen3-4b/download"));
        assertEquals(404, getPath("/v1/models/" + ref + "/download").statusCode(), "a GET is a model by that id");
        assertEquals(true, get(json(getPath("/health")), "downloads"));
    }

    /** --no-download-route: both download routes refused, and /health says so, for a client to hide its downloads. */
    @Test void theDownloadRouteTurnedOff() throws Exception {
        try (var off = FornaxServer.builder().port(0).engines(engines).log(s -> {}).downloadRoute(false).build().start()) {
            var base = "http://127.0.0.1:" + off.port();
            for (String method : List.of("POST", "DELETE")) {
                var r = http.send(HttpRequest.newBuilder(URI.create(base + "/v1/models/qwen3-4b/download"))
                        .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(404, r.statusCode(), method);
                assertEquals("download_route_off", get(json(r), "error", "code"));
            }
            var health = http.send(HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(false, get(json(health), "downloads"));
            assertTrue(engines.downloads.isEmpty(), "nothing asked of the engines");
        }
    }

    /** A download's state: its progress and bytes where known, and a failed download's error until the next. */
    @Test void aDownloadsStateSaysHowFarAndWhyItFailed() {
        assertEquals(Map.of("status", "downloading"), FornaxServer.stateJson(Engines.State.downloading(Double.NaN, -1, -1)));
        assertEquals(Map.of("status", "downloading", "progress", 0.5, "downloaded_bytes", 5L, "total_bytes", 10L),
                FornaxServer.stateJson(Engines.State.downloading(0.5, 5, 10)));
        assertEquals(Map.of("status", "not_loaded", "error", Map.of("code", "checksum_mismatch", "message", "bad bytes")),
                FornaxServer.stateJson(Engines.State.NOT_LOADED.failed(new Engines.Failure("checksum_mismatch", "bad bytes"))));
    }

    /**
     * A model in a download's state has no sizes, even where its files on disk gave some (a download finishing as the
     * listing reads it): its files aren't all its own yet. In any other state, a failed download's included, it keeps
     * them.
     */
    @Test void aModelBeingDownloadedHasNoSizes() {
        var sized = new Engines.Listed("m", "chat", Engines.State.NOT_LOADED, org.fornax4j.hub.ModelFacts.NONE,
                List.of("chat"), 0, 2500, 2300, true);
        var downloading = sized.with(Engines.State.downloading(0.5, 5, 10));
        assertEquals(List.of(-1L, -1L), List.of(downloading.sizeBytes(), downloading.diskBytes()));
        assertEquals(Engines.Status.DOWNLOADING, downloading.state().status());
        assertTrue(downloading.pinned());
        var failed = sized.with(Engines.State.NOT_LOADED.failed(new Engines.Failure("checksum_mismatch", "bad bytes")));
        assertEquals(List.of(2500L, 2300L), List.of(failed.sizeBytes(), failed.diskBytes()));
        var loaded = sized.with(Engines.State.LOADED);
        assertEquals(List.of(2500L, 2300L), List.of(loaded.sizeBytes(), loaded.diskBytes()));
    }

    /** A speech model in a download's state has no voices, as it has no sizes; in any other state it keeps them. */
    @Test void aModelBeingDownloadedHasNoVoices() {
        var voices = List.of(new org.fornax4j.api.Voice("af_heart", "en-US", "female"));
        var listed = new Engines.Listed("kokoro", "speech", Engines.State.NOT_LOADED,
                org.fornax4j.hub.ModelFacts.NONE, List.of("speech"), 0, 2500, 2300, false, -1, voices);
        assertEquals(List.of(), listed.with(Engines.State.downloading(0.5, 5, 10)).voices());
        assertEquals(voices, listed.with(Engines.State.LOADED).voices());
        assertEquals(voices, listed.with(Engines.State.NOT_LOADED.failed(new Engines.Failure("checksum_mismatch", "x")))
                .voices());
    }

    /** A map with its whole numbers as longs, as the parser may give them as ints. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> longs(Object o) {
        var out = new java.util.LinkedHashMap<String, Object>();
        ((Map<String, Object>) o).forEach((k, v) -> out.put(k, v instanceof Integer i ? (Object) i.longValue() : v));
        return out;
    }

    @Test void aLoadsProgressIsKeptFrom0To1() {
        assertEquals(Map.of("status", "loading", "progress", 1.0), FornaxServer.stateJson(Engines.State.loading(1.2)));
        assertEquals(Map.of("status", "loading", "progress", 0.0), FornaxServer.stateJson(Engines.State.loading(-0.1)));
        assertEquals(Map.of("status", "not_loaded"), FornaxServer.stateJson(new Engines.State(Engines.Status.NOT_LOADED, 0.5)));
    }

    @Test void embeddings() throws Exception {
        var r = post("/v1/embeddings", "{\"input\": [\"a\", \"b\"]}");
        assertEquals(200, r.statusCode(), r.body());
        Object j = json(r);
        assertEquals("list", get(j, "object"));
        assertEquals("qwen3-embedding-0.6b", get(j, "model"));
        assertEquals("embedding", get(j, "data", 1, "object"));
        assertEquals(1L, get(j, "data", 1, "index"));
        assertEquals(List.of(0.6, 0.8, 0.0, 1.0), get(j, "data", 1, "embedding"));
        assertEquals(4L, get(j, "usage", "prompt_tokens"));   // the stub's: each text's length plus one
        assertEquals(4L, get(j, "usage", "total_tokens"));

        // base64: little-endian float32s, which the openai clients ask for by default
        Object b = json(post("/v1/embeddings", "{\"model\": \"e\", \"input\": \"a\", \"encoding_format\": \"base64\"}"));
        ByteBuffer buf = ByteBuffer.wrap(Base64.getDecoder().decode((String) get(b, "data", 0, "embedding"))).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0.6f, buf.getFloat());
        assertEquals(0.8f, buf.getFloat());
        assertEquals("e", engines.models.get(engines.models.size() - 1));

        // dimensions: the first n, normalised again
        Object d = json(post("/v1/embeddings", "{\"input\": \"a\", \"dimensions\": 1}"));
        assertEquals(List.of(1.0), get(d, "data", 0, "embedding"));
        assertEquals(400, post("/v1/embeddings", "{\"input\": \"a\", \"dimensions\": 99}").statusCode());
        assertEquals(400, post("/v1/embeddings", "{\"input\": [[1, 2, 3]]}").statusCode(), "token arrays");
        assertEquals(400, post("/v1/embeddings", "{\"input\": []}").statusCode());
        for (String empty : List.of("\"\"", "[\"a\", \"\"]"))   // OpenAI refuses an empty string, which has no embedding
            assertEquals(400, post("/v1/embeddings", "{\"input\": " + empty + "}").statusCode(), empty);
        assertEquals(400, post("/v1/embeddings", "{\"input\": \"a\", \"encoding_format\": \"int8\"}").statusCode());
    }

    /**
     * The shape llama-server, Jina and Cohere use, field for field: results best first, each its document's index and
     * relevance_score, and the usage; nothing else at the top, so a client built against these names reads it as theirs.
     */
    @Test void rerank() throws Exception {
        var r = post("/v1/rerank", "{\"model\": \"scorer\", \"query\": \"kiln\", \"documents\": [\"a\", \"abc\", \"ab\"]}");
        assertEquals(200, r.statusCode(), r.body());
        Object j = json(r);
        assertEquals(List.of("model", "results", "usage"), List.copyOf(((Map<?, ?>) j).keySet()));
        assertEquals("scorer", get(j, "model"));
        assertEquals(List.of(Map.of("index", 1L, "relevance_score", 0.03), Map.of("index", 2L, "relevance_score", 0.02),
                Map.of("index", 0L, "relevance_score", 0.01)), get(j, "results"), "best first, whatever order the engine gave");
        assertEquals(List.of("index", "relevance_score"), List.copyOf(((Map<?, ?>) get(j, "results", 0)).keySet()));
        assertEquals(Map.of("prompt_tokens", 18L, "total_tokens", 18L), get(j, "usage"), "the engine's count");
        assertEquals("kiln|a|abc|ab", engines.reranked.getLast(), "every document scored, in order");
    }

    /** top_n keeps the best n; past the documents, all; missing or null, all. Documents may be Cohere's {"text": ...}. */
    @Test void rerankTopNAndTextObjects() throws Exception {
        String docs = "[\"a\", {\"text\": \"abc\", \"title\": \"t\"}, \"ab\"]";
        Object two = json(post("/v1/rerank", "{\"model\": \"s\", \"query\": \"q\", \"documents\": " + docs + ", \"top_n\": 2}"));
        assertEquals(List.of(1L, 2L), ((List<?>) get(two, "results")).stream().map(x -> get(x, "index")).toList());
        assertEquals("q|a|abc|ab", engines.reranked.getLast(), "the object's text");
        for (String n : List.of(", \"top_n\": 99", ", \"top_n\": null", "")) {
            Object all = json(post("/v1/rerank", "{\"model\": \"s\", \"query\": \"q\", \"documents\": " + docs + n + "}"));
            assertEquals(3, ((List<?>) get(all, "results")).size(), n);
        }
        Object empty = json(post("/v1/rerank", "{\"model\": \"s\", \"query\": \"q\", \"documents\": [\"\", \"a\"]}"));
        assertEquals(2, ((List<?>) get(empty, "results")).size(), "an empty document is scored: its pair has tokens");
    }

    /** Each malformed field is a 400 naming it, before any engine runs; a model that names nothing a 404. */
    @Test void rerankRefusesEachBadFieldByName() throws Exception {
        String ok = "\"model\": \"s\", \"query\": \"q\", \"documents\": [\"a\"]";
        for (String[] c : new String[][] {
                {"{\"model\": 3, \"query\": \"q\", \"documents\": [\"a\"]}", "model"},
                {"{\"model\": \"s\", \"documents\": [\"a\"]}", "query"},
                {"{\"model\": \"s\", \"query\": \"\", \"documents\": [\"a\"]}", "query"},
                {"{\"model\": \"s\", \"query\": \"  \", \"documents\": [\"a\"]}", "query"},
                {"{\"model\": \"s\", \"query\": [\"q\"], \"documents\": [\"a\"]}", "query"},
                {"{\"model\": \"s\", \"query\": \"a\\u0000b\", \"documents\": [\"a\"]}", "query"},
                {"{\"model\": \"s\", \"query\": \"q\"}", "documents"},
                {"{\"model\": \"s\", \"query\": \"q\", \"documents\": []}", "documents"},
                {"{\"model\": \"s\", \"query\": \"q\", \"documents\": \"a\"}", "documents"},
                {"{\"model\": \"s\", \"query\": \"q\", \"documents\": [1]}", "documents"},
                {"{\"model\": \"s\", \"query\": \"q\", \"documents\": [null]}", "documents"},
                {"{\"model\": \"s\", \"query\": \"q\", \"documents\": [{\"title\": \"a\"}]}", "documents"},
                {"{\"model\": \"s\", \"query\": \"q\", \"documents\": [\"a\\u0000\"]}", "documents"},
                {"{" + ok + ", \"top_n\": 0}", "top_n"},
                {"{" + ok + ", \"top_n\": -1}", "top_n"},
                {"{" + ok + ", \"top_n\": 1.5}", "top_n"},
                {"{" + ok + ", \"top_n\": \"2\"}", "top_n"}}) {
            var r = post("/v1/rerank", c[0]);
            assertEquals(400, r.statusCode(), c[0]);
            assertEquals(c[1], get(json(r), "error", "param"), c[0] + ": " + r.body());
            assertEquals("invalid_request_error", get(json(r), "error", "type"), c[0]);
        }
        assertEquals(List.of(), engines.reranked, "no engine was asked");
        assertEquals(200, post("/v1/rerank", "{\"query\": \"q\", \"documents\": [\"a\"]}").statusCode());
        assertEquals(List.of("qwen3-reranker-0.6b"), engines.models, "a request that names none gets the default");
        var chat = post("/v1/rerank", "{\"model\": \"qwen3-4b\", \"query\": \"q\", \"documents\": [\"a\"]}");
        assertEquals(400, chat.statusCode(), "a chat model");
        assertEquals("model", get(json(chat), "error", "param"));
        assertEquals(404, post("/v1/rerank", "{\"model\": \"missing\", \"query\": \"q\", \"documents\": [\"a\"]}").statusCode());
    }

    /**
     * At most MAX_RERANK_DOCUMENTS documents, a 400 on documents past it, and a query of at most MAX_RERANK_QUERY
     * characters, a 400 on query past it; a method other than POST is a 405 saying POST,
     * and a preflight from an origin it doesn't allow gets no CORS headers, as for the other POST routes.
     */
    @Test void rerankHasALimitAndTakesOnlyPost() throws Exception {
        String many = "[" + String.join(",", java.util.Collections.nCopies(FornaxServer.MAX_RERANK_DOCUMENTS + 1, "\"a\"")) + "]";
        var tooMany = post("/v1/rerank", "{\"model\": \"s\", \"query\": \"q\", \"documents\": " + many + "}");
        assertEquals(400, tooMany.statusCode(), tooMany.body());
        assertEquals("documents", get(json(tooMany), "error", "param"));
        String most = "[" + String.join(",", java.util.Collections.nCopies(FornaxServer.MAX_RERANK_DOCUMENTS, "\"a\"")) + "]";
        assertEquals(200, post("/v1/rerank", "{\"model\": \"s\", \"query\": \"q\", \"documents\": " + most + "}").statusCode());
        // the query: at most MAX_RERANK_QUERY characters, counted as Java counts them (an é is one), a 400 on query past it
        var longQuery = post("/v1/rerank", "{\"model\": \"s\", \"query\": \"" + "a".repeat(FornaxServer.MAX_RERANK_QUERY + 1)
                + "\", \"documents\": [\"a\"]}");
        assertEquals(400, longQuery.statusCode(), longQuery.body());
        assertEquals("query", get(json(longQuery), "error", "param"));
        assertTrue(longQuery.body().contains("at most " + FornaxServer.MAX_RERANK_QUERY), longQuery.body());
        int asked = engines.reranked.size();
        assertEquals(200, post("/v1/rerank", "{\"model\": \"s\", \"query\": \"" + "\u00e9".repeat(FornaxServer.MAX_RERANK_QUERY)
                + "\", \"documents\": [\"a\"]}").statusCode());
        assertEquals(asked + 1, engines.reranked.size(), "only the query at the limit reached the engine");
        var get = getPath("/v1/rerank");
        assertEquals(405, get.statusCode());
        assertEquals("POST", get.headers().firstValue("Allow").orElseThrow());
        assertEquals("method_not_allowed", get(json(get), "error", "code"));
    }

    /** The pool refusing the reranker's load for want of memory is the 409 every route gives. */
    @Test void aRerankerThatDoesntFitIsA409() throws Exception {
        org.fornax4j.NoRoomException refused;
        try (var pool = new org.fornax4j.ModelPool(100, null, 0, 50)) {
            pool.acquire("CHAT:qwen3-4b", 60, () -> () -> {}).close();
            refused = assertThrows(org.fornax4j.NoRoomException.class, () -> pool.hold(
                    "RERANK:/models/scorer.gguf", 50, org.fornax4j.ModelPool.Admission.EXISTING));
        }
        engines.rerankFailure = refused;
        var r = post("/v1/rerank", "{\"model\": \"/models/scorer.gguf\", \"query\": \"q\", \"documents\": [\"a\"]}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertEquals("model", get(json(r), "error", "param"));
        assertFalse(r.body().contains("RERANK:"), r.body());
    }

    @Test void images() throws Exception {
        var r = post("/v1/images/generations", "{\"model\": \"flux2-klein\", \"prompt\": \"a kiln\", \"size\": \"512x256\", \"n\": 2, \"seed\": 5, \"steps\": 4}");
        assertEquals(200, r.statusCode(), r.body());
        Object j = json(r);
        assertEquals("application/json", r.headers().firstValue("Content-Type").orElseThrow());
        // the shape it had before its PNGs were streamed: these fields in this order, each image b64_json alone
        assertEquals(List.of("created", "data", "output_format", "size"), List.copyOf(((Map<?, ?>) j).keySet()));
        assertEquals(System.currentTimeMillis() / 1000, ((Number) get(j, "created")).longValue(), 60);
        assertEquals("png", get(j, "output_format"));
        assertEquals("512x256", get(j, "size"));
        assertEquals(List.of("b64_json"), List.copyOf(((Map<?, ?>) get(j, "data", 1)).keySet()));
        assertEquals(2, ((List<?>) get(j, "data")).size());
        var img = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode((String) get(j, "data", 0, "b64_json"))));
        assertEquals(512, img.getWidth());
        assertEquals(256, img.getHeight());
        assertEquals("ImageJob[prompt=a kiln, width=512, height=256, steps=4, cfg=null, seed=5, n=2, textEncoder=null, upsample=false]", engines.requests.get(0));
        // steps left out are the model's to choose (ModelCatalog.imageSteps), as cfg is
        assertEquals(200, post("/v1/images/generations", "{\"model\": \"flux2-klein\", \"prompt\": \"p\", \"size\": \"64x64\"}").statusCode());
        assertTrue(engines.requests.get(engines.requests.size() - 1).contains("steps=null, cfg=null"), engines.requests.toString());
        assertEquals(400, post("/v1/images/generations", "{\"prompt\": \"a kiln\"}").statusCode(), "no default image model");
        for (String bad : List.of("{\"model\": \"m\"}", "{\"model\": \"m\", \"prompt\": \"p\", \"size\": \"500x500\"}",
                "{\"model\": \"m\", \"prompt\": \"p\", \"size\": \"big\"}", "{\"model\": \"m\", \"prompt\": \"p\", \"n\": 9}",
                "{\"model\": \"m\", \"prompt\": \"p\", \"size\": \"1024x1024x\"}", "{\"model\": \"m\", \"prompt\": \"p\", \"size\": \"+1024x1024\"}",
                "{\"model\": \"m\", \"prompt\": \"p\", \"size\": \"1024x+1024\"}", "{\"model\": \"m\", \"prompt\": \"p\", \"size\": \" 1024x1024\"}",
                "{\"model\": \"m\", \"prompt\": \"p\", \"size\": \"\u0661\u0660\u0662\u0664x1024\"}", "{\"model\": \"m\", \"prompt\": \"p\", \"size\": 1024}",
                "{\"model\": \"m\", \"prompt\": \"p\", \"response_format\": \"url\"}",
                "{\"model\": \"m\", \"prompt\": \"p\", \"n\": 4294967297}", "{\"model\": \"m\", \"prompt\": \"p\", \"n\": -1}"))
            assertEquals(400, post("/v1/images/generations", bad).statusCode(), bad);
        // refused as fornax-api's clients and in-process providers refuse them (Requests), naming the field
        for (String[] bad : new String[][] {{"\"size\": \"2048x2064\"", "size", "size can be at most 4 megapixels (2048x2048, or 4096x1024)"},
                {"\"steps\": 101", "steps", "steps can be at most 100"}, {"\"cfg_scale\": -1", "cfg_scale", "cfg_scale must be 0 or more"},
                {"\"n\": 9", "n", "n can be at most 8"}, {"\"cfg_scale\": 1e400", "cfg_scale", "cfg_scale must be finite"},
                {"\"cfg_scale\": \"high\"", "cfg_scale", "cfg_scale must be 0 or more"}}) {
            var x = post("/v1/images/generations", "{\"model\": \"m\", \"prompt\": \"p\", " + bad[0] + "}");
            assertEquals(400, x.statusCode(), bad[0]);
            assertEquals(bad[1], get(json(x), "error", "param"));
            assertEquals(bad[2], get(json(x), "error", "message"));
        }
        var blank = post("/v1/images/generations", "{\"model\": \"m\", \"prompt\": \" \"}");
        assertEquals(400, blank.statusCode());
        assertEquals("prompt", get(json(blank), "error", "param"));
        // the prompt's length is capped, as its encoding's memory grows with the square of its tokens
        var tooLong = post("/v1/images/generations", "{\"model\": \"flux2-klein\", \"prompt\": \""
                + "a".repeat(FornaxServer.MAX_IMAGE_PROMPT + 1) + "\"}");
        assertEquals(400, tooLong.statusCode());
        assertEquals("prompt", get(json(tooLong), "error", "param"));
        assertEquals("prompt can be at most 4000 characters", get(json(tooLong), "error", "message"));
        assertEquals(200, post("/v1/images/generations", "{\"model\": \"flux2-klein\", \"size\": \"64x64\", \"prompt\": \""
                + "\u00e9".repeat(FornaxServer.MAX_IMAGE_PROMPT) + "\"}").statusCode());
        assertEquals("prompt is required", get(json(blank), "error", "message"));
    }

    /**
     * {@code stream: true}: server-sent events, each image's progress a comment that OpenAI's clients skip, each image an
     * {@code image_generation.completed} event with its PNG, then [DONE]. A stream that isn't true or false is a 400 on
     * it, and a model the server hasn't is still an error status, not a stream.
     */
    @Test void imagesStreamed() throws Exception {
        var r = post("/v1/images/generations", "{\"model\": \"flux2-klein\", \"prompt\": \"a kiln\", \"size\": \"128x64\", "
                + "\"n\": 2, \"upsample\": true, \"stream\": true}");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
        assertTrue(r.body().contains(": fornax progress {\"progress\":1.0,\"total\":2.0,\"message\":\"Image 1 of 2\",\"remaining\":2.5}\n\n"), r.body());
        assertTrue(r.body().contains(": fornax progress {\"progress\":2.0,\"total\":2.0,\"message\":\"Image 2 of 2\"}\n\n"),
                "no estimate: no remaining: " + r.body());
        assertTrue(r.body().indexOf("Image 2 of 2") < r.body().indexOf("data: "), "progress before the images: " + r.body());
        assertTrue(r.body().endsWith("data: [DONE]\n\n"), r.body());
        List<Object> images = events(r.body());
        assertEquals(2, images.size());
        for (Object e : images) {
            assertEquals("image_generation.completed", get(e, "type"));
            assertEquals("128x64", get(e, "size"));
            assertEquals("png", get(e, "output_format"));
            assertEquals("upsampled: a kiln", get(e, "revised_prompt"));
            var img = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode((String) get(e, "b64_json"))));
            assertEquals(128, img.getWidth());
        }
        var notABoolean = post("/v1/images/generations", "{\"model\": \"flux2-klein\", \"prompt\": \"p\", \"stream\": \"yes\"}");
        assertEquals(400, notABoolean.statusCode());
        assertEquals("stream", get(json(notABoolean), "error", "param"));
        var plain = post("/v1/images/generations", "{\"model\": \"flux2-klein\", \"prompt\": \"p\", \"size\": \"64x64\", \"stream\": false}");
        assertEquals("application/json", plain.headers().firstValue("Content-Type").orElseThrow());
        var missing = edit(FormPart.field("model", "missing"), FormPart.field("prompt", "p"), FormPart.field("stream", "true"),
                FormPart.file("image", picture("png", 64, 64)));
        assertEquals(404, missing.statusCode(), "refused before the stream began: " + missing.body());
    }

    /** An edit streamed as a draw is, its form's {@code stream} field {@code true}, each image an image_edit.completed. */
    @Test void anEditStreamed() throws Exception {
        var r = edit(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "make it night"),
                FormPart.file("image", picture("png", 64, 64)), FormPart.field("stream", "true"));
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains(": fornax progress {\"progress\":1.0,\"total\":1.0,\"message\":\"Image 1 of 1\",\"remaining\":2.5}"), r.body());
        List<Object> images = events(r.body());
        assertEquals(1, images.size());
        assertEquals("image_edit.completed", get(images.getFirst(), "type"));
        assertEquals(400, edit(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "p"),
                FormPart.file("image", picture("png", 64, 64)), FormPart.field("stream", "maybe")).statusCode());
    }

    /** A client that hangs up on a streamed draw stops it: the engines are told to stop. */
    @Test void aClientThatHangsUpOnStreamedImagesStopsThem() throws Exception {
        Sse.keepAliveMillis = 50;
        engines.progressHeld = new CountDownLatch(1);
        try {
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                byte[] body = "{\"model\": \"flux2-klein\", \"prompt\": \"p\", \"size\": \"64x64\", \"n\": 2, \"stream\": true}"
                        .getBytes(StandardCharsets.UTF_8);
                OutputStream out = s.getOutputStream();
                out.write(("POST /v1/images/generations HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                        + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
                assertTrue(s.getInputStream().read(new byte[200]) > 0, "the stream started");
            }   // and the client hangs up after the first image's progress
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!engines.imagesStopped && System.nanoTime() < until) Thread.sleep(10);
            assertTrue(engines.imagesStopped, "the server stopped the drawing");
        } finally {
            engines.progressHeld = null;
            Sse.keepAliveMillis = 3_000;
        }
    }

    /**
     * A streamed draw or edit that fails once its progress has gone out (and so its status) ends in an error event, as a
     * streamed chat's, and no [DONE]; a streamed edit's turn is given back all the same, so the next edit runs.
     */
    @Test void streamedImagesThatFailPartWayEndInAnErrorEvent() throws Exception {
        engines.imageFailure = new org.fornax4j.ModelFailedException("a computation failed in /home/someone/models/m.gguf");
        var drawn = post("/v1/images/generations", "{\"model\": \"flux2-klein\", \"prompt\": \"p\", \"size\": \"64x64\", "
                + "\"stream\": true}");
        var edited = edit(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "p"),
                FormPart.file("image", picture("png", 64, 64)), FormPart.field("stream", "true"));
        for (var r : List.of(drawn, edited)) {
            assertEquals(200, r.statusCode(), r.body());
            assertTrue(r.body().contains(": fornax progress "), r.body());
            assertFalse(r.body().contains("[DONE]") || r.body().contains("m.gguf"), r.body());
            String[] blocks = r.body().strip().split("\n\n");
            Object last = org.fornax4j.Json.parse(blocks[blocks.length - 1].substring(6));
            assertEquals("model_failed", get(last, "error", "code"), r.body());
        }
        engines.imageFailure = null;
        var next = pool(() -> edit(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "p"),
                FormPart.file("image", picture("png", 64, 64)), FormPart.field("stream", "true")));
        assertEquals(1, events(next.body()).size(), "the edit's turn was given back: " + next.body());
    }

    /** {@code call} on a thread of its own, waited for at most 10 seconds: a call that would hang fails the test. */
    private static <T> T pool(java.util.concurrent.Callable<T> call) throws Exception {
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try { return pool.submit(call).get(10, TimeUnit.SECONDS); }
        finally { pool.shutdownNow(); }
    }

    /**
     * A streamed edit whose client hangs up while it waits its turn behind another isn't run once its turn comes: nothing
     * decoded, downloaded or loaded for no one.
     */
    @Test void aStreamedEditWhoseClientHasGoneIsntRunInItsTurn() throws Exception {
        Sse.keepAliveMillis = 50;
        engines.editHeld = new CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var first = pool.submit(() -> edit(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "p"),
                    FormPart.file("image", picture("png", 64, 64))));
            assertTrue(engines.editStarted.await(10, TimeUnit.SECONDS), "the first edit is running");
            byte[] body = multipart("gone", List.of(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "gone"),
                    FormPart.file("image", picture("png", 64, 64)), FormPart.field("stream", "true")));
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                OutputStream out = s.getOutputStream();
                out.write(("POST /v1/images/edits HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                        + "\r\nContent-Type: multipart/form-data; boundary=gone\r\nContent-Length: " + body.length
                        + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
                assertTrue(s.getInputStream().read(new byte[200]) > 0, "the stream started: a keep-alive as it waits");
            }   // and the client hangs up while it waits its turn
            Thread.sleep(500);   // ten keep-alives: the server has found it gone
            engines.editHeld.countDown();
            assertEquals(200, first.get(10, TimeUnit.SECONDS).statusCode());
            Thread.sleep(300);
            assertEquals(1, engines.edited.size(), "only the first was edited: " + engines.edited);
            assertFalse(engines.imagesStopped, "the gone one wasn't started to be stopped");
        } finally {
            engines.editHeld.countDown();
            pool.shutdownNow();
            Sse.keepAliveMillis = 3_000;
        }
    }

    /**
     * A handler that blocks (here an edit held in its engine) holds only its own thread: /health still answers. The
     * server's handlers run on an executor of its own; on the JDK's one dispatcher thread, the edit would hold every
     * request behind it (#1290).
     */
    @Test void aHeldHandlerDoesntStallHealth() throws Exception {
        engines.editHeld = new CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            pool.submit(() -> edit(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "p"),
                    FormPart.file("image", picture("png", 64, 64))));
            assertTrue(engines.editStarted.await(10, TimeUnit.SECONDS), "the edit is running, held");
            var health = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/health"))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode(), health.body());
        } finally {
            engines.editHeld.countDown();
            pool.shutdownNow();
        }
    }

    // ---- /v1/images/edits ----

    /** A multipart request to /v1/images/edits of these parts. */
    HttpResponse<String> edit(FormPart... parts) throws Exception {
        return http.send(multipartRequest("http://127.0.0.1:" + server.port() + "/v1/images/edits", List.of(parts)),
                HttpResponse.BodyHandlers.ofString());
    }

    /**
     * One image to edit, as OpenAI's clients send it: the numbers as text, the size the image's (to multiples of 16)
     * where the request names none, and the reply in /v1/images/generations' shape.
     */
    @Test void anEditOfOneImage() throws Exception {
        var r = edit(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "make it night"),
                FormPart.file("image", picture("png", 200, 120)), FormPart.field("seed", "5"), FormPart.field("steps", " 4 "));
        assertEquals(200, r.statusCode(), r.body());
        Object j = json(r);
        assertEquals(List.of("created", "data", "output_format", "size"), List.copyOf(((Map<?, ?>) j).keySet()));
        assertEquals("png", get(j, "output_format"));
        assertEquals("192x112", get(j, "size"), "the image's, in multiples of 16");
        assertEquals(1, ((List<?>) get(j, "data")).size());
        var img = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode((String) get(j, "data", 0, "b64_json"))));
        assertEquals(192, img.getWidth());
        assertEquals("qwen-image-edit|ImageJob[prompt=make it night, width=192, height=112, steps=4, cfg=null, seed=5, n=1, textEncoder=null, upsample=false]"
                + "|png 200x120|no mask", engines.edited.getLast());
    }

    /**
     * A phone's picture, stored on its side with an EXIF orientation, is edited the way it is seen, as Studio takes it:
     * 128x64 stored and turned a quarter (6), its size and its default edit's are 64x128, and it decodes upright.
     */
    @Test void aPhonesPictureIsEditedTheWayItIsSeen() throws Exception {
        var stored = new java.awt.image.BufferedImage(128, 64, java.awt.image.BufferedImage.TYPE_INT_RGB);
        stored.setRGB(0, 0, 0xFFFFFF);   // top left stored: top right seen, once turned clockwise
        var out = new java.io.ByteArrayOutputStream();
        ImageIO.write(stored, "jpeg", out);
        byte[] plain = out.toByteArray();
        // its EXIF segment: big-endian, one entry, the orientation (0x0112), a short, 6
        byte[] exif = {(byte) 0xFF, (byte) 0xE1, 0, 2 + 6 + 8 + 2 + 12, 'E', 'x', 'i', 'f', 0, 0, 'M', 'M', 0, 42, 0, 0, 0,
                8, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0};
        var turned = new java.io.ByteArrayOutputStream();
        turned.write(plain, 0, 2);
        turned.write(exif);
        turned.write(plain, 2, plain.length - 2);
        byte[] phone = turned.toByteArray();

        var r = edit(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "make it night"),
                FormPart.file("image", phone), FormPart.field("seed", "5"));
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("64x128", get(json(r), "size"));
        assertTrue(engines.edited.getLast().endsWith("|jpeg 64x128|no mask"), engines.edited.getLast());
        var seen = ImageFile.of("image", new Multipart.Part("image", "phone.jpg", phone)).decode();
        assertEquals(64, seen.getWidth());
        assertEquals(128, seen.getHeight());
        assertTrue((seen.getRGB(63, 0) & 0xFF) > 200, "the stored top left is at the top right");
        for (int o = 1; o <= 8; o++) {   // 5 to 8 are seen a quarter turned; 1 to 4 keep their width and height
            phone[2 + 29] = (byte) o;
            var file = ImageFile.of("image", new Multipart.Part("image", "phone.jpg", phone));
            boolean turnedQuarter = o >= 5;
            assertEquals(turnedQuarter ? "64x128" : "128x64", file.width() + "x" + file.height(), "orientation " + o);
            var decoded = file.decode();
            assertEquals(file.width() + "x" + file.height(), decoded.getWidth() + "x" + decoded.getHeight(), "orientation " + o);
        }
    }

    /**
     * Several images, sent as image and as image[] (OpenAI's clients send either), in the order sent, PNG and JPEG; and
     * n, size and cfg_scale as /v1/images/generations takes them.
     */
    @Test void anEditOfSeveralImages() throws Exception {
        var r = edit(FormPart.field("model", "flux2-klein"), FormPart.field("prompt", "the cat on the sofa"),
                FormPart.file("image", picture("png", 100, 60)), FormPart.file("image[]", picture("jpeg", 32, 32)),
                FormPart.file("image", picture("png", 64, 64)), FormPart.field("n", "2"), FormPart.field("size", "128x64"),
                FormPart.field("cfg_scale", "1.5"), FormPart.field("seed", "9"));
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(2, ((List<?>) get(json(r), "data")).size());
        assertEquals("128x64", get(json(r), "size"));
        assertEquals("flux2-klein|ImageJob[prompt=the cat on the sofa, width=128, height=64, steps=null, cfg=1.5, seed=9, n=2, textEncoder=null, upsample=false]"
                + "|png 100x60,jpeg 32x32,png 64x64|no mask", engines.edited.getLast());
        var auto = edit(FormPart.field("model", "flux2-klein"), FormPart.field("prompt", "p"), FormPart.field("size", "auto"),
                FormPart.file("image[]", picture("jpeg", 32, 32)), FormPart.file("image[]", picture("png", 100, 60)));
        assertEquals("64x64", get(json(auto), "size"), "the first image's, at least 64 a side");
    }

    /**
     * Fornax4j's own text_encoder is passed on by both image routes as named, and only a string that names something
     * is taken: anything else is a 400 on it, before the engines are asked (#758).
     */
    @Test void aTextEncoderIsPassedOnByBothImageRoutes() throws Exception {
        var r = post("/v1/images/generations", "{\"model\": \"flux2-klein\", \"prompt\": \"p\", \"size\": \"64x64\", "
                + "\"text_encoder\": \"someone/enc-GGUF:Q8_0\"}");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(engines.requests.getLast().endsWith(", textEncoder=someone/enc-GGUF:Q8_0, upsample=false]"), engines.requests.getLast());
        int asked = engines.requests.size();
        String notAString = "text_encoder must be a string: an org/name:TAG reference or a chat model's alias";
        String blank = "text_encoder must not be blank: leave it out for the model's own";
        for (String[] bad : new String[][] {{"5", notAString}, {"[\"a.gguf\"]", notAString}, {"{}", notAString},
                {"true", notAString}, {"\" \"", blank}, {"\"a\\nb\"", "text_encoder has a control character in it"},
                {"\"" + "a".repeat(4097) + "\"", "text_encoder can be at most 4096 characters"}}) {
            var x = post("/v1/images/generations", "{\"model\": \"flux2-klein\", \"prompt\": \"p\", \"text_encoder\": " + bad[0] + "}");
            assertEquals(400, x.statusCode(), bad[0]);
            assertEquals("text_encoder", get(json(x), "error", "param"));
            assertEquals(bad[1], get(json(x), "error", "message"));
        }
        assertEquals(asked, engines.requests.size(), "none reached the engines");
        var edit = edit(FormPart.field("model", "flux2-klein"), FormPart.field("prompt", "p"),
                FormPart.file("image", picture("png", 64, 64)), FormPart.field("text_encoder", "someone/Enc-GGUF:Q8_0"));
        assertEquals(200, edit.statusCode(), edit.body());
        assertTrue(engines.edited.getLast().contains(", textEncoder=someone/Enc-GGUF:Q8_0, upsample=false]|"), engines.edited.getLast());
        int edits = engines.edited.size();
        var refused = edit(FormPart.field("model", "flux2-klein"), FormPart.field("prompt", "p"),
                FormPart.file("image", picture("png", 64, 64)), FormPart.field("text_encoder", " "));
        assertEquals(400, refused.statusCode(), refused.body());
        assertEquals("text_encoder", get(json(refused), "error", "param"));
        assertEquals(blank, get(json(refused), "error", "message"));
        assertEquals(edits, engines.edited.size());
    }

    /**
     * Fornax4j's own upsample is passed on by both image routes, a JSON boolean or a form's true or false, and each image
     * of an upsampled reply carries the caption it was drawn from as revised_prompt, OpenAI's name; one not upsampled
     * has none. Anything else is a 400 on upsample, before the engines are asked (#825).
     */
    @Test void upsampleIsPassedOnByBothImageRoutesAndTheirRepliesSayWhatWasDrawn() throws Exception {
        var r = post("/v1/images/generations", "{\"model\": \"flux3-klein\", \"prompt\": \"a fox\", \"size\": \"64x64\", "
                + "\"n\": 2, \"upsample\": true}");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(engines.requests.getLast().endsWith(", upsample=true]"), engines.requests.getLast());
        assertEquals("upsampled: a fox", get(json(r), "data", 0, "revised_prompt"));
        assertEquals("upsampled: a fox", get(json(r), "data", 1, "revised_prompt"), "on each image");
        var plain = post("/v1/images/generations", "{\"model\": \"flux3-klein\", \"prompt\": \"a fox\", \"size\": \"64x64\", "
                + "\"upsample\": false}");
        assertEquals(200, plain.statusCode(), plain.body());
        assertTrue(engines.requests.getLast().endsWith(", upsample=false]"), engines.requests.getLast());
        assertFalse(((Map<?, ?>) get(json(plain), "data", 0)).containsKey("revised_prompt"), plain.body());
        int asked = engines.requests.size();
        for (String bad : List.of("\"true\"", "1", "0", "[]", "{}", "\"yes\"")) {
            var x = post("/v1/images/generations", "{\"model\": \"flux3-klein\", \"prompt\": \"p\", \"upsample\": " + bad + "}");
            assertEquals(400, x.statusCode(), bad);
            assertEquals("upsample", get(json(x), "error", "param"));
            assertEquals("upsample must be true or false", get(json(x), "error", "message"));
        }
        assertEquals(asked, engines.requests.size(), "none reached the engines");

        var edit = edit(FormPart.field("model", "flux3-klein"), FormPart.field("prompt", "make it night"),
                FormPart.file("image", picture("png", 64, 64)), FormPart.field("upsample", "true"));
        assertEquals(200, edit.statusCode(), edit.body());
        assertTrue(engines.edited.getLast().contains(", upsample=true]|"), engines.edited.getLast());
        assertEquals("upsampled: make it night", get(json(edit), "data", 0, "revised_prompt"));
        var notUpsampled = edit(FormPart.field("model", "flux3-klein"), FormPart.field("prompt", "make it night"),
                FormPart.file("image", picture("png", 64, 64)), FormPart.field("upsample", " false "));
        assertEquals(200, notUpsampled.statusCode(), notUpsampled.body());
        assertTrue(engines.edited.getLast().contains(", upsample=false]|"), engines.edited.getLast());
        assertFalse(((Map<?, ?>) get(json(notUpsampled), "data", 0)).containsKey("revised_prompt"), notUpsampled.body());
        int edits = engines.edited.size();
        for (String bad : List.of("yes", "1", "TRUE", "")) {
            var refused = edit(FormPart.field("model", "flux3-klein"), FormPart.field("prompt", "p"),
                    FormPart.file("image", picture("png", 64, 64)), FormPart.field("upsample", bad));
            assertEquals(400, refused.statusCode(), bad + ": " + refused.body());
            assertEquals("upsample", get(json(refused), "error", "param"));
            assertEquals("upsample must be true or false", get(json(refused), "error", "message"));
        }
        assertEquals(edits, engines.edited.size());
    }

    /** A mask is passed on to a model that takes one, and is a 400 on mask for one that takes none. */
    @Test void aMaskIsTakenWhereTheModelTakesOne() throws Exception {
        var taken = edit(FormPart.field("model", "inpaint"), FormPart.field("prompt", "p"),
                FormPart.file("image", picture("png", 64, 64)), FormPart.file("mask", picture("png", 64, 64)));
        assertEquals(200, taken.statusCode(), taken.body());
        assertTrue(engines.edited.getLast().endsWith("|mask png 64x64"), engines.edited.toString());
        var refused = edit(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "p"),
                FormPart.file("image", picture("png", 64, 64)), FormPart.file("mask", picture("png", 64, 64)));
        assertEquals(400, refused.statusCode(), refused.body());
        assertEquals("mask", get(json(refused), "error", "param"));
        var bad = edit(FormPart.field("model", "inpaint"), FormPart.field("prompt", "p"),
                FormPart.file("image", picture("png", 64, 64)), FormPart.file("mask", "GIF89a".getBytes(StandardCharsets.UTF_8)));
        assertEquals(400, bad.statusCode(), bad.body());
        assertEquals("mask", get(json(bad), "error", "param"), "a mask's own file is checked as an image's");
    }

    /** Each refusal is a 400 on the field at fault, with what to do, before the engines are asked. */
    @Test void anEditIsRefusedOnTheFieldAtFault() throws Exception {
        byte[] png = picture("png", 64, 64);
        FormPart model = FormPart.field("model", "qwen-image-edit"), prompt = FormPart.field("prompt", "p"), image = FormPart.file("image", png);
        record Bad(String why, String param, String says, FormPart... parts) {}
        byte[] webp = "RIFF\u0004\0\0\0WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1);
        byte[] cut = java.util.Arrays.copyOf(png, 40);   // its signature and header, but not its image
        var big = new java.io.ByteArrayOutputStream();   // 4097 x 4097, more than 16 megapixels, in a few KB
        ImageIO.write(new java.awt.image.BufferedImage(4097, 4097, java.awt.image.BufferedImage.TYPE_BYTE_BINARY), "png", big);
        byte[] vast = big.toByteArray();
        engines.edited.clear();
        for (Bad b : List.of(
                new Bad("no image", "image", "image is required", model, prompt),
                new Bad("no prompt", "prompt", "prompt is required", model, image),
                new Bad("a blank prompt", "prompt", "prompt is required", model, FormPart.field("prompt", " "), image),
                new Bad("a prompt too long", "prompt", "prompt can be at most 4000 characters", model,
                        FormPart.field("prompt", "a".repeat(FornaxServer.MAX_IMAGE_PROMPT + 1)), image),
                new Bad("no model, and no default", "model", "model is required", prompt, image),
                new Bad("a GIF", "image", "image must be a PNG or JPEG file", model, prompt,
                        FormPart.file("image", "GIF89a....".getBytes(StandardCharsets.UTF_8))),
                new Bad("a WebP", "image", "image must be a PNG or JPEG file, not WebP", model, prompt, FormPart.file("image", webp)),
                new Bad("a PNG cut short", "image", "image isn't a PNG that can be read", model, prompt, FormPart.file("image", cut)),
                new Bad("too many pixels", "image", "image is 4097x4097; an image to edit can have at most 16 megapixels", model, prompt,
                        FormPart.file("image", vast)),
                new Bad("more images than it takes", "image", "qwen-image-edit takes at most 3 reference images, not 4", model, prompt,
                        image, image, image, image),
                new Bad("a model that edits nothing", "model", "z-image-turbo draws from a prompt alone and edits no image",
                        FormPart.field("model", "z-image-turbo"), prompt, image),
                new Bad("steps not a number", "steps", "steps must be a whole number", model, prompt, image, FormPart.field("steps", "many")),
                new Bad("too many steps", "steps", "steps can be at most 100", model, prompt, image, FormPart.field("steps", "101")),
                new Bad("n too large", "n", "n can be at most 8", model, prompt, image, FormPart.field("n", "9")),
                new Bad("a size off the grid", "size", "size must be from 64 to 4096 a side", model, prompt, image, FormPart.field("size", "500x500")),
                new Bad("cfg_scale not a number", "cfg_scale", "cfg_scale must be 0 or more", model, prompt, image, FormPart.field("cfg_scale", "high")),
                new Bad("a URL reply", "response_format", "response_format must be b64_json", model, prompt, image,
                        FormPart.field("response_format", "url")))) {
            var r = edit(b.parts());
            assertEquals(400, r.statusCode(), b.why() + ": " + r.body());
            assertEquals(b.param(), get(json(r), "error", "param"), b.why());
            assertTrue(((String) get(json(r), "error", "message")).startsWith(b.says()), b.why() + ": " + r.body());
        }
        assertEquals(List.of(), engines.edited, "nothing edited");
        var notMultipart = post("/v1/images/edits", "{\"model\": \"qwen-image-edit\", \"prompt\": \"p\"}");
        assertEquals(400, notMultipart.statusCode());
        assertTrue(get(json(notMultipart), "error", "message").toString().contains("multipart/form-data"), notMultipart.body());
        assertEquals(405, http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/images/edits")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    /**
     * A prompt too long is a 400 on prompt, as /v1/images/generations' is, before any image is read (a GIF here, which
     * reading would refuse) and before any model is looked up (none named, and no default here) or the engines asked.
     */
    @Test void anEditPromptTooLongIsRefusedBeforeItsImagesOrModel() throws Exception {
        engines.edited.clear();
        String tooLong = "a".repeat(FornaxServer.MAX_IMAGE_PROMPT + 1);
        for (var parts : List.of(
                List.of(FormPart.field("prompt", tooLong), FormPart.file("image", "GIF89a....".getBytes(StandardCharsets.UTF_8))),
                List.of(FormPart.file("image", picture("png", 64, 64)), FormPart.file("mask", "GIF89a".getBytes(StandardCharsets.UTF_8)),
                        FormPart.field("model", "no-such-model"), FormPart.field("prompt", tooLong)),
                List.of(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", tooLong)))) {
            var r = edit(parts.toArray(FormPart[]::new));
            assertEquals(400, r.statusCode(), r.body());
            assertEquals("prompt", get(json(r), "error", "param"));
            assertEquals("prompt can be at most 4000 characters", get(json(r), "error", "message"));
        }
        assertEquals(List.of(), engines.edited, "the engines weren't asked");
        var longest = edit(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "\u00e9".repeat(FornaxServer.MAX_IMAGE_PROMPT)),
                FormPart.file("image", picture("png", 64, 64)));
        assertEquals(200, longest.statusCode(), longest.body());
    }

    /**
     * An edit the engines refuse (a model that edits nothing, more images than it takes, a mask) is a 400 at once: it
     * doesn't wait for the edit being run, and no engine is asked to edit it.
     */
    @Test void anEditTheEnginesRefuseDoesntWaitItsTurn() throws Exception {
        engines.editHeld = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        byte[] png = picture("png", 64, 64);
        try {
            var first = pool.submit(() -> edit(FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "p"),
                    FormPart.file("image", png)));
            assertTrue(engines.editStarted.await(10, TimeUnit.SECONDS), "the first edit is running");
            record Refused(String param, FormPart... parts) {}
            for (var refused : List.of(
                    new Refused("image", FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "p"),
                            FormPart.file("image", png), FormPart.file("image", png), FormPart.file("image", png),
                            FormPart.file("image", png)),
                    new Refused("model", FormPart.field("model", "z-image-turbo"), FormPart.field("prompt", "p"),
                            FormPart.file("image", png)),
                    new Refused("mask", FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "p"),
                            FormPart.file("image", png), FormPart.file("mask", png)))) {
                // held until the first is let go: one that waited its turn would time out here
                var r = pool.submit(() -> edit(refused.parts())).get(10, TimeUnit.SECONDS);
                assertEquals(400, r.statusCode(), r.body());
                assertEquals(refused.param(), get(json(r), "error", "param"), r.body());
            }
            engines.editHeld.countDown();
            assertEquals(200, first.get(10, TimeUnit.SECONDS).statusCode());
            assertEquals(1, engines.edited.size(), "only the first was edited");
        } finally { engines.editHeld.countDown(); pool.shutdownNow(); }
    }

    /**
     * An image over the byte limit (OpenAI's 50 MB) is a 400 on image, on a server whose body limit lets it in; on this
     * test's, the body limit's 413 comes first.
     */
    @Test void anImageOverTheByteLimitIsA400() throws Exception {
        byte[] huge = java.util.Arrays.copyOf(picture("png", 64, 64), FornaxServer.MAX_EDIT_IMAGE_BYTES + 1);
        try (var roomy = FornaxServer.builder().port(0).engines(engines).log(s -> {}).maxBodyBytes(64L << 20).build().start()) {
            var r = http.send(multipartRequest("http://127.0.0.1:" + roomy.port() + "/v1/images/edits", List.of(
                    FormPart.field("model", "qwen-image-edit"), FormPart.field("prompt", "p"), FormPart.file("image", huge))),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, r.statusCode(), r.body());
            assertEquals("image", get(json(r), "error", "param"));
            assertEquals("image is " + huge.length + " bytes; an image to edit can be at most 50 MB", get(json(r), "error", "message"));
        }
        tooLarge(() -> edit(FormPart.field("prompt", "p"), FormPart.file("image", java.util.Arrays.copyOf(huge, 2 << 20))));
    }

    /**
     * Each edit limit takes a request exactly at it: as many images as the model takes (3, 4, 10), a file of exactly
     * MAX_EDIT_IMAGE_BYTES, and one of exactly MAX_EDIT_IMAGE_PIXELS (4096 x 4096); a column more is refused.
     */
    @Test void anEditExactlyAtEachLimitIsTaken() throws Exception {
        byte[] png = picture("png", 64, 64);
        for (var most : List.of(java.util.Map.entry("qwen-image-edit", 3), java.util.Map.entry("flux2-klein", 4), java.util.Map.entry("flux3-klein", 10))) {
            List<FormPart> parts = new ArrayList<>(List.of(FormPart.field("model", most.getKey()), FormPart.field("prompt", "p")));
            for (int i = 0; i < most.getValue(); i++) parts.add(FormPart.file("image", png));
            var r = edit(parts.toArray(FormPart[]::new));
            assertEquals(200, r.statusCode(), most.getKey() + ": " + r.body());
        }
        byte[] largest = java.util.Arrays.copyOf(png, FornaxServer.MAX_EDIT_IMAGE_BYTES);   // its header, then zeros
        assertEquals(64, ImageFile.of("image", new Multipart.Part("image", "a.png", largest)).width());
        for (int width : List.of(4096, 4097)) {
            var out = new java.io.ByteArrayOutputStream();
            ImageIO.write(new java.awt.image.BufferedImage(width, 4096, java.awt.image.BufferedImage.TYPE_BYTE_BINARY), "png", out);
            var part = new Multipart.Part("image", "a.png", out.toByteArray());
            if (width == 4096) assertEquals(FornaxServer.MAX_EDIT_IMAGE_PIXELS, (long) ImageFile.of("image", part).width() * 4096);
            else assertEquals("image", assertThrows(ApiError.class, () -> ImageFile.of("image", part)).param);
        }
    }

    /**
     * The speech a request gets is the WAV the engine's audio made, byte for byte, as when the server wrote that audio
     * itself (Audio.wav()): the speaker gives it as the samples that WAV holds (TtsProvider: Wav.speech), and the route
     * writes them back exactly (Wav.stereo16). Full scale, past it, and every step between.
     */
    @Test void theSpeechSentIsTheWavTheEnginesAudioMakes() throws Exception {
        var random = new java.util.Random(7);
        float[] samples = new float[24000];
        for (int i = 0; i < samples.length; i++) samples[i] = (float) (random.nextGaussian() * 0.4);
        samples[0] = 1;
        samples[1] = -1;
        samples[2] = 1.5f;
        samples[3] = -0.99999f;
        Audio made = Audio.ofMono(samples, 24000);
        engines.speech = org.fornax4j.api.internal.Wav.speech(made.wav());
        var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/audio/speech"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"input\": \"Hello\"}")).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode());
        assertArrayEquals(made.wav(), r.body());
    }

    @Test void speech() throws Exception {
        var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/audio/speech"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"model\": \"kokoro\", \"input\": \"Hello\", \"voice\": \"alloy\", \"speed\": 1.5}")).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode());
        assertEquals("audio/wav", r.headers().firstValue("Content-Type").orElseThrow());
        Audio a = Audio.readWav(r.body());
        assertEquals(24000, a.sampleRate());
        assertEquals("Hello|alloy|1.5", engines.requests.get(0));
        assertEquals(400, post("/v1/audio/speech", "{\"input\": \"Hello\", \"response_format\": \"mp3\"}").statusCode());
        assertEquals(400, post("/v1/audio/speech", "{\"input\": \"\"}").statusCode());
        var tooLong = post("/v1/audio/speech", "{\"input\": \"" + "a".repeat(FornaxServer.MAX_SPEECH_INPUT + 1) + "\"}");
        assertEquals(400, tooLong.statusCode());
        assertEquals("input", get(json(tooLong), "error", "param"));
        assertEquals(200, post("/v1/audio/speech", "{\"input\": \"" + "\u00e9".repeat(FornaxServer.MAX_SPEECH_INPUT) + "\"}").statusCode());
        for (String[] bad : new String[][] {{"\"speed\": 0", "speed"}, {"\"speed\": 1e-50", "speed"}, {"\"speed\": 4.5", "speed"},
                {"\"speed\": \"fast\"", "speed"},
                {"\"voice\": \"@clip.wav\"", "voice"}}) {
            var x = post("/v1/audio/speech", "{\"input\": \"Hi\", " + bad[0] + "}");
            assertEquals(400, x.statusCode(), bad[0]);
            assertEquals(bad[1], get(json(x), "error", "param"), bad[0]);
        }
        assertEquals("input", get(json(post("/v1/audio/speech", "{\"input\": 7}")), "error", "param"));
        assertEquals(200, post("/v1/audio/speech", "{\"input\": \"Hi\", \"speed\": 0.25}").statusCode());
    }

    @Test void speechAtARate() throws Exception {
        float[] tone = new float[2401];
        for (int i = 0; i < tone.length; i++) tone[i] = (float) (0.5 * Math.sin(2 * Math.PI * 440 * i / 24000.0));
        engines.speech = org.fornax4j.api.internal.Wav.speech(org.fornax4j.api.internal.Wav.write(24000, tone));
        var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/audio/speech"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"input\": \"Hello\", \"sample_rate\": 16000}")).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode());
        var heard = org.fornax4j.api.internal.Wav.speech(r.body());
        assertEquals(16000, heard.sampleRate());
        // the samples an in-process Speaker gives at that rate: the same resampling, on the same 16-bit grid
        assertArrayEquals(org.fornax4j.api.internal.Resampling.speech(engines.speech, 16000).samples(), heard.samples());
        assertEquals(1601, heard.samples().length, "2401 samples at 24 kHz, the last one kept");
        // a whole number, as the server's other whole numbers are (16000.0 too), checked before the model loads
        engines.requests.clear();
        for (String bad : List.of("0", "-16000", "7999", "48001", "4294983296", "16000.5", "16000.0", "1e309", "true", "\"16000\"")) {
            var x = post("/v1/audio/speech", "{\"input\": \"Hi\", \"sample_rate\": " + bad + "}");
            assertEquals(400, x.statusCode(), bad);
            assertEquals("sample_rate", get(json(x), "error", "param"), bad);
        }
        assertEquals(List.of(), engines.requests, "refused before the model is asked");
        assertEquals("sample_rate must be from 8000 to 48000",
                get(json(post("/v1/audio/speech", "{\"input\": \"Hi\", \"sample_rate\": 7999}")), "error", "message"),
                "as Speaker.speak words it");
        assertEquals(200, post("/v1/audio/speech", "{\"input\": \"Hi\", \"sample_rate\": 8000}").statusCode());
        assertEquals(200, post("/v1/audio/speech", "{\"input\": \"Hi\", \"sample_rate\": 48000}").statusCode());
    }

    @Test void transcriptions() throws Exception {
        java.io.File wav = java.io.File.createTempFile("fornax-server", ".wav");
        try {
            Audio.ofMono(new float[1600], 16000).writeWav(wav);
            byte[] audio = java.nio.file.Files.readAllBytes(wav.toPath());
            for (String format : List.of("json", "text", "verbose_json", "srt")) {
                var r = multipart(Map.of("model", "whisper-base.en", "language", "en", "response_format", format), audio);
                assertEquals(200, r.statusCode(), r.body());
                switch (format) {
                    case "json" -> assertEquals("Hello there.", get(json(r), "text"));
                    case "text" -> assertEquals("Hello there.\n", r.body());
                    case "verbose_json" -> {
                        assertEquals("english", get(json(r), "language"));
                        assertEquals("Hello", get(json(r), "words", 0, "word"));
                        assertEquals(0.4, get(json(r), "words", 1, "start"));
                        assertEquals((double) 0.9f, get(json(r), "words", 0, "probability"), "whisper's, as a double");
                    }
                    default -> assertTrue(r.body().contains("00:00:00,000 --> 00:00:00,800"), r.body());
                }
            }
            assertEquals("16000|en|null", engines.requests.get(0));
            assertEquals(400, multipart(Map.of("model", "m"), "not a wav".getBytes(StandardCharsets.UTF_8)).statusCode());
            assertEquals(400, post("/v1/audio/transcriptions", "{}").statusCode(), "not multipart");
            String boundary = "b0";
            var noFile = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/audio/transcriptions"))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofString("--b0\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nm\r\n--b0--\r\n")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, noFile.statusCode(), noFile.body());
            assertEquals("file", get(json(noFile), "error", "param"));
        } finally {
            assertTrue(wav.delete());
        }
    }

    /**
     * Transcription's own fields as the shared form gives them: language stripped, prompt as sent, either blank as none,
     * response_format stripped, a blank model the default; a rate no recording has is a 400 on file before whisper runs.
     */
    @Test void transcriptionsTakeTheirOwnFieldsAsBefore() throws Exception {
        byte[] audio = Audio.ofMono(new float[1600], 16000).wav();
        var r = multipart(Map.of("model", " ", "language", " en ", "prompt", " Kiln, kilns. ", "response_format", " text "), audio);
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("Hello there.\n", r.body());
        assertEquals(200, multipart(Map.of("model", "whisper-base.en", "language", " ", "prompt", "  "), audio).statusCode());
        assertEquals(List.of("16000|en| Kiln, kilns. ", "16000|null|null"), engines.requests);
        assertEquals(List.of("whisper-base.en", "whisper-base.en"), engines.models);
        var slow = multipart(Map.of("model", "whisper-base.en"), Audio.ofMono(new float[400], 4000).wav());
        assertEquals(400, slow.statusCode(), slow.body());
        assertEquals("file", get(json(slow), "error", "param"));
        var format = multipart(Map.of("model", "whisper-base.en", "response_format", "wav"), audio);
        assertEquals("response_format", get(json(format), "error", "param"));
        assertEquals(2, engines.requests.size(), "whisper ran for neither");
    }

    /** A language whisper doesn't know is the request's fault (a 400), as fornax-api's in-process transcriber has it. */
    @Test void aLanguageWhisperDoesntKnowIsABadRequest() throws Exception {
        var r = transcribeFailing(new IllegalArgumentException("unknown language: xx"));
        assertEquals(400, r.statusCode(), r.body());
        assertEquals("unknown language: xx", get(json(r), "error", "message"));
        assertEquals("language", get(json(r), "error", "param"));
    }

    /** Audio too long to resample to whisper's 16 kHz is the file's fault, not the language's. */
    @Test void audioTooLongToResampleIsTheFilesFault() throws Exception {
        var r = transcribeFailing(new IllegalArgumentException("1500000000 samples at 8000 Hz are too many at 16000 Hz"));
        assertEquals(400, r.statusCode(), r.body());
        assertEquals("file", get(json(r), "error", "param"));
    }

    /** What whisper refuses that the server, not the request, asked for is the server's fault: a 500. */
    @Test void anotherRefusalFromWhisperIsTheServers() throws Exception {
        var r = transcribeFailing(new IllegalArgumentException("temperature must be a number, and its increment 0 or at least 0.001"));
        assertEquals(500, r.statusCode(), r.body());
    }

    private HttpResponse<String> transcribeFailing(RuntimeException failure) throws Exception {
        java.io.File wav = java.io.File.createTempFile("fornax-server", ".wav");
        try {
            Audio.ofMono(new float[1600], 16000).writeWav(wav);
            engines.transcribeFailure = failure;
            return multipart(Map.of("model", "whisper-base.en", "language", "xx"), java.nio.file.Files.readAllBytes(wav.toPath()));
        } finally {
            assertTrue(wav.delete());
        }
    }

    /** Decoded, a WAV is several times its size: requests to transcribe wait with their bytes, and one is decoded at a time. */
    @Test void transcriptionsAreDecodedOneAtATime() throws Exception {
        java.io.File wav = java.io.File.createTempFile("fornax-server", ".wav");
        try {
            Audio.ofMono(new float[1600], 16000).writeWav(wav);
            byte[] audio = java.nio.file.Files.readAllBytes(wav.toPath());
            engines.transcribeMillis = 150;
            var pool = java.util.concurrent.Executors.newFixedThreadPool(3);
            try {
                List<java.util.concurrent.Future<HttpResponse<String>>> all = new ArrayList<>();
                for (int i = 0; i < 3; i++) all.add(pool.submit(() -> multipart(Map.of("model", "whisper-base.en"), audio)));
                for (var f : all) assertEquals(200, f.get(10, TimeUnit.SECONDS).statusCode());
            } finally { pool.shutdownNow(); }
            assertEquals(1, engines.mostTranscribing.get());
        } finally {
            assertTrue(wav.delete());
        }
    }

    /**
     * {@code stream} {@code true}: server-sent events, the seconds heard as progress comments that OpenAI's clients
     * skip, then one transcript.text.done event with the fields of the response_format asked for (json's text alone,
     * verbose_json's language, duration, segments and words; no segments or words from a model that gives text alone),
     * then [DONE]. {@code false} answers as before.
     */
    @Test void transcriptionsStreamed() throws Exception {
        byte[] audio = Audio.ofMono(new float[32000], 16000).wav();
        var r = multipart(Map.of("model", "whisper-base.en", "stream", "true"), audio);
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
        assertTrue(r.body().contains(": fornax progress {\"progress\":1.0,\"total\":2.0,\"message\":\"half of it\"}\n\n"), r.body());
        assertTrue(r.body().indexOf("all of it") < r.body().indexOf("data: "), "progress before the transcript: " + r.body());
        List<Object> events = events(r.body());
        assertEquals(List.of(Map.of("type", "transcript.text.done", "text", "Hello there.")), events);

        var verbose = multipart(Map.of("model", "whisper-base.en", "stream", " true ", "response_format", "verbose_json"), audio);
        Object done = events(verbose.body()).getFirst();
        assertEquals("transcript.text.done", get(done, "type"));
        assertEquals("transcribe", get(done, "task"));
        assertEquals("english", get(done, "language"));
        assertEquals(2.0, get(done, "duration"));
        assertEquals("Hello there.", get(done, "text"));
        assertEquals(" Hello there.", get(done, "segments", 0, "text"));
        assertEquals("there.", get(done, "words", 1, "word"));
        assertEquals((double) 0.9f, get(done, "words", 0, "probability"));

        var textOnly = multipart(Map.of("model", "qwen3-asr-0.6b", "stream", "true", "response_format", "verbose_json"), audio);
        Object heard = events(textOnly.body()).getFirst();
        assertEquals("Hello there.", get(heard, "text"));
        assertFalse(((Map<?, ?>) heard).containsKey("segments") || ((Map<?, ?>) heard).containsKey("words"), heard.toString());

        var plain = multipart(Map.of("model", "whisper-base.en", "stream", "false"), audio);
        assertEquals("application/json", plain.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("Hello there.", get(json(plain), "text"));
    }

    /**
     * A streamed transcription refused before it streams keeps its status: a stream that isn't true or false is a 400
     * on stream; text, srt and vtt, which a stream's JSON event can't carry, a 400 on response_format; a file that isn't
     * a WAV, and a language whisper refuses before it hears anything, theirs. Nothing is transcribed for any of them.
     */
    @Test void aStreamedTranscriptionRefusedBeforeItStreamsKeepsItsStatus() throws Exception {
        byte[] audio = Audio.ofMono(new float[1600], 16000).wav();
        var maybe = multipart(Map.of("model", "whisper-base.en", "stream", "maybe"), audio);
        assertEquals(400, maybe.statusCode(), maybe.body());
        assertEquals("stream", get(json(maybe), "error", "param"));
        for (String format : List.of("text", "srt", "vtt")) {
            var r = multipart(Map.of("model", "whisper-base.en", "stream", "true", "response_format", format), audio);
            assertEquals(400, r.statusCode(), format + ": " + r.body());
            assertEquals("response_format", get(json(r), "error", "param"));
            assertEquals("response_format must be json or verbose_json with stream true: the stream's last event carries "
                    + "the transcript as JSON", get(json(r), "error", "message"));
        }
        var notAWav = multipart(Map.of("model", "whisper-base.en", "stream", "true"), "not a wav".getBytes(StandardCharsets.UTF_8));
        assertEquals(400, notAWav.statusCode(), notAWav.body());
        assertEquals("file", get(json(notAWav), "error", "param"));
        engines.transcribeFailure = new IllegalArgumentException("unknown language: xx");
        var language = multipart(Map.of("model", "whisper-base.en", "stream", "true", "language", "xx"), audio);
        assertEquals(400, language.statusCode(), language.body());
        assertEquals("language", get(json(language), "error", "param"));
        assertEquals(List.of(), engines.requests, "nothing transcribed");
    }

    /** A streamed transcription that fails once its progress has gone out ends in an error event, and no [DONE]. */
    @Test void aStreamedTranscriptionThatFailsPartWayEndsInAnErrorEvent() throws Exception {
        engines.heardFailure = new org.fornax4j.ModelFailedException("a computation failed in /home/someone/models/w.bin");
        var r = multipart(Map.of("model", "whisper-base.en", "stream", "true"), Audio.ofMono(new float[1600], 16000).wav());
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains(": fornax progress "), r.body());
        assertFalse(r.body().contains("[DONE]") || r.body().contains("w.bin"), r.body());
        String[] blocks = r.body().strip().split("\n\n");
        Object last = org.fornax4j.Json.parse(blocks[blocks.length - 1].substring(6));
        assertEquals("model_failed", get(last, "error", "code"), r.body());
        engines.heardFailure = null;
        assertEquals(1, events(multipart(Map.of("model", "whisper-base.en", "stream", "true"),
                Audio.ofMono(new float[1600], 16000).wav()).body()).size(), "the next one runs: its turn was given back");
    }

    /** A client that hangs up on a streamed transcription stops it: the engines are told to stop. */
    @Test void aClientThatHangsUpOnAStreamedTranscriptionStopsIt() throws Exception {
        Sse.keepAliveMillis = 50;
        engines.heardHeld = new CountDownLatch(1);
        try {
            byte[] body = multipart("gone", List.of(FormPart.field("model", "whisper-base.en"), FormPart.field("stream", "true"),
                    FormPart.file("file", Audio.ofMono(new float[1600], 16000).wav())));
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                OutputStream out = s.getOutputStream();
                out.write(("POST /v1/audio/transcriptions HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                        + "\r\nContent-Type: multipart/form-data; boundary=gone\r\nContent-Length: " + body.length
                        + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
                assertTrue(s.getInputStream().read(new byte[200]) > 0, "the stream started");
            }   // and the client hangs up after the first progress
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!engines.transcribeStopped && System.nanoTime() < until) Thread.sleep(10);
            assertTrue(engines.transcribeStopped, "the server stopped the transcription");
        } finally {
            engines.heardHeld = null;
            Sse.keepAliveMillis = 3_000;
        }
    }

    /**
     * A streamed transcription whose client hangs up while it waits its turn behind another isn't decoded or run once
     * its turn comes, and gives the turn back: the next one runs.
     */
    @Test void aStreamedTranscriptionWhoseClientHasGoneIsntRunInItsTurn() throws Exception {
        Sse.keepAliveMillis = 50;
        engines.heardHeld = new CountDownLatch(1);
        byte[] audio = Audio.ofMono(new float[1600], 16000).wav();
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var first = pool.submit(() -> multipart(Map.of("model", "whisper-base.en"), audio));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (engines.transcribing.get() == 0 && System.nanoTime() < until) Thread.sleep(5);
            assertEquals(1, engines.transcribing.get(), "the first transcription is running");
            byte[] body = multipart("gone", List.of(FormPart.field("model", "whisper-base.en"), FormPart.field("stream", "true"),
                    FormPart.file("file", audio)));
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
                OutputStream out = s.getOutputStream();
                out.write(("POST /v1/audio/transcriptions HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                        + "\r\nContent-Type: multipart/form-data; boundary=gone\r\nContent-Length: " + body.length
                        + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
                assertTrue(s.getInputStream().read(new byte[200]) > 0, "the stream started: a keep-alive as it waits");
            }   // and the client hangs up while it waits its turn
            Thread.sleep(500);   // ten keep-alives: the server has found it gone
            engines.heardHeld.countDown();
            assertEquals(200, first.get(10, TimeUnit.SECONDS).statusCode());
            Thread.sleep(300);
            assertEquals(1, engines.requests.size(), "only the first was transcribed: " + engines.requests);
            assertFalse(engines.transcribeStopped, "the gone one wasn't started to be stopped");
            assertEquals(200, multipart(Map.of("model", "whisper-base.en"), audio).statusCode(), "its turn was given back");
        } finally {
            engines.heardHeld.countDown();
            engines.heardHeld = null;
            pool.shutdownNow();
            Sse.keepAliveMillis = 3_000;
        }
    }

    /** A small request that would make the server allocate or compute without bound is a 400 before any engine runs. */
    @Test void oneRequestCantExhaustTheServer() throws Exception {
        // 2049 one-letter inputs: within the body limit, but a 64 MB body of them would be 16M vectors
        String many = "[" + String.join(",", java.util.Collections.nCopies(FornaxServer.MAX_EMBEDDING_INPUTS + 1, "\"a\"")) + "]";
        var embeddings = post("/v1/embeddings", "{\"input\": " + many + "}");
        assertEquals(400, embeddings.statusCode(), embeddings.body());
        assertEquals("input", get(json(embeddings), "error", "param"));

        // a WAV header's sample rate: 1 Hz upsampled to 16 kHz overflows, and 1000000001 Hz makes a 128 GB filter
        java.io.File wav = java.io.File.createTempFile("fornax-server", ".wav");
        try {
            for (int rate : new int[]{1, 4000, 1_000_000_001}) {
                Audio.ofMono(new float[1600], rate).writeWav(wav);
                var r = multipart(Map.of("model", "whisper-base.en"), java.nio.file.Files.readAllBytes(wav.toPath()));
                assertEquals(400, r.statusCode(), rate + " Hz: " + r.body());
                assertEquals("file", get(json(r), "error", "param"));
            }
        } finally {
            assertTrue(wav.delete());
        }
        assertTrue(engines.requests.isEmpty(), "no engine ran: " + engines.requests);

        // steps, and an image's pixels: a request is one job, not days of the GPU
        for (String bad : List.of("{\"model\": \"m\", \"prompt\": \"p\", \"steps\": 101}",
                "{\"model\": \"m\", \"prompt\": \"p\", \"size\": \"4096x4096\"}"))
            assertEquals(400, post("/v1/images/generations", bad).statusCode(), bad);
        assertEquals(200, post("/v1/images/generations", "{\"model\": \"m\", \"prompt\": \"p\", \"size\": \"4096x1024\", \"steps\": 100}").statusCode());

        // JSON nested beyond any request's needs is refused before it is parsed (the parser, and the engine's, recurse)
        var deep = post("/v1/chat/completions", "[".repeat(100_000) + "]".repeat(100_000));
        assertEquals(400, deep.statusCode(), deep.body());
        String nested = "{\"a\": ".repeat(Json.MAX_DEPTH - 1) + "1" + "}".repeat(Json.MAX_DEPTH - 1);
        assertEquals(400, post("/v1/chat/completions", nested).statusCode(), "deep, but only 400 for having no messages");
        assertTrue(get(json(post("/v1/chat/completions", nested)), "error", "message").toString().contains("messages"));
        assertTrue(get(json(deep), "error", "message").toString().contains("nested more than 128 levels deep"), deep.body());
        assertTrue(get(json(post("/v1/chat/completions", "{\"s\": \"" + "[".repeat(1000) + "\"}")), "error", "message").toString()
                .contains("messages"), "brackets in a string aren't nesting");
    }

    HttpResponse<String> multipart(Map<String, String> fields, byte[] file) throws Exception {
        return multipart("/v1/audio/transcriptions", fields, file);
    }

    /** A multipart audio request to a route, as OpenAI's clients send one: the fields, then the file. */
    HttpResponse<String> multipart(String path, Map<String, String> fields, byte[] file) throws Exception {
        return http.send(multipartRequest("http://127.0.0.1:" + server.port() + path, fields, file), HttpResponse.BodyHandlers.ofString());
    }

    // ---- /v1/audio/stems ----

    /** A WAV of a stereo ramp, each side its own, at this rate: stems the stub scales are told apart by their samples. */
    static byte[] song(int rate, int frames) {
        float[] l = new float[frames], r = new float[frames];
        for (int i = 0; i < frames; i++) { l[i] = 0.5f * i / frames; r[i] = -0.25f * i / frames; }
        return new Audio(l, r, rate).wav();
    }

    HttpResponse<String> stems(Map<String, String> fields, byte[] file) throws Exception {
        return multipart("/v1/audio/stems", fields, file);
    }

    /**
     * The shape a client is built against, field for field and in order: the model as asked, the file's rate, 2
     * channels, and each stem by the model's name for it, in the model's order, as a base64 WAV of the file's rate and
     * length; nothing else at the top. response_format wav is the default and may be named.
     */
    @Test void stems() throws Exception {
        byte[] song = song(44100, 4410);
        Audio in = Audio.readWav(song);
        for (var fields : List.of(Map.of("model", "htdemucs"), Map.of("model", "htdemucs", "response_format", "wav"))) {
            var r = stems(fields, song);
            assertEquals(200, r.statusCode(), r.body());
            assertEquals("application/json", r.headers().firstValue("Content-Type").orElseThrow());
            Object j = json(r);
            assertEquals(List.of("model", "sample_rate", "channels", "stems"), List.copyOf(((Map<?, ?>) j).keySet()));
            assertEquals("htdemucs", get(j, "model"));
            assertEquals(44100L, get(j, "sample_rate"));
            assertEquals(2L, get(j, "channels"));
            Map<?, ?> stems = (Map<?, ?>) get(j, "stems");
            assertEquals(List.of("drums", "bass", "other", "vocals"), List.copyOf(stems.keySet()), "the model's own order");
            for (int s = 0; s < 4; s++) {
                Audio stem = Audio.readWav(java.util.Base64.getDecoder().decode((String) stems.get(List.of("drums", "bass", "other", "vocals").get(s))));
                assertEquals(44100, stem.sampleRate());
                assertEquals(in.left().length, stem.left().length, "the file's length");
                float k = (s + 1) / 4f;
                for (int i = 0; i < in.left().length; i += 97) {
                    assertEquals(in.left()[i] * k, stem.left()[i], 1e-4, "left " + i);
                    assertEquals(in.right()[i] * k, stem.right()[i], 1e-4, "right " + i);
                }
            }
        }
        assertEquals(List.of("htdemucs|44100|4410", "htdemucs|44100|4410"), engines.separated);
    }

    /** A six-stem model's stems in its order; a file at another rate comes back at that rate, as the stems are. */
    @Test void stemsKeepTheModelsOrderAndTheFilesRate() throws Exception {
        engines.stemNames = List.of("drums", "bass", "other", "vocals", "guitar", "piano");
        var r = stems(Map.of("model", "htdemucs_6s"), song(22050, 2205));
        assertEquals(200, r.statusCode(), r.body());
        assertEquals(List.of("drums", "bass", "other", "vocals", "guitar", "piano"), List.copyOf(((Map<?, ?>) get(json(r), "stems")).keySet()));
        assertEquals(22050L, get(json(r), "sample_rate"));
        assertEquals(22050, Audio.readWav(java.util.Base64.getDecoder().decode((String) get(json(r), "stems", "piano"))).sampleRate());
    }

    /** Each malformed field is a 400 naming it, before any engine runs; a model of another kind a 400, one naming nothing a 404. */
    @Test void stemsRefuseEachBadFieldByName() throws Exception {
        byte[] song = song(44100, 441);
        for (String format : List.of("flac", "mp3", "WAV", "json", "")) {
            var r = stems(Map.of("model", "htdemucs", "response_format", format), song);
            assertEquals(400, r.statusCode(), format);
            assertEquals("response_format", get(json(r), "error", "param"), format);
            assertTrue(get(json(r), "error", "message").toString().contains("must be wav"), r.body());
        }
        assertEquals("model", get(json(stems(Map.of(), song)), "error", "param"), "no model, and no default");
        assertEquals("model", get(json(stems(Map.of("model", "  "), song)), "error", "param"));
        for (byte[] bad : List.of("not a wav".getBytes(StandardCharsets.UTF_8), song(4000, 441), song(44100, 0))) {
            var r = stems(Map.of("model", "htdemucs"), bad);
            assertEquals(400, r.statusCode(), r.body());
            assertEquals("file", get(json(r), "error", "param"), r.body());
        }
        var notMultipart = post("/v1/audio/stems", "{\"model\": \"htdemucs\"}");
        assertEquals(400, notMultipart.statusCode());
        assertTrue(get(json(notMultipart), "error", "message").toString().contains("multipart/form-data"), notMultipart.body());
        var noFile = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/audio/stems"))
                .header("Content-Type", "multipart/form-data; boundary=b0")
                .POST(HttpRequest.BodyPublishers.ofString("--b0\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nm\r\n--b0--\r\n")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(400, noFile.statusCode(), noFile.body());
        assertEquals("file", get(json(noFile), "error", "param"));
        var noBoundary = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/audio/stems"))
                .header("Content-Type", "multipart/form-data").POST(HttpRequest.BodyPublishers.ofString("x")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(400, noBoundary.statusCode(), noBoundary.body());
        assertEquals(List.of(), engines.separated, "no engine was asked");

        var chat = stems(Map.of("model", "qwen3-4b"), song);
        assertEquals(400, chat.statusCode(), "a chat model");
        assertEquals("model", get(json(chat), "error", "param"));
        var missing = stems(Map.of("model", "missing"), song);
        assertEquals(404, missing.statusCode());
        assertEquals("model_not_found", get(json(missing), "error", "code"));
    }

    /**
     * A song longer than MAX_STEMS_SECONDS is a 400 on file that names the limit, before any engine runs, however few
     * bytes it is (here 8 kHz mono, within this server's body limit).
     */
    @Test void stemsHaveADurationBound() throws Exception {
        int rate = 8000, frames = (FornaxServer.MAX_STEMS_SECONDS + 1) * rate;
        byte[] wav = Audio.ofMono(new float[frames], rate).wav();
        try (var roomy = FornaxServer.builder().port(0).engines(engines).log(s -> {}).maxBodyBytes(64L << 20).build().start()) {
            var r = http.send(multipartRequest("http://127.0.0.1:" + roomy.port() + "/v1/audio/stems", Map.of("model", "htdemucs"), wav),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, r.statusCode(), r.body());
            assertEquals("file", get(json(r), "error", "param"));
            assertTrue(get(json(r), "error", "message").toString().contains("at most 15 minutes"), r.body());
        }
        assertEquals(15 * 60, FornaxServer.MAX_STEMS_SECONDS);
        assertEquals(List.of(), engines.separated, "no engine was asked");
    }

    /**
     * Above 48 kHz a song is bounded by its frames, as its stems are made at its rate: an 8-bit mono WAV at 384 kHz
     * fills 64 MB with 64M frames in under 3 minutes, more stems than 15 minutes at 48 kHz make. That many frames is
     * allowed, one more is a 400 on file naming the limit; 15 minutes at 48 kHz or below passes both bounds.
     */
    @Test void stemsHaveAFrameBoundAbove48kHz() {
        assertEquals(15 * 60 * 48_000L, FornaxServer.MAX_STEMS_FRAMES);
        FornaxServer.checkSong(FornaxServer.MAX_STEMS_FRAMES, 48_000);
        FornaxServer.checkSong(15 * 60 * 44_100L, 44_100);
        FornaxServer.checkSong(15 * 60 * 8_000L, 8_000);
        FornaxServer.checkSong(FornaxServer.MAX_STEMS_FRAMES, 384_000);
        for (long frames : List.of(FornaxServer.MAX_STEMS_FRAMES + 1, 64L << 20)) {
            var e = assertThrows(ApiError.class, () -> FornaxServer.checkSong(frames, 384_000));
            assertEquals(400, e.status);
            assertEquals("file", e.param);
            assertTrue(e.getMessage().contains("at most " + FornaxServer.MAX_STEMS_FRAMES + " (15 minutes at 48 kHz)"), e.getMessage());
        }
        assertEquals("file", assertThrows(ApiError.class, () -> FornaxServer.checkSong(15 * 60 * 8_000L + 1, 8_000)).param, "the duration bound");
        assertEquals("file", assertThrows(ApiError.class, () -> FornaxServer.checkSong(0, 44_100)).param, "no samples");
    }

    /** A song larger than the body limit is a 413 (this server's is 1 MB); a method other than POST a 405 saying POST. */
    @Test void stemsTakeAtMostTheBodyLimitAndOnlyPost() throws Exception {
        byte[] big = song(44100, 300_000);   // 1.2 MB
        HttpResponse<String> r = tooLarge(() -> stems(Map.of("model", "htdemucs"), big));
        assertEquals("request_too_large", get(json(r), "error", "code"));
        assertEquals(List.of(), engines.separated);
        var get = getPath("/v1/audio/stems");
        assertEquals(405, get.statusCode());
        assertEquals("POST", get.headers().firstValue("Allow").orElseThrow());
        assertEquals("method_not_allowed", get(json(get), "error", "code"));
    }

    /** The pool refusing the model's load for want of memory is the 409 every route gives, without the pool's key. */
    @Test void aStemsModelThatDoesntFitIsA409() throws Exception {
        org.fornax4j.NoRoomException refused;
        try (var pool = new org.fornax4j.ModelPool(100, null, 0, 50)) {
            pool.acquire("CHAT:qwen3-4b", 60, () -> () -> {}).close();
            refused = assertThrows(org.fornax4j.NoRoomException.class, () -> pool.hold(
                    "STEMS:/models/htdemucs.gguf", 50, org.fornax4j.ModelPool.Admission.EXISTING));
        }
        engines.separateFailure = refused;
        var r = stems(Map.of("model", "/models/htdemucs.gguf"), song(44100, 441));
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertEquals("model", get(json(r), "error", "param"));
        assertEquals("false", r.headers().firstValue("x-should-retry").orElseThrow());
        assertFalse(r.body().contains("STEMS:"), r.body());
    }

    /** Stems are separated one song at a time: a song's stems are large, so the others wait with their bytes. */
    @Test void songsAreSeparatedOneAtATime() throws Exception {
        engines.separateMillis = 150;
        byte[] song = song(44100, 441);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(3);
        try {
            List<java.util.concurrent.Future<HttpResponse<String>>> all = new ArrayList<>();
            for (int i = 0; i < 3; i++) all.add(pool.submit(() -> stems(Map.of("model", "htdemucs"), song)));
            for (var f : all) assertEquals(200, f.get(10, TimeUnit.SECONDS).statusCode());
        } finally { pool.shutdownNow(); }
        assertEquals(1, engines.mostSeparating.get());
    }

    // ---- /v1/audio/songs ----

    /**
     * The shape a client is built against, field for field and in order: the model as asked, wav, the song's rate,
     * channels and seconds, the seed used, and the song as a base64 WAV; nothing else at the top. response_format wav
     * is the default and may be named; each optional field reaches the engine as asked.
     */
    @Test void songs() throws Exception {
        for (String extra : List.of("", ", \"response_format\": \"wav\"")) {
            var r = post("/v1/audio/songs", "{\"model\": \"ace-step\", \"prompt\": \"folk, warm voice\", \"lyrics\": \"[Verse] la\","
                    + " \"duration\": 2, \"seed\": 42, \"steps\": 12" + extra + "}");
            assertEquals(200, r.statusCode(), r.body());
            assertEquals("application/json", r.headers().firstValue("Content-Type").orElseThrow());
            Object j = json(r);
            assertEquals(List.of("model", "response_format", "sample_rate", "channels", "duration", "seed", "audio"),
                    List.copyOf(((Map<?, ?>) j).keySet()));
            assertEquals("ace-step", get(j, "model"));
            assertEquals("wav", get(j, "response_format"));
            assertEquals(48000L, get(j, "sample_rate"));
            assertEquals(2L, get(j, "channels"));
            assertEquals(2.0, ((Number) get(j, "duration")).doubleValue(), 1e-9);
            assertEquals(42L, get(j, "seed"));
            Audio song = Audio.readWav(java.util.Base64.getDecoder().decode((String) get(j, "audio")));
            assertEquals(48000, song.sampleRate());
            assertEquals(96000, song.left().length);
            assertEquals(0.5f, song.left()[48000], 1e-4f, "the left side as the engine made it");
            assertEquals(0.5f, song.right()[48000], 1e-4f);
            assertEquals(0.75f, song.right()[24000], 1e-4f, "the right side its own");
        }
        assertEquals(java.util.Collections.nCopies(2, "ace-step|Request[prompt=folk, warm voice, lyrics=[Verse] la, seconds=2, seed=42, steps=12]"),
                engines.sung);
    }

    /** With only a model and a prompt: no lyrics (the set's own), 30 seconds, the set's steps, and a seed chosen and given back. */
    @Test void aSongsOptionalFieldsHaveDefaults() throws Exception {
        var r = post("/v1/audio/songs", "{\"model\": \"yue2\", \"prompt\": \"rock\"}");
        assertEquals(200, r.statusCode(), r.body());
        long seed = (Long) get(json(r), "seed");
        assertTrue(seed >= 0 && seed <= FornaxServer.MAX_SONG_SEED, "seed " + seed);
        assertEquals(List.of("yue2|Request[prompt=rock, lyrics=null, seconds=30, seed=" + seed + ", steps=null]"), engines.sung);
        assertEquals(30.0, ((Number) get(json(r), "duration")).doubleValue(), 1e-9);
    }

    /** Each malformed or out-of-bounds field is a 400 naming it, before any engine runs; a model of another kind a 400, one naming nothing a 404. */
    @Test void songsRefuseEachBadFieldByName() throws Exception {
        String lyricsTooLong = "a".repeat(FornaxServer.MAX_LYRICS + 1);
        Map<String, String> bad = new java.util.LinkedHashMap<>();
        bad.put("\"prompt\": \"\"", "prompt");
        bad.put("\"prompt\": 3", "prompt");
        bad.put("\"prompt\": \"a\\u0000b\"", "prompt");
        bad.put("\"prompt\": \"" + "a".repeat(FornaxServer.MAX_SONG_PROMPT + 1) + "\"", "prompt");
        bad.put("\"prompt\": \"x\", \"lyrics\": 3", "lyrics");
        bad.put("\"prompt\": \"x\", \"lyrics\": \"" + lyricsTooLong + "\"", "lyrics");
        bad.put("\"prompt\": \"x\", \"lyrics\": \"a\\u0000b\"", "lyrics");
        bad.put("\"prompt\": \"x\", \"duration\": 0", "duration");
        bad.put("\"prompt\": \"x\", \"duration\": " + (FornaxServer.MAX_SONG_SECONDS + 1), "duration");
        bad.put("\"prompt\": \"x\", \"duration\": 2.5", "duration");
        bad.put("\"prompt\": \"x\", \"duration\": 4294967297", "duration");
        bad.put("\"prompt\": \"x\", \"steps\": 0", "steps");
        bad.put("\"prompt\": \"x\", \"steps\": 101", "steps");
        bad.put("\"prompt\": \"x\", \"seed\": -1", "seed");
        bad.put("\"prompt\": \"x\", \"seed\": 4294967296", "seed");
        bad.put("\"prompt\": \"x\", \"seed\": \"7\"", "seed");
        // several bad fields: the first in the order prompt, lyrics, then the rest is the one named
        bad.put("\"prompt\": \"" + "a".repeat(FornaxServer.MAX_SONG_PROMPT + 1) + "\", \"lyrics\": 3, \"duration\": 0", "prompt");
        bad.put("\"prompt\": \"x\", \"lyrics\": \"" + lyricsTooLong + "\", \"duration\": 0, \"steps\": 0", "lyrics");
        bad.put("\"prompt\": \"x\", \"lyrics\": \"a\\u0000b\", \"duration\": 0", "lyrics");
        for (String format : List.of("flac", "mp3", "WAV", "")) bad.put("\"prompt\": \"x\", \"response_format\": \"" + format + "\"", "response_format");
        for (var b : bad.entrySet()) {
            var r = post("/v1/audio/songs", "{\"model\": \"ace-step\", " + b.getKey() + "}");
            assertEquals(400, r.statusCode(), b.getKey());
            assertEquals(b.getValue(), get(json(r), "error", "param"), b.getKey() + ": " + r.body());
        }
        assertTrue(get(json(post("/v1/audio/songs", "{\"model\": \"ace-step\", \"prompt\": \"x\", \"duration\": 601}")), "error", "message")
                .toString().contains("at most 600"));
        assertEquals("prompt can be at most 2048 characters", get(json(post("/v1/audio/songs", "{\"model\": \"ace-step\", \"prompt\": \""
                + "a".repeat(FornaxServer.MAX_SONG_PROMPT + 1) + "\"}")), "error", "message"));
        assertEquals("model", get(json(post("/v1/audio/songs", "{\"prompt\": \"x\"}")), "error", "param"), "no model, and no default");
        assertEquals(List.of(), engines.sung, "no engine was asked");

        var lyricsAtTheBound = post("/v1/audio/songs", "{\"model\": \"ace-step\", \"prompt\": \"" + "b".repeat(FornaxServer.MAX_SONG_PROMPT)
                + "\", \"duration\": 1, \"seed\": 4294967295, \"steps\": 100, \"lyrics\": \"" + "a".repeat(FornaxServer.MAX_LYRICS) + "\"}");
        assertEquals(200, lyricsAtTheBound.statusCode(), "each bound itself is allowed");

        var chat = post("/v1/audio/songs", "{\"model\": \"qwen3-4b\", \"prompt\": \"x\"}");
        assertEquals(400, chat.statusCode(), "a chat model");
        assertEquals("model", get(json(chat), "error", "param"));
        var missing = post("/v1/audio/songs", "{\"model\": \"missing\", \"prompt\": \"x\"}");
        assertEquals(404, missing.statusCode());
        assertEquals("model_not_found", get(json(missing), "error", "code"));
        var get = getPath("/v1/audio/songs");
        assertEquals(405, get.statusCode());
        assertEquals("POST", get.headers().firstValue("Allow").orElseThrow());
    }

    /** The pool refusing the model's load for want of memory is the 409 every route gives, without the pool's key. */
    @Test void aSongModelThatDoesntFitIsA409() throws Exception {
        org.fornax4j.NoRoomException refused;
        try (var pool = new org.fornax4j.ModelPool(100, null, 0, 50)) {
            pool.acquire("CHAT:qwen3-4b", 60, () -> () -> {}).close();
            refused = assertThrows(org.fornax4j.NoRoomException.class, () -> pool.hold(
                    "SONG:ace-step", 50, org.fornax4j.ModelPool.Admission.EXISTING));
        }
        engines.songFailure = refused;
        var r = post("/v1/audio/songs", "{\"model\": \"ace-step\", \"prompt\": \"x\"}");
        assertEquals(409, r.statusCode(), r.body());
        assertEquals("insufficient_memory", get(json(r), "error", "code"));
        assertEquals("model", get(json(r), "error", "param"));
        assertFalse(r.body().contains("SONG:"), r.body());
    }

    /**
     * A request the song engine refuses (Engines.checkSong) is a 400 at once: it doesn't wait for the song being made,
     * and no engine is asked to make it.
     */
    @Test void aSongTheEngineRefusesDoesntWaitItsTurn() throws Exception {
        engines.songHeld = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> post("/v1/audio/songs", "{\"model\": \"yue2\", \"prompt\": \"x\", \"duration\": 1}"));
            assertTrue(engines.songStarted.await(10, TimeUnit.SECONDS), "the first song is being made");
            engines.songRefusal = ApiError.badRequest("a string in the request has half a surrogate pair", null);
            // held until the first is let go: a second that waited its turn would time out here
            var r = pool.submit(() -> post("/v1/audio/songs", "{\"model\": \"yue2\", \"prompt\": \"x\\ud800\", \"duration\": 1}"))
                    .get(10, TimeUnit.SECONDS);
            assertEquals(400, r.statusCode(), r.body());
            assertEquals("a string in the request has half a surrogate pair", get(json(r), "error", "message"));
            assertEquals(1, engines.singing.get(), "refused while the first is still being made");
            engines.songRefusal = null;
            engines.songHeld.countDown();
            assertEquals(200, first.get(10, TimeUnit.SECONDS).statusCode());
            assertEquals(1, engines.sung.size(), "only the first was made");
        } finally { engines.songHeld.countDown(); pool.shutdownNow(); }
    }

    /** Songs are made one at a time: each is minutes of audio, held whole while it is sent. */
    @Test void songsAreMadeOneAtATime() throws Exception {
        engines.songMillis = 150;
        var pool = java.util.concurrent.Executors.newFixedThreadPool(3);
        try {
            List<java.util.concurrent.Future<HttpResponse<String>>> all = new ArrayList<>();
            for (int i = 0; i < 3; i++)
                all.add(pool.submit(() -> post("/v1/audio/songs", "{\"model\": \"ace-step\", \"prompt\": \"x\", \"duration\": 1}")));
            for (var f : all) assertEquals(200, f.get(10, TimeUnit.SECONDS).statusCode());
        } finally { pool.shutdownNow(); }
        assertEquals(1, engines.mostSinging.get());
    }

    /** A multipart request with these fields and the file, to a URL. */
    static HttpRequest multipartRequest(String url, Map<String, String> fields, byte[] file) throws Exception {
        List<FormPart> parts = new ArrayList<>();
        fields.forEach((k, v) -> parts.add(FormPart.field(k, v)));
        parts.add(new FormPart("file", "a.wav", "audio/wav", file));
        return multipartRequest(url, parts);
    }

    /** A part of a multipart form: a field, or a file, with its name and type. */
    record FormPart(String name, String fileName, String type, byte[] bytes) {
        static FormPart field(String name, String value) { return new FormPart(name, null, null, value.getBytes(StandardCharsets.UTF_8)); }

        static FormPart file(String name, byte[] bytes) { return new FormPart(name, "f", "application/octet-stream", bytes); }
    }

    /** A multipart request of these parts, in order, as OpenAI's clients send one. */
    static HttpRequest multipartRequest(String url, List<FormPart> parts) throws Exception {
        String boundary = "----fornax" + System.nanoTime();
        return HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipart(boundary, parts))).build();
    }

    /** The body of a multipart request of these parts, in order, between these boundaries. */
    static byte[] multipart(String boundary, List<FormPart> parts) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        for (var p : parts) {
            out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + p.name() + "\""
                    + (p.fileName() == null ? "" : "; filename=\"" + p.fileName() + "\"\r\nContent-Type: " + p.type())
                    + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(p.bytes());
            out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    /** An image of this size in this format ({@code png} or {@code jpeg}), as a client sends one to edit. */
    static byte[] picture(String format, int width, int height) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB), format, out);
        return out.toByteArray();
    }

    @Test void closingStopsAGenerationInFlight() throws Exception {
        engines.pieces = java.util.Collections.nCopies(1000, "word ");
        engines.pieceDelayMillis = 10;   // 10 seconds, unstopped
        var reply = http.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/chat/completions"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"messages\": [{\"role\": \"user\", \"content\": \"Go on\"}]}")).build(),
                HttpResponse.BodyHandlers.ofString());
        for (int i = 0; i < 200 && engines.requests.isEmpty(); i++) Thread.sleep(10);
        assertFalse(engines.requests.isEmpty(), "the generation started");
        server.close();
        assertTrue(engines.stopped.await(3, TimeUnit.SECONDS), "closing stopped it, so unloading needn't wait for its end");
        reply.handle((r, e) -> null).get(5, TimeUnit.SECONDS);
    }

    /** Reads one HTTP/1.1 response (Content-Length or chunked) off a kept-alive connection: its status line and body. */
    static String[] response(java.io.BufferedInputStream in) throws Exception {
        String status = line(in), h;
        int length = -1;
        boolean chunked = false;
        while (!(h = line(in)).isEmpty()) {
            String lower = h.toLowerCase(java.util.Locale.ROOT);
            if (lower.startsWith("content-length:")) length = Integer.parseInt(h.substring(15).strip());
            if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) chunked = true;
        }
        var body = new java.io.ByteArrayOutputStream();
        if (chunked) {
            for (int n; (n = Integer.parseInt(line(in).strip(), 16)) > 0; line(in)) body.write(in.readNBytes(n));
            line(in);
        } else if (length > 0) body.write(in.readNBytes(length));
        return new String[]{status, body.toString(StandardCharsets.UTF_8)};
    }

    private static String line(InputStream in) throws Exception {
        var b = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) { if (c < 0) throw new java.io.EOFException(b.toString()); if (c != '\r') b.append((char) c); }
        return b.toString();
    }

    @Test void aChunkedBodyAndRequestsOnOneKeptAliveConnection() throws Exception {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            var in = new java.io.BufferedInputStream(s.getInputStream());
            String host = "Host: 127.0.0.1:" + server.port() + "\r\n";
            // a body sent chunked, with no Content-Length, as a streaming client sends one
            String json = "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";
            String a = json.substring(0, 10), b = json.substring(10);
            out.write(("POST /v1/chat/completions HTTP/1.1\r\n" + host + "Transfer-Encoding: chunked\r\n\r\n"
                    + Integer.toHexString(a.length()) + "\r\n" + a + "\r\n" + Integer.toHexString(b.length()) + "\r\n" + b + "\r\n0\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            String[] r = response(in);
            assertTrue(r[0].contains(" 200 "), r[0] + r[1]);
            assertEquals("Hello!", get(org.fornax4j.Json.parse(r[1]), "choices", 0, "message", "content"));
            // the same connection: an error whose body the server never reads, then a stream, then a plain request
            String unread = "{\"x\": 1}";
            out.write(("POST /v1/completions HTTP/1.1\r\n" + host + "Content-Length: " + unread.length() + "\r\n\r\n" + unread).getBytes(StandardCharsets.UTF_8));
            out.flush();
            assertTrue(response(in)[0].contains(" 404 "));
            String stream = "{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";
            out.write(("POST /v1/chat/completions HTTP/1.1\r\n" + host + "Content-Length: " + stream.length() + "\r\n\r\n" + stream).getBytes(StandardCharsets.UTF_8));
            out.flush();
            String[] st = response(in);
            assertTrue(st[0].contains(" 200 "), st[0]);
            assertEquals(5, events(st[1]).size(), st[1]);
            out.write(("GET /v1/models HTTP/1.1\r\n" + host + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            String[] m = response(in);
            assertTrue(m[0].contains(" 200 "), m[0]);
            assertEquals("list", get(org.fornax4j.Json.parse(m[1]), "object"));
        }
    }

    /** A request whose headers say a body of {@code length} is coming, and all but a byte of it, so the server holds room for it all. */
    static Socket holding(int port, String path, int length) throws Exception {
        Socket s = new Socket(InetAddress.getLoopbackAddress(), port);
        s.setSoTimeout(5000);
        OutputStream out = s.getOutputStream();
        out.write(("POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nContent-Length: " + length + "\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(new byte[length - 1]);
        out.flush();
        return s;
    }

    /** Waits until the server holds {@code kb} of request body: the bodies sent are in hand, not just on their way. */
    static void awaitBuffered(FornaxServer server, int kb) throws InterruptedException {
        long end = System.nanoTime() + 10_000_000_000L;
        while (server.bufferedKb() != kb) {
            if (System.nanoTime() > end) fail("the server holds " + server.bufferedKb() + " KB of body, not " + kb);
            Thread.sleep(5);
        }
    }

    /** A small request's status, sent until it is {@code want} (the server reads the bodies in hand as it gets them). */
    int statusOnceItIs(int port, int want) throws Exception {
        int got = 0;
        for (int i = 0; i < 300 && got != want; i++) {
            if (i > 0) Thread.sleep(10);
            got = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/embeddings"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"input\": \"a\"}")).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
        return got;
    }

    @Test void requestBodiesHeldAtOnceAreBounded() throws Exception {
        int mb = 1 << 20;
        try (var small = FornaxServer.builder().port(0).engines(engines).log(s -> {}).maxBodyBytes(mb).maxBufferedBytes(2L * mb).build().start()) {
            int port = small.port();
            Socket a = holding(port, "/v1/chat/completions", mb), b = holding(port, "/v1/chat/completions", mb);
            awaitBuffered(small, 2 * (mb >> 10));
            assertEquals(503, statusOnceItIs(port, 503), "two 1 MB bodies fill 2 MB: the next is refused, not queued");
            var busy = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(503, busy.statusCode());
            assertEquals("1", busy.headers().firstValue("Retry-After").orElseThrow());
            assertEquals("server_busy", get(json(busy), "error", "code"));
            assertEquals("server_error", get(json(busy), "error", "type"));

            a.close();   // a client gone mid-body: its room comes back
            assertEquals(200, statusOnceItIs(port, 200));
            OutputStream out = b.getOutputStream();   // a body that ends, but isn't JSON: a 400, and its room back
            out.write(new byte[1]);
            out.flush();
            assertTrue(response(new java.io.BufferedInputStream(b.getInputStream()))[0].contains(" 400 "));
            b.close();

            // all of it came back, and no more: two bodies fill it again, and the next is refused again
            assertEquals(200, statusOnceItIs(port, 200));   // b's room is free (given back before its 400 went out)
            Socket c = holding(port, "/v1/embeddings", mb), d = holding(port, "/v1/audio/transcriptions", mb);
            // Probe only once both hold their room: a probe sent sooner takes a KB of it, and on a slow machine c's or
            // d's own hold can then find it short and be refused itself, leaving room the probes never fill.
            awaitBuffered(small, 2 * (mb >> 10));
            assertEquals(503, statusOnceItIs(port, 503));
            c.close();
            d.close();
            assertEquals(200, statusOnceItIs(port, 200));

            // a body sent in many small chunks holds its size, not a KB a chunk (4000 of them would be past 2 MB)
            String json = "{\"input\": \"a\"" + " ".repeat(800_000) + "}";
            var chunked = new StringBuilder("POST /v1/embeddings HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nTransfer-Encoding: chunked\r\n\r\n");
            for (int i = 0; i < json.length(); i += 200) {
                String piece = json.substring(i, Math.min(json.length(), i + 200));
                chunked.append(Integer.toHexString(piece.length())).append("\r\n").append(piece).append("\r\n");
            }
            try (Socket e = new Socket(InetAddress.getLoopbackAddress(), port)) {
                e.setSoTimeout(5000);
                e.getOutputStream().write(chunked.append("0\r\n\r\n").toString().getBytes(StandardCharsets.UTF_8));
                String[] r = response(new java.io.BufferedInputStream(e.getInputStream()));
                assertTrue(r[0].contains(" 200 "), r[0] + r[1]);
            }
            assertThrows(IllegalArgumentException.class, () -> FornaxServer.builder().port(0).engines(engines).maxBodyBytes(2L * mb)
                    .maxBufferedBytes(mb).build(), "a body the limit allows must fit");
        }
    }

    /** A body declared and not sent takes no room: however many do that, everyone else is answered. */
    @Test void aBodyDeclaredAndNotSentHoldsNoRoom() throws Exception {
        int mb = 1 << 20;
        try (var small = FornaxServer.builder().port(0).engines(engines).log(s -> {}).maxBodyBytes(mb).maxBufferedBytes(2L * mb).build().start()) {
            List<Socket> idle = new java.util.ArrayList<>();
            try {
                for (int i = 0; i < 6; i++) {
                    Socket s = new Socket(InetAddress.getLoopbackAddress(), small.port());
                    idle.add(s);
                    s.getOutputStream().write(("POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:" + small.port() + "\r\nContent-Length: " + mb + "\r\n\r\n{")
                            .getBytes(StandardCharsets.UTF_8));
                }
                awaitBuffered(small, 6);   // a KB each, for the byte they sent
                for (int i = 0; i < 3; i++)
                    assertEquals(200, http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + small.port() + "/v1/chat/completions"))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}")).build(),
                            HttpResponse.BodyHandlers.ofString()).statusCode());
            } finally {
                for (Socket s : idle) s.close();
            }
        }
    }

    /** A stream's body holds its room while it is generated (its images and messages are still held), not just until it starts. */
    @Test void aStreamHoldsItsBodysRoomUntilItEnds() throws Exception {
        int mb = 1 << 20;
        engines.pieceDelayMillis = 300;
        try (var small = FornaxServer.builder().port(0).engines(engines).log(s -> {}).maxBodyBytes(mb).maxBufferedBytes(mb).build().start();
             Socket s = new Socket(InetAddress.getLoopbackAddress(), small.port())) {
            int port = small.port();
            s.setSoTimeout(5000);
            byte[] body = ("{\"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"" + "a".repeat(1_000_000) + "\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
            OutputStream out = s.getOutputStream();
            out.write(("POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nContent-Length: " + body.length + "\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
            var in = new java.io.BufferedInputStream(s.getInputStream());
            assertTrue(line(in).contains(" 200 "));   // the stream has started: its first piece is out, two to come
            // more than the room the stream leaves (about 47 KB), less than the drain: its 503 arrives rather than a reset
            String big = "{\"input\": \"a\"" + " ".repeat(60_000) + "}";
            assertTrue(big.length() < FornaxServer.DRAIN_BYTES);
            var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/embeddings"))
                    .POST(HttpRequest.BodyPublishers.ofString(big)).build(), HttpResponse.BodyHandlers.discarding());
            assertEquals(503, r.statusCode(), "the stream's 977 KB is still held: 59 KB more is past 1 MB");
            while (!line(in).isEmpty()) continue;   // the headers
            for (int n; (n = Integer.parseInt(line(in).strip(), 16)) > 0; line(in)) in.readNBytes(n);   // to the stream's end
            assertEquals(200, http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/embeddings"))
                    .POST(HttpRequest.BodyPublishers.ofString(big)).build(), HttpResponse.BodyHandlers.discarding()).statusCode(),
                    "the stream has ended: its room is free");
        }
    }

    /** A body refused part way through (chunked, past the limit) is read on before the 413, and the 413 says the connection closes. */
    @Test void aChunkedBodyRefusedPartWayIsDrainedAndClosesTheConnection() throws Exception {
        int mb = 1 << 20;
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            out.write(("POST /v1/embeddings HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\nTransfer-Encoding: chunked\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            byte[] piece = new byte[16 << 10];
            for (int sent = 0; sent < mb + (256 << 10); sent += piece.length) {   // past the 1 MB limit; no last chunk yet
                out.write((Integer.toHexString(piece.length) + "\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(piece);
                out.write("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            out.flush();
            var in = new java.io.BufferedInputStream(s.getInputStream());
            assertTrue(line(in).contains(" 413 "));
            boolean close = false;
            for (String h; !(h = line(in)).isEmpty(); ) close |= h.equalsIgnoreCase("Connection: close");
            assertTrue(close, "more than the drain was left: the connection closes after the reply");
        }
    }

    @Test void aModelsOwnToolCallIdIsKept() {
        Map<String, Object> message = org.fornax4j.server.Json.map(org.fornax4j.Json.parse(
                "{\"tool_calls\": [{\"id\": \"Ab3dE6gH9\"}, {\"id\": \"\"}, {\"id\": \"call_12\"}]}"));
        FornaxServer.uniqueToolCallIds(message);
        assertEquals("Ab3dE6gH9", get(message, "tool_calls", 0, "id"));
        assertTrue(((String) get(message, "tool_calls", 1, "id")).matches("call_[0-9a-f]{24}"));
        assertTrue(((String) get(message, "tool_calls", 2, "id")).matches("call_[0-9a-f]{24}"));
    }

    @Test void closingUnloadsTheModels() {
        server.close();
        assertTrue(engines.closed);
    }

    @Test void theBuilderRefusesSettingsThatCouldNotWork() {
        var b = FornaxServer.builder();
        assertThrows(IllegalArgumentException.class, () -> b.budgetBytes(0));
        assertThrows(IllegalArgumentException.class, () -> b.pinCapBytes(-1));
        assertThrows(IllegalArgumentException.class, () -> b.contextSize(-1));
        assertThrows(IllegalArgumentException.class, () -> b.maxBodyBytes(0));
        assertThrows(IllegalArgumentException.class, () -> b.maxBufferedBytes(0));
        assertThrows(IllegalArgumentException.class, () -> b.idleTimeout(java.time.Duration.ZERO));
        b.idleTimeout(null).contextSize(0).budgetBytes(1).maxBodyBytes(1);   // never unload; the model's own context
    }

    /** A pin cap over the budget is refused as the server is built, saying why; one equal to it is fine. */
    @Test void theBuilderRefusesAPinCapOverTheBudget() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> FornaxServer.builder().port(0).budgetBytes(10).pinCapBytes(11).build());
        assertEquals("pinCapBytes (11) can't be more than budgetBytes (10): pinned models are kept within the budget",
                e.getMessage());
        // a budget not set says where it came from (#247)
        var machine = new org.fornax4j.Budget(10, org.fornax4j.Budget.Source.MACHINE, "made up");
        assertEquals("pinCapBytes (11) can't be more than budgetBytes (10, made up): pinned models are kept within the budget",
                assertThrows(IllegalArgumentException.class,
                        () -> FornaxServer.builder().port(0).budget(machine).pinCapBytes(11).build()).getMessage());
        assertEquals(10, FornaxServer.builder().budgetBytes(10).pinCapBytes(10).settings().pinCapBytes());
        assertEquals(5, FornaxServer.builder().budgetBytes(10).settings().pinCapBytes(), "half the budget, not given");
    }

    /** A sliding-window model's window cache is as large as its context unless the builder says otherwise (#1043). */
    @Test void theRuntimesSettingsCarryTheWindowCache() {
        assertTrue(FornaxServer.builder().budgetBytes(10).settings().fullWindowCache(), "the default");
        assertFalse(FornaxServer.builder().budgetBytes(10).fullWindowCache(false).settings().fullWindowCache());
    }

    /**
     * Models load on request unless the builder says they load only when told to, which its runtime's settings carry;
     * /health says which, as the words {@code fornax server --load} takes.
     */
    @Test void theBuilderSaysWhetherARequestLoadsItsModel() throws Exception {
        assertEquals(LocalRuntime.Loading.ON_REQUEST, FornaxServer.builder().settings().loading(), "the default");
        assertEquals(LocalRuntime.Loading.EXPLICIT,
                FornaxServer.builder().loading(LocalRuntime.Loading.EXPLICIT).settings().loading());
        assertThrows(NullPointerException.class, () -> FornaxServer.builder().loading(null));
        assertSame(ProviderEngines.WORDING, FornaxServer.builder().settings().wording());
        assertSame(ProviderEngines.EXPLICIT_WORDING,
                FornaxServer.builder().loading(LocalRuntime.Loading.EXPLICIT).settings().wording(), "no request loads");
        assertEquals("on-request", FornaxServer.loadWord(LocalRuntime.Loading.ON_REQUEST));
        assertEquals("explicit", FornaxServer.loadWord(LocalRuntime.Loading.EXPLICIT));
        assertEquals("on-request", get(json(getPath("/health")), "load"), "this test's server: the default");
        try (var s = FornaxServer.builder().port(0).engines(new StubEngines()).loading(LocalRuntime.Loading.EXPLICIT).build().start()) {
            var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + "/health")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            assertEquals("ok", get(json(r), "status"));
            assertEquals("explicit", get(json(r), "load"));
        }
    }

    /**
     * /health says how long a model stays loaded unused (fornax4j#542): {@code idle_minutes}, whole minutes as
     * --idle-minutes sets them (15 by default), a fraction for a builder's seconds, and null, said, for never
     * (--idle-minutes 0); the pool's own where the server runs on Fornax's engines.
     */
    @Test void theHealthSaysTheIdleTimeout() throws Exception {
        Map<?, ?> health = (Map<?, ?>) json(getPath("/health"));
        assertEquals(15L, ((Number) health.get("idle_minutes")).longValue(), "the default: " + health);
        for (var c : List.of(new Object[] {null, null}, new Object[] {Duration.ofSeconds(90), 1.5}, new Object[] {Duration.ofHours(2), 120L})) {
            try (var s = FornaxServer.builder().port(0).engines(new StubEngines()).idleTimeout((Duration) c[0]).log(m -> {}).build().start()) {
                var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + "/health")).build(),
                        HttpResponse.BodyHandlers.ofString());
                Map<?, ?> said = (Map<?, ?>) json(r);
                assertTrue(said.containsKey("idle_minutes"), "never is said, as null: " + r.body());
                assertEquals(c[1], said.get("idle_minutes"), r.body());
            }
        }
        assertNull(FornaxServer.idleMinutes(null));
        assertEquals(15L, FornaxServer.idleMinutes(Duration.ofMinutes(15)));
        assertEquals(0.25, FornaxServer.idleMinutes(Duration.ofSeconds(15)));
        // "forever" as a Duration (the pool never unloads with it) is more milliseconds than a long holds: /health
        // still answers, with as many minutes, which fornax-api reads as a timeout as long as it can hold
        Duration forever = java.time.temporal.ChronoUnit.FOREVER.getDuration();
        assertEquals(forever.getSeconds() / 60.0, FornaxServer.idleMinutes(forever).doubleValue(), 1e3);
        try (var s = FornaxServer.builder().port(0).engines(new StubEngines()).idleTimeout(forever).log(m -> {}).build().start()) {
            var r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + "/health")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            assertTrue(((Number) ((Map<?, ?>) json(r)).get("idle_minutes")).doubleValue() > 1e17, r.body());
        }
    }

    @Test void verboseJsonNamesTheLanguageAsOpenAiDoes() {
        assertEquals("english", FornaxServer.languageName("en"));
        assertEquals("german", FornaxServer.languageName("de"));
        assertEquals("chinese", FornaxServer.languageName("zh"));
        assertEquals("cantonese", FornaxServer.languageName("yue"));
        assertEquals("hawaiian", FornaxServer.languageName("haw"));
        // where Java's name isn't whisper's
        assertEquals("javanese", FornaxServer.languageName("jw"));   // whisper's own code: Java doesn't know it
        assertEquals("nynorsk", FornaxServer.languageName("nn"));
        assertEquals("maori", FornaxServer.languageName("mi"));
        assertEquals("bengali", FornaxServer.languageName("bn"));
        assertEquals("myanmar", FornaxServer.languageName("my"));
        assertEquals("xx", FornaxServer.languageName("xx"));   // unknown: the code itself
        assertNull(FornaxServer.languageName(null));
    }

    @Test void aNulInATextIsRefused() throws Exception {
        for (String[] c : new String[][] {{"/v1/embeddings", "{\"input\": \"a\\u0000b\"}", "input"}, {"/v1/embeddings", "{\"input\": [\"a\", \"\\u0000\"]}", "input"},
                {"/v1/audio/speech", "{\"input\": \"a\\u0000b\"}", "input"}, {"/v1/audio/speech", "{\"input\": \"a\", \"voice\": \"af\\u0000\"}", "voice"},
                {"/v1/images/generations", "{\"model\": \"m\", \"prompt\": \"a\\u0000b\"}", "prompt"}}) {
            var r = post(c[0], c[1]);
            assertEquals(400, r.statusCode(), c[1]);
            assertEquals(c[2], get(json(r), "error", "param"), r.body());
        }
        assertEquals(List.of(), engines.requests, "no engine was asked");
    }
}
