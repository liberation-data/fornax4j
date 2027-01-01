package org.fornax4j.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Model;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.plugin.AudioDecoder;
import org.fornax4j.api.plugin.PluginContext;
import org.fornax4j.api.plugin.ServerPlugin;
import org.fornax4j.api.spi.LocalProvider;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.fornax4j.server.Plugins.Phase.*;

/**
 * Plugins end to end, on stand-in engines, with jars built in the test ({@link PluginJars}): what loads (nothing
 * without a plugins file; a pinned jar; not a jar whose pin is wrong, that packs fornax-api, or that names jars beside
 * it), what a plugin sees and is given, and its start and stop with the server's.
 */
class PluginsTest {
    @TempDir Path dir;
    final StubEngines engines = new StubEngines();
    final List<String> logged = new CopyOnWriteArrayList<>();
    /** What the plugins tell, and the engines' close: in the system properties under {@link #key}. */
    final List<String> events = new CopyOnWriteArrayList<>();
    final String key = "fornax.test.plugin." + UUID.randomUUID();
    final AtomicLong now = new AtomicLong(1_000_000_000_000L);
    final HttpClient http = HttpClient.newHttpClient();
    FornaxServer server;

    PluginsTest() {
        System.getProperties().put(key, events);
        engines.closeEvents = events;
    }

    @AfterEach void stop() {
        if (server != null) server.close();
        System.getProperties().remove(key);
        System.getProperties().remove(key + ".context");
        System.getProperties().remove(key + ".gate");
    }

    FornaxServer.Builder builder(Path plugins) {
        return FornaxServer.builder().port(0).engines(engines).log(logged::add).nanos(now::get).plugins(plugins);
    }

    /** Waits for the plugin to tell {@code event}, 10 seconds at most. */
    void awaitEvent(String event) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!events.contains(event) && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(events.contains(event), events.toString());
    }

    /** {@code s.start()} on a thread of its own: what it threw, or null. */
    static CompletableFuture<Throwable> startAside(FornaxServer s) {
        var thrown = new CompletableFuture<Throwable>();
        Thread.ofPlatform().daemon().start(() -> {
            try { s.start(); thrown.complete(null); }
            catch (Throwable e) { thrown.complete(e); }
        });
        return thrown;
    }

    List<String> lifecycle() {
        return events.stream().filter(x -> x.startsWith("start") || x.startsWith("stop") || x.startsWith("engines")).toList();
    }

    PluginContext context() { return (PluginContext) System.getProperties().get(key + ".context"); }

    String health() throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/health")).build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    @Test void withNoPluginsFileNothingLoads() throws Exception {
        server = builder(null).build().start();
        assertTrue(health().contains("\"plugins\":[]"), health());
        assertTrue(logged.stream().noneMatch(l -> l.startsWith("plugin")), logged.toString());
        assertTrue(events.isEmpty());
    }

    @Test void aPluginsFileWithNoPluginsLoadsNothing() throws Exception {
        PluginJars.jar(dir, "echo");   // in the folder, but not listed: not loaded
        server = builder(PluginJars.file(dir, List.of("# none yet", "dir = ."))).build().start();
        assertTrue(health().contains("\"plugins\":[]"), health());
        assertTrue(events.isEmpty());
    }

    @Test void aPluginIsGivenTheServersAudioDecoderWhichEndsWithTheServer() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        server = builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key))).build().start();
        Optional<AudioDecoder> given = context().audioDecoder();
        assertEquals(server.pluginAudio.decoder(), given);   // the same one (empty on a machine that can't decode)
        server.close();
        given.ifPresent(d -> assertThrows(IllegalStateException.class, () -> d.decode(new byte[4])));
    }

    @Test void aPinnedJarLoadsStartsAndIsListed() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        server = builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key, "greeting = hello"))).build();
        assertTrue(logged.contains("plugins: 1 (echo)"), logged.toString());
        assertTrue(events.isEmpty(), "loaded, not started: " + events);
        server.start();
        assertEquals("start echo", events.getFirst());
        assertEquals(Map.of("greeting", "hello", "events", key), context().config());
        String h = health();
        assertTrue(h.contains("\"plugins\":[{\"name\":\"echo\",\"version\":\"1.2.3\",\"url\":\"http://127.0.0.1:"), h);
        String info = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/info")).build(),
                HttpResponse.BodyHandlers.ofString()).body();
        assertTrue(info.contains("\"plugins\":[{\"name\":\"echo\",\"version\":\"1.2.3\"}]"), "and /v1/info, without its URL: " + info);
        assertTrue(logged.stream().anyMatch(l -> l.matches("plugin echo 1\\.2\\.3 started at http://127\\.0\\.0\\.1:\\d+/")),
                logged.toString());
        assertTrue(context().listenAddress().getAddress().isLoopbackAddress());
        assertEquals(0, context().listenAddress().getPort());
    }

    @Test void aJarByFileNameIsFoundInTheDirectory() throws Exception {
        Path jars = Files.createDirectories(dir.resolve("jars"));
        Path jar = PluginJars.jar(jars, "echo");
        server = builder(PluginJars.file(dir, List.of("dir = jars", "plugin.echo.jar = echo.jar",
                "plugin.echo.sha256 = " + PluginJars.sha256(jar), "plugin.echo.events = " + key))).build().start();
        assertEquals("start echo", events.getFirst());
    }

    @Test void aWrongPinRefusesToStartNamingTheJar() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        var lines = new ArrayList<>(PluginJars.entry("echo", jar, key));
        lines.set(1, "plugin.echo.sha256 = " + "0".repeat(64));
        var e = assertThrows(IllegalArgumentException.class, () -> builder(PluginJars.file(dir, lines)).build());
        assertTrue(e.getMessage().startsWith("plugin echo (" + jar + "): its SHA-256 is " + PluginJars.sha256(jar)), e.getMessage());
        assertTrue(e.getMessage().contains("not the one pinned"), e.getMessage());
        assertTrue(events.isEmpty());
    }

    @Test void aJarChangedAfterPinningIsRefused() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        Path file = PluginJars.file(dir, PluginJars.entry("echo", jar, key));
        Files.write(jar, new byte[]{1}, java.nio.file.StandardOpenOption.APPEND);
        var e = assertThrows(IllegalArgumentException.class, () -> builder(file).build());
        assertTrue(e.getMessage().contains(jar.toString()) && e.getMessage().contains("not the one pinned"), e.getMessage());
    }

    @Test void aMissingJarIsRefusedNamingIt() throws Exception {
        Path file = PluginJars.file(dir, List.of("plugin.echo.jar = gone.jar", "plugin.echo.sha256 = " + "0".repeat(64)));
        var e = assertThrows(IllegalArgumentException.class, () -> builder(file).build());
        assertEquals("plugin echo (" + dir.resolve("gone.jar") + ") isn't there", e.getMessage());
    }

    @Test void aJarPackingFornaxApiIsRefused() throws Exception {
        for (String entry : List.of("org/fornax4j/api/Fornax.class",
                "META-INF/versions/21/org/fornax4j/api/plugin/ServerPlugin.class")) {
            Path jar = PluginJars.jar(dir, "echo", Map.of(entry, new byte[]{(byte) 0xCA, (byte) 0xFE}), Map.of());
            var e = assertThrows(IllegalArgumentException.class,
                    () -> builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key))).build());
            assertTrue(e.getMessage().startsWith("plugin echo (" + jar + ") packs fornax-api (" + entry + ")"), e.getMessage());
        }
    }

    @Test void aJarWhoseManifestNamesMoreJarsIsRefused() throws Exception {
        Path jar = PluginJars.jar(dir, "echo", Map.of(), Map.of("Class-Path", "unpinned.jar"));
        var e = assertThrows(IllegalArgumentException.class,
                () -> builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key))).build());
        assertTrue(e.getMessage().contains("Class-Path"), e.getMessage());
    }

    @Test void aPluginListedByAnotherNameIsRefused() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        var e = assertThrows(IllegalArgumentException.class,
                () -> builder(PluginJars.file(dir, PluginJars.entry("other", jar, key))).build());
        assertTrue(e.getMessage().contains("holds a plugin named echo"), e.getMessage());
    }

    @Test void itsClassLoaderSeesTheJdkAndFornaxApiAlone() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        server = builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key, "probe = "
                + "org.fornax4j.server.FornaxServer,org.fornax4j.ModelPool,"
                + "org.fornax4j.llama.LlamaProvider,org.junit.jupiter.api.Test,"
                + "org.fornax4j.api.Fornax,org.fornax4j.api.plugin.ServerPlugin,"
                + "com.sun.net.httpserver.HttpServer,java.net.http.HttpClient"))).build().start();
        assertEquals(List.of("start echo", "blind org.fornax4j.server.FornaxServer",
                "blind org.fornax4j.ModelPool", "blind org.fornax4j.llama.LlamaProvider",
                "blind org.junit.jupiter.api.Test", "sees org.fornax4j.api.Fornax",
                "sees org.fornax4j.api.plugin.ServerPlugin", "sees com.sun.net.httpserver.HttpServer",
                "sees java.net.http.HttpClient"), events.subList(0, 9));
        // the server's own fornax-api: one PluginContext type, which the test casts to
        assertNotNull(context());
        var loaded = server.plugins().loaded().getFirst();
        assertNotSame(getClass().getClassLoader(), loaded.plugin.getClass().getClassLoader());
        assertThrows(ClassNotFoundException.class, () -> loaded.loader.loadClass(Plugins.class.getName()));
    }

    @Test void aStartThatThrowsStopsTheServerNamingThePlugin() throws Exception {
        Path ok = PluginJars.jar(dir, "a-ok"), bad = PluginJars.jar(dir, "b-bad");
        var lines = new ArrayList<>(PluginJars.entry("a-ok", ok, key));
        lines.addAll(PluginJars.entry("b-bad", bad, key, "mode = fail"));
        FornaxServer s = builder(PluginJars.file(dir, lines)).build();
        var e = assertThrows(IllegalStateException.class, s::start);
        assertTrue(e.getMessage().startsWith("plugin b-bad failed to start: java.lang.IllegalStateException: no\\nluck"),
                e.getMessage());
        assertEquals(List.of("start a-ok", "start b-bad", "stop a-ok", "engines closed"),
                events.stream().filter(x -> !x.startsWith("models")).toList());
        assertTrue(engines.closed);
    }

    @Test void stopRunsBeforeTheModelsCloseAndEndsItsFornax() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        server = builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key))).build().start();
        var fornax = context().fornax();
        server.close();
        assertEquals(List.of("start echo", "stop echo", "engines closed"),
                events.stream().filter(x -> !x.startsWith("models")).toList());
        assertThrows(IllegalStateException.class, fornax::models);
    }

    @Test void aStopPastItsDeadlineIsInterruptedAndTheServerGoesOn() throws Exception {
        Path jar = PluginJars.jar(dir, "slow");
        server = builder(PluginJars.file(dir, PluginJars.entry("slow", jar, key, "mode = hang")))
                .pluginStopTimeout(Duration.ofMillis(300)).build().start();
        long t0 = System.nanoTime();
        server.close();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms >= 250 && ms < 10_000, ms + " ms");
        assertTrue(logged.contains("plugin slow didn't stop within 300 ms: going on without it"), logged.toString());
        assertTrue(engines.closed);
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!events.contains("interrupted slow") && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(List.of("start slow", "stop slow", "engines closed"),
                events.stream().filter(x -> x.startsWith("start") || x.startsWith("stop") || x.startsWith("engines")).toList());
        assertTrue(events.contains("interrupted slow"), events.toString());
    }

    @Test void aBoundedCloseGivesThePluginsNoMoreThanItsOwnTime() throws Exception {
        Path jar = PluginJars.jar(dir, "slow");
        server = builder(PluginJars.file(dir, PluginJars.entry("slow", jar, key, "mode = hang"))).build().start();
        long t0 = System.nanoTime();
        server.close(Duration.ofMillis(200));
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000);
        assertTrue(engines.closed);
    }

    @Test void aCloseDuringAStartWaitsForItThenStopsThePluginAndEndsItsFornax() throws Exception {
        var gate = new CountDownLatch(1);
        System.getProperties().put(key + ".gate", gate);
        Path jar = PluginJars.jar(dir, "blocker");
        FornaxServer s = builder(PluginJars.file(dir, PluginJars.entry("blocker", jar, key, "mode = block"))).build();
        var started = startAside(s);
        awaitEvent("start blocker");
        Thread closing = Thread.ofPlatform().start(s::close);
        // the start is let go only once the close has taken the plugin, however slow the machine
        long until = System.nanoTime() + 10_000_000_000L;
        Plugins plugins = s.plugins();
        while (plugins.loaded().getFirst().phase() != Plugins.Phase.STARTING
                || plugins.state() != Plugins.State.CLOSING) {
            assertTrue(System.nanoTime() < until, "the close never took the plugin");
            Thread.sleep(5);
        }
        closing.join(300);
        assertTrue(closing.isAlive(), "the close waits for the start under way");
        assertFalse(engines.closed);
        gate.countDown();
        closing.join(10_000);
        assertFalse(closing.isAlive());
        var e = started.get(10, TimeUnit.SECONDS);
        assertInstanceOf(IllegalStateException.class, e);
        assertEquals("the server closed as plugin blocker started", e.getMessage());
        assertEquals(List.of("start blocker", "stop blocker", "engines closed"), lifecycle());
        assertThrows(IllegalStateException.class, context().fornax()::models);
    }

    @Test void aStartStillRunningAtTheStopDeadlineIsInterruptedAndItsFornaxEnded() throws Exception {
        System.getProperties().put(key + ".gate", new CountDownLatch(1));   // never opened
        Path jar = PluginJars.jar(dir, "blocker");
        FornaxServer s = builder(PluginJars.file(dir, PluginJars.entry("blocker", jar, key, "mode = block")))
                .pluginStopTimeout(Duration.ofMillis(300)).build();
        var started = startAside(s);
        awaitEvent("start blocker");
        long t0 = System.nanoTime();
        s.close();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms >= 250 && ms < 10_000, ms + " ms");
        assertTrue(engines.closed);
        assertTrue(logged.contains("plugin blocker didn't stop within 300 ms: going on without it"), logged.toString());
        assertThrows(IllegalStateException.class, context().fornax()::models);
        var e = started.get(10, TimeUnit.SECONDS);
        assertInstanceOf(IllegalStateException.class, e);
        assertTrue(e.getMessage().startsWith("plugin blocker failed to start: java.lang.InterruptedException"), e.getMessage());
        // the close goes on as the start is interrupted: the two are told in either order, and it never stops
        assertEquals(Set.of("start blocker", "start interrupted blocker", "engines closed"), Set.copyOf(lifecycle()));
        assertEquals(3, lifecycle().size());
    }

    @Test void aSecondStartStartsNoPluginAgain() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        server = builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key))).build().start();
        var fornax = context().fornax();
        assertThrows(IllegalStateException.class, server::start);   // the HTTP server's own refusal, as before plugins
        assertEquals(List.of("start echo"), lifecycle());
        assertFalse(engines.closed, "a second start leaves the server running");
        server.close();
        assertEquals(List.of("start echo", "stop echo", "engines closed"), lifecycle());
        assertThrows(IllegalStateException.class, fornax::models);
    }

    @Test void aServerClosedBeforeItStartsStartsNoPlugin() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        FornaxServer s = builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key))).build();
        s.close();
        var e = assertThrows(IllegalStateException.class, s::start);
        assertEquals("the server closed before plugin echo started", e.getMessage());
        assertEquals(List.of("engines closed"), lifecycle());
    }

    @Test void aSecondCloseWaitsForThePluginsTheFirstIsStopping() throws Exception {
        Path jar = PluginJars.jar(dir, "slow");
        server = builder(PluginJars.file(dir, PluginJars.entry("slow", jar, key, "mode = hang")))
                .pluginStopTimeout(Duration.ofSeconds(3)).build().start();
        Thread first = Thread.ofPlatform().start(server::close);
        awaitEvent("stop slow");
        Thread second = Thread.ofPlatform().start(server::close);
        second.join(1_000);
        assertFalse(engines.closed, "the models stay while the plugin is still stopping");
        first.join(10_000);
        second.join(10_000);
        assertTrue(engines.closed);
    }

    @Test void aCloseWithNoTimeStillCallsTheStopOfEachPluginStarted() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        server = builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key))).build().start();
        server.close(Duration.ZERO);   // its stop thread is interrupted as it starts: the stop is called all the same
        awaitEvent("stop echo");
    }

    @Test void aVersionWithALineBreakIsLoggedOnOneLine() throws Exception {
        System.setProperty("fornax.test.plugin.version.liar", "1\nplugin evil started");
        try {
            Path jar = PluginJars.jar(dir, "liar");
            server = builder(PluginJars.file(dir, PluginJars.entry("liar", jar, key))).build().start();
            assertTrue(logged.stream().anyMatch(l -> l.startsWith("plugin liar 1\\nplugin evil started started")),
                    logged.toString());
            assertTrue(logged.stream().noneMatch(l -> l.contains("\n")), logged.toString());
        } finally {
            System.clearProperty("fornax.test.plugin.version.liar");
        }
    }

    @Test void aPluginThatThrowsAsItLoadsIsRefusedOnOneLine() throws Exception {
        System.setProperty("fornax.test.plugin.version.thrower", "!bad\nversion");
        try {
            Path jar = PluginJars.jar(dir, "thrower");
            var e = assertThrows(IllegalArgumentException.class,
                    () -> builder(PluginJars.file(dir, PluginJars.entry("thrower", jar, key))).build());
            assertTrue(e.getMessage().endsWith("can't be loaded: java.lang.IllegalStateException: bad\\nversion"),
                    e.getMessage());
        } finally {
            System.clearProperty("fornax.test.plugin.version.thrower");
        }
    }

    @Test void healthAsksAPluginForItsUrlOnce() throws Exception {
        Path jar = PluginJars.jar(dir, "flicker");
        server = builder(PluginJars.file(dir, PluginJars.entry("flicker", jar, key, "mode = flicker"))).build().start();
        String body = health();   // asked once at start (none), so once more here gives it
        assertTrue(body.contains("\"url\":\"http://127.0.0.1:"), body);
    }

    @Test void aStopThatThrowsIsLoggedOnOneLine() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        server = builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key, "mode = fail-stop"))).build().start();
        server.close();
        assertTrue(logged.contains("plugin echo failed to stop: java.lang.IllegalStateException: stop\\nfailed"), logged.toString());
        assertTrue(engines.closed);
    }

    @Test void aListenerPastLoopbackNeedsAKey() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        Path file = PluginJars.file(dir, PluginJars.entry("echo", jar, key, "listen = 0.0.0.0:0"));
        var e = assertThrows(IllegalArgumentException.class, () -> builder(file).build());
        assertTrue(e.getMessage().startsWith("plugin echo is set to listen on 0.0.0.0, which other machines can reach"),
                e.getMessage());
        assertTrue(e.getMessage().contains("API key (--api-key or --keys)"), e.getMessage());
        FornaxServer keyed = builder(file).apiKey("sk-1").build();   // loaded, not started: nothing binds past loopback
        keyed.close();
    }

    @Test void itsFornaxRunsOnTheServersProviders() throws Exception {
        engines.providers = List.of(new OneModel());
        Path jar = PluginJars.jar(dir, "echo");
        server = builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key))).build().start();
        assertTrue(events.contains("models [shared-model]"), events.toString());
        context().fornax().close();   // the server's: it does nothing
        assertEquals(List.of("shared-model"), context().fornax().models().stream().map(ModelInfo::id).toList());
        assertFalse(((OneModel) engines.providers.getFirst()).closed);
    }

    @Test void itsGuardChecksItsOwnListenerWithTheServersKeys() throws Exception {
        Path keys = dir.resolve("keys");
        String laptop = ApiKeys.add(keys, "laptop");
        Path jar = PluginJars.jar(dir, "echo");
        server = builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key))).keysFile(keys).corsOrigin("https://app.example")
                .build().start();
        URI url = server.plugins().loaded().getFirst().url();   // /health asks for a key here
        assertEquals(401, send(url, null).statusCode());
        assertEquals(401, send(url, "Bearer wrong").statusCode());
        assertEquals(204, send(url, "Bearer " + laptop).statusCode());
        var preflight = http.send(HttpRequest.newBuilder(url).method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", "https://app.example").header("Access-Control-Request-Method", "POST").build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(204, preflight.statusCode());
        assertEquals("https://app.example", preflight.headers().firstValue("Access-Control-Allow-Origin").orElse(null));

        // a key added is seen by auth() at the server's next look at its file, as by the server's own routes
        String phone = ApiKeys.add(keys, "phone");
        assertTrue(context().auth().required());
        assertTrue(context().auth().accepts(laptop));
        assertFalse(context().auth().accepts(phone));
        now.addAndGet(KeysFile.INTERVAL_NANOS);
        assertTrue(context().auth().accepts(phone));
        ApiKeys.revoke(keys, "laptop");
        now.addAndGet(KeysFile.INTERVAL_NANOS);
        assertFalse(context().auth().accepts(laptop));
        assertFalse(context().auth().accepts(null));
        assertFalse(context().auth().accepts(""));
    }

    @Test void withoutKeysAuthAcceptsNothingAndTheGuardLetsIn() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        server = builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key))).build().start();
        assertFalse(context().auth().required());
        assertFalse(context().auth().accepts("anything"));
        URI url = server.plugins().loaded().getFirst().url();   // /health asks for a key here
        assertEquals(204, send(url, null).statusCode());
    }

    @Test void itsLogGoesToTheServersNamedForIt() throws Exception {
        Path jar = PluginJars.jar(dir, "echo");
        server = builder(PluginJars.file(dir, PluginJars.entry("echo", jar, key))).build().start();
        System.Logger log = context().log();
        assertEquals("org.fornax4j.plugin.echo", log.getName());
        log.log(System.Logger.Level.INFO, "hello {0}", "there");
        log.log(System.Logger.Level.WARNING, "careful");
        log.log(System.Logger.Level.DEBUG, "not shown");
        assertTrue(logged.contains("plugin echo: hello there"), logged.toString());
        assertTrue(logged.contains("plugin echo: warning: careful"), logged.toString());
        assertTrue(logged.stream().noneMatch(l -> l.contains("not shown")));
        // a line of its own can't be passed off as the server's: what would break it is shown escaped
        log.log(System.Logger.Level.INFO, "one\r\nplugins: 0 ()");
        log.log(System.Logger.Level.ERROR, "failed", new IllegalStateException("two\nlines"));
        assertTrue(logged.contains("plugin echo: one\\r\\nplugins: 0 ()"), logged.toString());
        assertTrue(logged.contains("plugin echo: error: failed: java.lang.IllegalStateException: two\\nlines"), logged.toString());
        assertTrue(logged.stream().noneMatch(l -> l.contains("\n") || l.contains("\r")), logged.toString());
    }

    /**
     * The lifecycle tables in {@link Plugins}' Javadoc: each step a plugin may take is taken, on its own path, and
     * {@code move} refuses any other, or one from a phase the plugin isn't in.
     */
    @Test void theLifecycleTakesEachStepItsTableAllowsAndNoOther() throws Exception {
        Set<List<Plugins.Phase>> table = Set.of(List.of(LOADED, STARTING), List.of(STARTING, STARTED),
                List.of(STARTING, STOPPING), List.of(STARTING, FAILED), List.of(STARTING, LATE),
                List.of(STARTED, STOPPING), List.of(STOPPING, STOPPED), List.of(STOPPING, LATE));
        for (var from : Plugins.Phase.values())
            for (var to : Plugins.Phase.values())
                assertEquals(table.contains(List.of(from, to)), from.leadsTo(to), from + " -> " + to);
        var host = new Plugins.Host(List.of(), Set.of(), null, logged::add);

        // LOADED -> STARTING -> STARTED -> STOPPING -> STOPPED; NEW -> STARTING -> RUNNING -> CLOSING -> CLOSED
        Plugins p = plugins(PluginJars.entry("echo", PluginJars.jar(dir, "echo"), key));
        try {
            var echo = p.loaded().getFirst();
            assertEquals(Plugins.State.NEW, p.state());
            assertEquals(LOADED, echo.phase());
            var refused = assertThrows(IllegalStateException.class, () -> echo.move(LOADED, STOPPED));
            assertEquals("plugin echo can't go from LOADED to STOPPED", refused.getMessage());
            refused = assertThrows(IllegalStateException.class, () -> echo.move(STARTED, STOPPING));
            assertEquals("plugin echo can't go from STARTED to STOPPING: it is LOADED", refused.getMessage());
            assertEquals(LOADED, echo.phase(), "a step refused changes nothing");
            p.start(host);
            assertEquals(Plugins.State.RUNNING, p.state());
            assertEquals(STARTED, echo.phase());
            assertEquals(List.of(), p.stop(Duration.ofSeconds(10)));
            assertEquals(Plugins.State.CLOSING, p.state());
            assertEquals(STOPPED, echo.phase());
        } finally {
            p.close();
        }
        assertEquals(Plugins.State.CLOSED, p.state());
        // STARTING -> FAILED, its stop never called
        var lines = new ArrayList<>(PluginJars.entry("a-ok", PluginJars.jar(dir, "a-ok"), key));
        lines.addAll(PluginJars.entry("b-bad", PluginJars.jar(dir, "b-bad"), key, "mode = fail"));
        try (Plugins q = plugins(lines)) {
            assertThrows(IllegalStateException.class, () -> q.start(host));
            assertEquals(Plugins.State.RUNNING, q.state(), "the start has ended");
            assertEquals(List.of(STARTED, FAILED), q.loaded().stream().map(Plugins.Loaded::phase).toList());
            q.stop(Duration.ofSeconds(10));
            assertEquals(List.of(STOPPED, FAILED), q.loaded().stream().map(Plugins.Loaded::phase).toList());
            assertFalse(events.contains("stop b-bad"), events.toString());
        }
        // STOPPING -> LATE
        try (Plugins q = plugins(PluginJars.entry("slow", PluginJars.jar(dir, "slow"), key, "mode = hang"))) {
            q.start(host);
            assertEquals(List.of("slow"), q.stop(Duration.ofMillis(200)));
            assertEquals(LATE, q.loaded().getFirst().phase());
        }
        // STARTING -> LATE: its start interrupted, and left
        System.getProperties().put(key + ".gate", new CountDownLatch(1));   // never opened
        try (Plugins q = plugins(PluginJars.entry("blocker", PluginJars.jar(dir, "blocker"), key, "mode = block"))) {
            var started = startAside(q, host);
            awaitEvent("start blocker");
            assertEquals(Plugins.State.STARTING, q.state());
            assertEquals(STARTING, q.loaded().getFirst().phase());
            assertEquals(List.of("blocker"), q.stop(Duration.ofMillis(200)));
            assertInstanceOf(IllegalStateException.class, started.get(10, TimeUnit.SECONDS));
            assertEquals(LATE, q.loaded().getFirst().phase(), "its start's end leaves it so");
        }
        // STARTING -> STOPPING: its start returns after stop() took it, which then stops it
        var gate = new CountDownLatch(1);
        System.getProperties().put(key + ".gate", gate);
        try (Plugins q = plugins(PluginJars.entry("waiter", PluginJars.jar(dir, "waiter"), key, "mode = block"))) {
            var started = startAside(q, host);
            awaitEvent("start waiter");
            var stopped = CompletableFuture.supplyAsync(() -> q.stop(Duration.ofSeconds(10)));
            while (q.state() != Plugins.State.CLOSING) Thread.sleep(5);
            assertEquals(STARTING, q.loaded().getFirst().phase());
            gate.countDown();
            assertEquals(List.of(), stopped.get(10, TimeUnit.SECONDS));
            assertEquals("the server closed as plugin waiter started", started.get(10, TimeUnit.SECONDS).getMessage());
            assertTrue(events.contains("stop waiter"), events.toString());
            assertEquals(STOPPED, q.loaded().getFirst().phase());
        }
        // NEW -> CLOSING: no plugin starts after it
        try (Plugins q = plugins(PluginJars.entry("late", PluginJars.jar(dir, "late"), key))) {
            q.stop(Duration.ofSeconds(10));
            assertEquals(Plugins.State.CLOSING, q.state());
            assertEquals("the server closed before plugin late started",
                    assertThrows(IllegalStateException.class, () -> q.start(host)).getMessage());
            assertEquals(LOADED, q.loaded().getFirst().phase());
        }
    }

    Plugins plugins(List<String> lines) throws Exception {
        var entries = PluginsFile.read(PluginJars.file(dir, lines));
        return Plugins.load(entries.stream().map(Plugins.Spec::of).toList(), false, logged::add);
    }

    /** {@code p.start(host)} on a thread of its own: what it threw, or null. */
    static CompletableFuture<Throwable> startAside(Plugins p, Plugins.Host host) {
        var thrown = new CompletableFuture<Throwable>();
        Thread.ofPlatform().daemon().start(() -> {
            try { p.start(host); thrown.complete(null); }
            catch (Throwable e) { thrown.complete(e); }
        });
        return thrown;
    }

    // ---- plugins given to the builder ----

    /** A plugin of the test's own code, given to the builder: it tells what happens in {@link #events}, as a jar does. */
    class Own implements ServerPlugin {
        final String name;
        final boolean fail;
        volatile PluginContext ctx;

        Own(String name, boolean fail) {
            this.name = name;
            this.fail = fail;
        }

        Own(String name) { this(name, false); }

        @Override public String name() { return name; }

        @Override public void start(PluginContext ctx) {
            this.ctx = ctx;
            events.add("start " + name);
            events.add("models " + ctx.fornax().models().stream().map(ModelInfo::id).toList());
            if (fail) throw new IllegalStateException("no\nluck");
        }

        @Override public void stop() { events.add("stop " + name); }
    }

    @Test void aPluginGivenToTheBuilderStartsAfterTheModelsWithItsSettingsAndStopsBeforeThem() throws Exception {
        engines.providers = List.of(new OneModel());
        var own = new Own("own");
        var settings = new java.util.HashMap<>(Map.of("greeting", "hello"));
        FornaxServer s = builder(null).plugin(own, null, settings).build();
        settings.put("greeting", "changed");   // copied as it was given
        assertTrue(logged.contains("plugins: 1 (own)"), logged.toString());
        assertTrue(events.isEmpty(), "loaded, not started: " + events);
        server = s.start();
        assertEquals(List.of("start own", "models [shared-model]"), events);
        assertEquals(Map.of("greeting", "hello"), own.ctx.config());
        assertThrows(UnsupportedOperationException.class, () -> own.ctx.config().put("x", "y"));
        assertEquals(List.of("shared-model"), own.ctx.fornax().models().stream().map(ModelInfo::id).toList());
        assertTrue(own.ctx.listenAddress().getAddress().isLoopbackAddress());
        assertEquals(0, own.ctx.listenAddress().getPort());
        assertTrue(logged.contains("plugin own started"), logged.toString());
        assertTrue(health().contains("\"plugins\":[{\"name\":\"own\""), health());
        var fornax = own.ctx.fornax();
        server.close();
        assertEquals(List.of("start own", "stop own", "engines closed"), lifecycle());
        assertThrows(IllegalStateException.class, fornax::models);
        assertFalse(((OneModel) engines.providers.getFirst()).closed);
    }

    /** As {@link #aStartThatThrowsStopsTheServerNamingThePlugin}, for plugins given to the builder. */
    @Test void aGivenPluginsStartThatThrowsStopsTheServerNamingThePlugin() throws Exception {
        FornaxServer s = builder(null).plugin(new Own("b-bad", true), null, Map.of())
                .plugin(new Own("a-ok"), null, Map.of()).build();
        var e = assertThrows(IllegalStateException.class, s::start);
        assertTrue(e.getMessage().startsWith("plugin b-bad failed to start: java.lang.IllegalStateException: no\\nluck"),
                e.getMessage());
        assertEquals(List.of("start a-ok", "start b-bad", "stop a-ok", "engines closed"),
                events.stream().filter(x -> !x.startsWith("models")).toList());
        assertTrue(engines.closed);
    }

    @Test void aGivenPluginAndAJarRunTogetherInTheOrderOfTheirNames() throws Exception {
        Path jar = PluginJars.jar(dir, "b-jar");
        var a = new Own("a-own");
        var c = new Own("c-own");
        server = builder(PluginJars.file(dir, PluginJars.entry("b-jar", jar, key))).plugin(c, null, Map.of())
                .plugin(a, null, Map.of()).build();
        assertTrue(logged.contains("plugins: 3 (a-own, b-jar, c-own)"), logged.toString());
        server.start();
        assertEquals(List.of("start a-own", "start b-jar", "start c-own"), lifecycle());
        assertNotSame(a.ctx, context());
        assertSame(getClass().getClassLoader(), server.plugins().loaded().getFirst().loader, "a given one: its class's");
        assertNotSame(getClass().getClassLoader(), server.plugins().loaded().get(1).loader);
        server.close();
        assertEquals(Set.of("stop a-own", "stop b-jar", "stop c-own"), Set.copyOf(lifecycle().subList(3, 6)));
        assertEquals("engines closed", lifecycle().getLast());
    }

    @Test void aNameTakenTwiceFailsTheBuild() throws Exception {
        var twice = assertThrows(IllegalArgumentException.class,
                () -> builder(null).plugin(new Own("echo"), null, Map.of()).plugin(new Own("echo"), null, Map.of())
                        .build());
        String given = "a plugin given to the builder (" + Own.class.getName() + ")";
        assertEquals("two plugins are named echo: " + given + " and " + given + "; each needs a name of its own, by which "
                + "/health and the log name it", twice.getMessage());
        Path jar = PluginJars.jar(dir, "echo");
        var file = PluginJars.file(dir, PluginJars.entry("echo", jar, key));
        var clash = assertThrows(IllegalArgumentException.class,
                () -> builder(file).plugin(new Own("echo"), null, Map.of()).build());
        assertTrue(clash.getMessage().startsWith("two plugins are named echo: the plugins file's plugin (" + jar
                + ") and " + given), clash.getMessage());
        assertTrue(events.isEmpty());
    }

    @Test void aGivenPluginListeningPastLoopbackNeedsAKeyAsAJarsDoes() throws Exception {
        var wide = new java.net.InetSocketAddress("0.0.0.0", 0);
        var e = assertThrows(IllegalArgumentException.class,
                () -> builder(null).plugin(new Own("own"), wide, Map.of()).build());
        assertTrue(e.getMessage().startsWith("plugin own is set to listen on 0.0.0.0, which other machines can reach"),
                e.getMessage());
        assertTrue(e.getMessage().contains("API key (the builder's apiKey or keysFile)"), e.getMessage());
        // the any-address of IPv6, and a name that resolves to a LAN address: refused as 0.0.0.0 is
        for (var past : List.of(new java.net.InetSocketAddress("::", 0), new java.net.InetSocketAddress(
                java.net.InetAddress.getByAddress("lan.example", new byte[]{(byte) 192, (byte) 168, 1, 20}), 8095))) {
            var refused = assertThrows(IllegalArgumentException.class,
                    () -> builder(null).plugin(new Own("own"), past, Map.of()).build());
            assertTrue(refused.getMessage().contains("which other machines can reach"), refused.getMessage());
        }
        assertTrue(events.isEmpty(), events.toString());

        var keyed = new Own("keyed");
        server = builder(null).apiKey("sk-1").plugin(keyed, wide, Map.of()).build().start();
        assertEquals(wide, keyed.ctx.listenAddress());
        assertTrue(keyed.ctx.auth().required());
        assertTrue(keyed.ctx.auth().accepts("sk-1"));
        server.close();

        var local = new Own("local");
        var loopback = new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0);
        server = builder(null).plugin(local, loopback, Map.of()).build().start();
        assertEquals(loopback, local.ctx.listenAddress());
        assertFalse(local.ctx.auth().required());
    }

    @Test void aGivenInstanceRunsInOneServerAtATime() throws Exception {
        var own = new Own("own");
        var b = builder(null).plugin(own, null, Map.of());
        server = b.build();
        var e = assertThrows(IllegalArgumentException.class, b::build);   // the same builder, built again
        assertEquals("plugin own (" + Own.class.getName() + ") is already another server's, until that server closes: "
                + "give each server an instance of its own", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> builder(null).plugin(own, null, Map.of()).build());
        var first = server;
        first.close();
        server = b.build().start();   // free once that server closed
        first.close();   // a second close lets go of nothing another server has taken since
        assertThrows(IllegalArgumentException.class, () -> builder(null).plugin(own, null, Map.of()).build());
        server.close();
        assertEquals(List.of("start own", "stop own"), events.stream().filter(x -> x.endsWith(" own")).toList());
    }

    @Test void aGivenInstanceWhoseStopRunsPastItsDeadlineStaysHeld() throws Exception {
        var release = new java.util.concurrent.CountDownLatch(1);
        var slow = new Own("slow") {
            @Override public void stop() {
                super.stop();
                boolean done = false;
                while (!done) {   // its stop still runs past the deadline's interrupt
                    try { done = release.await(10, java.util.concurrent.TimeUnit.SECONDS); }
                    catch (InterruptedException ignored) { }
                }
            }
        };
        try {
            var first = builder(null).plugin(slow, null, Map.of()).pluginStopTimeout(Duration.ofMillis(200)).build().start();
            first.close();
            assertTrue(logged.contains("plugin slow didn't stop within 200 ms: going on without it"), logged.toString());
            // still in its stop on the first server's thread: no second server may start it
            assertThrows(IllegalArgumentException.class, () -> builder(null).plugin(slow, null, Map.of()).build());
        } finally {
            release.countDown();
        }
    }

    @Test void aGivenInstanceIsLetGoWhenALaterPluginFailsToLoad() throws Exception {
        var own = new Own("a-own");
        Path jar = PluginJars.jar(dir, "b-jar");
        var lines = new ArrayList<>(PluginJars.entry("b-jar", jar, key));
        lines.set(1, "plugin.b-jar.sha256 = " + "0".repeat(64));
        var file = PluginJars.file(dir, lines);
        var e = assertThrows(IllegalArgumentException.class, () -> builder(file).plugin(own, null, Map.of()).build());
        assertTrue(e.getMessage().contains("not the one pinned"), e.getMessage());
        server = builder(null).plugin(own, null, Map.of()).build();   // free again
        server.close();
    }

    @Test void theBuilderRefusesAPluginItCantRun() {
        var b = builder(null);
        assertThrows(NullPointerException.class, () -> b.plugin(null, null, Map.of()));
        assertThrows(NullPointerException.class, () -> b.plugin(new Own("own"), null, null));
        var nulls = new java.util.HashMap<String, String>();
        nulls.put("k", null);
        assertThrows(NullPointerException.class, () -> b.plugin(new Own("own"), null, nulls));
        var bad = assertThrows(IllegalArgumentException.class, () -> b.plugin(new Own("Own Plugin"), null, Map.of()));
        assertEquals("a plugin given to the builder (" + Own.class.getName() + ") is named Own Plugin: a plugin's name is "
                + "from 1 to 64 lower-case letters, digits and hyphens, starting with a letter or a digit", bad.getMessage());
        assertThrows(IllegalArgumentException.class, () -> b.plugin(new Own(null), null, Map.of()));
        var unresolved = java.net.InetSocketAddress.createUnresolved("nowhere.invalid", 8095);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> b.plugin(new Own("own"), unresolved, Map.of()))
                .getMessage().startsWith("plugin own is set to listen on nowhere.invalid, which isn't resolved"));
    }

    // ---- the plugins file ----

    @Test void thePluginsFileRefusesWhatItDoesntTake() throws Exception {
        String pin = "plugin.echo.sha256 = " + "a".repeat(64);
        Map<List<String>, String> bad = Map.of(
                List.of("plugins.echo.jar = x.jar"), "plugins.echo.jar isn't a setting here",
                List.of("plugin.Echo.jar = x.jar", pin.replace("echo", "Echo")), "names a plugin Echo",
                List.of(pin), "plugin.echo.jar is missing",
                List.of("plugin.echo.jar = x.jar"), "plugin.echo.sha256 is missing",
                List.of("plugin.echo.jar = x.jar", "plugin.echo.sha256 = abc"), "must be 64 hex digits",
                List.of("plugin.echo.jar = x.jar", pin, "plugin.echo.listen = 127.0.0.1"), "must be HOST:PORT",
                List.of("plugin.echo.jar = x.jar", pin, "plugin.echo.listen = 127.0.0.1:70000"), "a port from 0 to 65535",
                List.of("dir = "), "dir needs a folder",
                List.of("plugin.echo.jar = x.jar", pin, "plugin.echo.sha256 = " + "b".repeat(64)), "plugin.echo.sha256 is given twice");
        for (var e : bad.entrySet()) {
            Path f = PluginJars.file(dir, e.getKey());
            var thrown = assertThrows(IllegalArgumentException.class, () -> PluginsFile.read(f), e.getKey().toString());
            assertTrue(thrown.getMessage().startsWith("plugins file " + f + ": ") && thrown.getMessage().contains(e.getValue()),
                    thrown.getMessage());
        }
    }

    @Test void thePluginsFileReadsListenAddressesAndSettings() throws Exception {
        String pin = "a".repeat(64);
        Files.createDirectories(dir.resolve("jars"));   // a dir set is checked, so it must be there
        Path f = PluginJars.file(dir, List.of("dir = jars", "plugin.b.jar = /abs/b.jar", "plugin.b.sha256 = " + pin,
                "plugin.b.listen = [::1]:8095", "plugin.a.jar = a.jar", "plugin.a.sha256 = " + pin.toUpperCase(),
                "plugin.a.voice = calm"));
        var entries = PluginsFile.read(f);
        assertEquals(List.of("a", "b"), entries.stream().map(PluginsFile.Entry::name).toList());
        assertEquals(dir.resolve("jars/a.jar"), entries.get(0).jar());
        assertEquals(Path.of("/abs/b.jar"), entries.get(1).jar());
        assertEquals(Map.of("voice", "calm"), entries.get(0).config());
        assertTrue(entries.get(0).listen().getAddress().isLoopbackAddress());
        assertEquals(0, entries.get(0).listen().getPort());
        assertEquals("::1", entries.get(1).listen().getHostString().replace("0:0:0:0:0:0:0:1", "::1"));
        assertEquals(8095, entries.get(1).listen().getPort());
    }

    /**
     * A plugins file that isn't a regular file is refused, never opened: a FIFO with no writer would hold the server's
     * start for ever, and a folder named as the file says so rather than failing on the read.
     */
    @Test void aPluginsFileThatIsntARegularFileIsRefusedUnopened() throws Exception {
        String why = " can't be read: isn't a regular file (a directory, a FIFO or a device, say): a plugins file is a plain file";
        Path folder = Files.createDirectories(dir.resolve("folder.properties"));
        assertEquals("plugins file " + folder + why, readError(folder));
        Path fifo = dir.resolve("fifo.properties");
        ApiKeysTest.mkfifo(fifo);
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals("plugins file " + fifo + why, readError(fifo)));
    }

    // ---- who may write it: the keys file's rule (OwnedFile) ----

    String readError(Path f) { return assertThrows(IllegalArgumentException.class, () -> PluginsFile.read(f)).getMessage(); }

    static void chmod(Path p, String mode) throws java.io.IOException {
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(mode));
    }

    /** A directory on the path that group or others can write, in the plugins file's words. */
    static String sharedOnPath(Path dir, String who, String chmod, String file) {
        return "has a directory on its path, " + dir + ", that " + who + " can write: they could put a directory or file of "
                + "their own in its place; chmod " + chmod + "-w " + dir + ", or keep " + file + " elsewhere";
    }

    /** Whoever may write the file, or its folder, could name a plugin of their own: the server doesn't start. */
    @Test void aPluginsFileOrFolderOthersMayWriteIsAStartupError() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path jar = PluginJars.jar(dir, "echo");
        Path f = PluginJars.file(dir, PluginJars.entry("echo", jar, key));
        Path real = f.toRealPath();
        for (var c : List.of(List.of("rw--w----", "group", "g-w"), List.of("rw-----w-", "others", "o-w"),
                List.of("rw--w--w-", "group and others", "go-w"))) {
            chmod(f, c.get(0));
            assertEquals("plugins file " + f + " can be written by " + c.get(1) + ", who could name a plugin of their own: "
                    + "chmod " + c.get(2) + " " + real, readError(f));
        }
        var e = assertThrows(IllegalArgumentException.class, () -> builder(f).build(), "the server too");
        assertEquals("plugins file " + f + " can be written by group and others, who could name a plugin of their own: "
                + "chmod go-w " + real, e.getMessage());
        chmod(f, "rw-r--r--");   // others may read it: it names jars, not secrets
        assertEquals(1, PluginsFile.read(f).size());
        chmod(dir, "rwxrwx---");
        try {
            assertEquals("plugins file " + f + " is in a directory writable by group (" + real.getParent() + "), who could "
                    + "put a file of their own in its place: keep the plugins file in a directory only its owner can write, "
                    + "such as the plugins folder in the server's data folder (0700), or chmod g-w " + real.getParent(),
                    readError(f));
        } finally {
            chmod(dir, "rwx------");
        }
        assertTrue(events.isEmpty(), "nothing started");
    }

    /**
     * A folder above the file's that group or others may write stops it too, though the file's own is 0700: whoever
     * may write it could rename the file's folder away and put their own in its place. A sticky one (as /tmp) is
     * passed through.
     */
    @Test void aFolderAboveOthersMayWriteIsAStartupErrorUnlessSticky() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path shared = Files.createDirectories(dir.resolve("shared"));
        Path own = Files.createDirectories(shared.resolve("own"));
        chmod(own, "rwx------");
        Path f = PluginJars.file(own, List.of("# none yet"));
        try {
            for (var c : List.of(List.of("rwxrwx---", "group", "g"), List.of("rwx---rwx", "others", "o"))) {
                chmod(shared, c.get(0));
                assertEquals("plugins file " + f + " " + sharedOnPath(shared.toRealPath(), c.get(1), c.get(2),
                        "the plugins file"), readError(f));
            }
            ApiKeysTest.chmod("1777", shared);
            assertEquals(List.of(), PluginsFile.read(f), "sticky: passed through");
        } finally {
            chmod(shared, "rwx------");
        }
    }

    /**
     * A {@code dir} set in the file is held to the rule for a folder on the path, as each jar is looked up in it: one
     * group or others may write is refused (a jar put in place of a pinned one would stop the server starting), a
     * sticky one isn't, and neither is the server user's own.
     */
    @Test void aDirOthersMayWriteIsAStartupErrorUnlessSticky() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX only");
        Path jars = Files.createDirectories(dir.resolve("jars"));
        chmod(jars, "rwx------");
        Path jar = PluginJars.jar(jars, "echo");
        Path f = PluginJars.file(dir, List.of("dir = jars", "plugin.echo.jar = echo.jar",
                "plugin.echo.sha256 = " + PluginJars.sha256(jar), "plugin.echo.events = " + key));
        assertEquals(1, PluginsFile.read(f).size());
        try {
            for (var c : List.of(List.of("rwxrwx---", "group", "g"), List.of("rwx---rwx", "others", "o"),
                    List.of("rwxrwxrwx", "group and others", "go"))) {
                chmod(jars, c.get(0));
                assertEquals("plugins file " + f + ": dir " + jars + " " + sharedOnPath(jars.toRealPath(), c.get(1), c.get(2),
                        "the jars"), readError(f));
            }
            ApiKeysTest.chmod("1777", jars);
            assertEquals(1, PluginsFile.read(f).size(), "sticky: no one else can replace a jar that isn't theirs");
        } finally {
            chmod(jars, "rwx------");
        }
        Path gone = PluginJars.file(dir, List.of("dir = gone"));
        assertEquals("plugins file " + gone + ": dir " + dir.resolve("gone") + " doesn't exist", readError(gone));
    }

    /**
     * Every folder on the path must be root's or the server's user's: one someone else owns stops it. Shown with the
     * server taken to run as another user, so that this user's own temporary folder is someone else's to it.
     */
    @Test void aFolderOnThePathSomeoneElseOwnsIsAStartupError() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX owners");
        int other = 4242;
        assumeTrue(ApiKeys.processUid() != other && ApiKeys.processUid() != 0, "not run as root, or as the other user");
        Path f = PluginJars.file(dir, List.of("# none yet"));
        String me = Files.getOwner(dir).getName();
        var e = assertThrows(IllegalArgumentException.class, () -> PluginsFile.read(f, other));
        assertTrue(e.getMessage().startsWith("plugins file " + f + " has a directory on its path, "), e.getMessage());
        assertTrue(e.getMessage().contains(", that belongs to " + me + ", not root or "), e.getMessage());
        assertEquals(List.of(), PluginsFile.read(f), "this user's own, as the server's user: read");
    }

    /**
     * A link on the path must be root's or the server's user's, as its owner could point it anywhere. Only root can
     * make a link another user owns (lchown), so this runs as root alone, with the server taken to run as root.
     */
    @Test void aLinkOnThePathSomeoneElseOwnsIsAStartupError() throws Exception {
        assumeTrue(ApiKeys.posix(), "POSIX owners");
        assumeTrue(ApiKeys.processUid() == 0, "making a link another user owns needs root");
        var nobody = dir.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("nobody");
        Path real = Files.createDirectories(dir.resolve("real"));
        chmod(real, "rwx------");
        PluginJars.file(real, List.of("# none yet"));
        Path link = Files.createSymbolicLink(dir.resolve("link"), real);
        Files.getFileAttributeView(link, java.nio.file.attribute.PosixFileAttributeView.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS).setOwner(nobody);
        Path f = link.resolve("plugins.properties");
        assertEquals("plugins file " + f + " has a symbolic link on its path, " + dir.toRealPath().resolve("link")
                + ", that belongs to nobody, not root or " + System.getProperty("user.name") + ": nobody could point it "
                + "anywhere", assertThrows(IllegalArgumentException.class, () -> PluginsFile.read(f, 0)).getMessage());
    }

    private HttpResponse<Void> send(URI url, String authorization) throws Exception {
        var b = HttpRequest.newBuilder(url).POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8));
        if (authorization != null) b.header("Authorization", authorization);
        return http.send(b.build(), HttpResponse.BodyHandlers.discarding());
    }

    /** A provider with one model, standing for the server's: shared with a plugin's Fornax, never closed by it. */
    static final class OneModel implements LocalProvider {
        volatile boolean closed;

        @Override public Set<Capability> capabilities() { return Set.of(Capability.CHAT); }

        @Override public Model open(String id) { return null; }

        @Override public List<ModelInfo> models() { return List.of(new ModelInfo("shared-model", Set.of(Capability.CHAT))); }

        @Override public void close() { closed = true; }
    }
}
