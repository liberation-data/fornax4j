package org.fornax4j.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The client registry (F4J-001 §5, #1450): {@code clients.json}, format 1, loaded, checked and written whole and at once,
 * owner-only; bounded at 256 apps and a capped read; a file it can't take is logged once and the server starts with none.
 */
class ClientRegistryTest {
    @TempDir Path dir;
    final List<String> logged = new CopyOnWriteArrayList<>();
    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2027-01-02T09:00:00Z"));
    final InstantSource clock = () -> now.get();

    Path file() { return dir.resolve("fornax/clients.json"); }

    /** The registry in {@link #file()}, its saves for an app seen made on the thread that saw it. */
    ClientRegistry registry() {
        return new ClientRegistry(file(), clock, logged::add, Runnable::run, DataFiles::moveOver);
    }

    static Map<String, Object> app(String id, String name, String versions, String appVersion) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (id != null) m.put("id", id);
        if (name != null) m.put("name", name);
        if (versions != null) m.put("versions", versions);
        if (appVersion != null) m.put("appVersion", appVersion);
        return m;
    }

    static Map<String, Object> app(String id) { return app(id, "Example App", "[0.4.14,0.5)", "2.3.0"); }

    void later(Duration d) { now.set(now.get().plus(d)); }

    @SuppressWarnings("unchecked")
    Map<String, Object> onDisk() throws IOException {
        return (Map<String, Object>) org.fornax4j.Json.parse(Files.readString(file()));
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> clientsOnDisk() throws IOException { return (List<Map<String, Object>>) onDisk().get("clients"); }

    static ApiError refused(Runnable r) { return assertThrows(ApiError.class, r::run); }

    @Test void aRegistrationIsWrittenAndReadBack() throws Exception {
        var r = registry();
        var entry = r.register(app("org.example.app"));
        assertEquals("org.example.app", entry.get("id"));
        assertEquals("Example App", entry.get("name"));
        assertEquals("[0.4.14,0.5)", entry.get("versions"));
        assertEquals("2.3.0", entry.get("appVersion"));
        assertEquals("2027-01-02T09:00:00Z", entry.get("registered"));
        assertEquals("2027-01-02T09:00:00Z", entry.get("lastSeen"));
        later(Duration.ofSeconds(5));
        r.register(app("org.example.other", "Other", "0.4", null));
        r.close();

        assertEquals(1L, onDisk().get("format"));
        assertEquals(List.of("org.example.app", "org.example.other"), clientsOnDisk().stream().map(c -> c.get("id")).toList());
        assertFalse(clientsOnDisk().get(1).containsKey("appVersion"), "none given, none written");

        var again = registry();
        var listed = again.list();
        assertEquals(2, listed.size());
        assertEquals("Example App", listed.get(0).get("name"));
        assertEquals("2027-01-02T09:00:00Z", listed.get(0).get("registered"));
        assertEquals("2027-01-02T09:00:05Z", listed.get(1).get("registered"));
        assertNull(listed.get(1).get("appVersion"));
        assertEquals("org.example.app", again.label(List.of("org.example.app")), "registered, so a label");
        assertTrue(logged.isEmpty(), logged.toString());
    }

    @Test void theIdIsReverseDnsOfAtMost200Characters() {
        var r = registry();
        for (Object bad : new Object[]{null, "", "app", ".org.example", "org.example.", "org..example", "org example.app",
                "org.example/app", "-org.example", 42, "org.example.app\n", "ørg.example.app"}) {
            Map<String, Object> body = app("x.y");
            if (bad == null) body.remove("id"); else body.put("id", bad);
            var e = refused(() -> r.register(body));
            assertEquals(400, e.status, String.valueOf(bad));
            assertEquals("id", e.param, String.valueOf(bad));
        }
        String longest = "org." + "a".repeat(196);
        assertEquals(200, longest.length());
        assertEquals(longest, r.register(app(longest)).get("id"));
        assertEquals(400, refused(() -> r.register(app(longest + "b"))).status);
        assertEquals("com.Example_App.v2-beta", r.register(app("com.Example_App.v2-beta")).get("id"));
    }

    @Test void theNameIsOneTo100CharactersWithNoControlCharacters() {
        var r = registry();
        for (Object bad : new Object[]{null, "", "   ", "a".repeat(101), "Bell\u0007", "Two\nlines", "Tab\there",
                "Right\u202Eto left", 7, List.of("x")}) {
            Map<String, Object> body = app("org.example.app");
            if (bad == null) body.remove("name"); else body.put("name", bad);
            var e = refused(() -> r.register(body));
            assertEquals(400, e.status, String.valueOf(bad));
            assertEquals("name", e.param, String.valueOf(bad));
        }
        assertEquals("a".repeat(100), r.register(app("org.example.app", "a".repeat(100), "0.4", null)).get("name"));
        String emoji = "\uD83D\uDE00".repeat(100);   // 100 characters, 200 chars
        assertEquals(emoji, r.register(app("org.example.app", emoji, "0.4", null)).get("name"));
        assertEquals("Ünïcode Äpp", r.register(app("org.example.app", "Ünïcode Äpp", "0.4", null)).get("name"));
    }

    @Test void theVersionsAreARangeAsTheBuilderTakesIt() {
        var r = registry();
        for (Object bad : new Object[]{null, "", "0.4.7", "latest", "[0.5,0.4)", "[0.4,0.5", 4, "[" + "9".repeat(80) + ",)"}) {
            Map<String, Object> body = app("org.example.app");
            if (bad == null) body.remove("versions"); else body.put("versions", bad);
            var e = refused(() -> r.register(body));
            assertEquals(400, e.status, String.valueOf(bad));
            assertEquals("versions", e.param, String.valueOf(bad));
        }
        for (String ok : List.of("*", "0.4", "1", "[0.4.7,0.5)", "[0.4.7,)"))
            assertEquals(ok, r.register(app("org.example.app", "App", ok, null)).get("versions"));
    }

    @Test void theAppVersionIsOptionalAndAtMost64Characters() {
        var r = registry();
        for (Object bad : new Object[]{"v".repeat(65), "1.0\n", 3, ""}) {
            Map<String, Object> body = app("org.example.app", "App", "0.4", null);
            body.put("appVersion", bad);
            var e = refused(() -> r.register(body));
            assertEquals(400, e.status, String.valueOf(bad));
            assertEquals("appVersion", e.param, String.valueOf(bad));
        }
        assertEquals("v".repeat(64), r.register(app("org.example.app", "App", "0.4", "v".repeat(64))).get("appVersion"));
        var none = app("org.example.app", "App", "0.4", null);
        none.put("appVersion", null);
        assertNull(r.register(none).get("appVersion"), "null is none");
    }

    @Test void aBodyThatIsntAnObjectOfTheseIsRefusedAndOtherFieldsAreDropped() throws Exception {
        var r = registry();
        var body = app("org.example.app");
        body.put("note", "anything at all");
        var entry = r.register(body);
        assertFalse(entry.containsKey("note"));
        assertFalse(Files.readString(file()).contains("anything at all"), "no free text goes anywhere");
    }

    @Test void itHoldsAtMost256AppsAndANewOnePastThatIs409() throws Exception {
        var r = registry();
        for (int i = 0; i < ClientRegistry.MAX_CLIENTS; i++) r.register(app("org.example.app" + i));
        var e = refused(() -> r.register(app("org.example.one-more")));
        assertEquals(409, e.status);
        assertEquals("too_many_clients", e.code);
        assertEquals(256, r.list().size());
        assertEquals("Renamed", r.register(app("org.example.app7", "Renamed", "0.4", null)).get("name"),
                "one there already updates its own entry");
        assertEquals(256, clientsOnDisk().size());
        assertNull(r.label(List.of("org.example.one-more")));
    }

    @Test void aFileOfMoreThan256IsKeptTo256AndBadEntriesAreDropped() throws Exception {
        List<Map<String, Object>> clients = new ArrayList<>();
        clients.add(Map.of("id", "not reverse dns", "name", "Bad", "versions", "0.4", "registered", "2027-01-01T00:00:00Z"));
        clients.add(Map.of("id", "org.example.noversions", "name", "Bad", "registered", "2027-01-01T00:00:00Z"));
        clients.add(Map.of("id", "org.example.badtime", "name", "Bad", "versions", "0.4", "registered", "yesterday"));
        for (int i = 0; i < 300; i++)
            clients.add(Map.of("id", "org.example.app" + i, "name", "App " + i, "versions", "0.4",
                    "registered", "2027-01-01T00:00:00Z", "lastSeen", "2027-01-01T00:01:00Z"));
        clients.add(Map.of("id", "org.example.app0", "name", "Twice", "versions", "0.4", "registered", "2027-01-01T00:00:00Z"));
        Files.createDirectories(file().getParent());
        Files.writeString(file(), Json.write(Json.obj("format", 1, "clients", clients)));
        var r = registry();
        assertEquals(256, r.list().size());
        assertEquals("App 0", r.list().getFirst().get("name"), "the first of an id");
        assertEquals("2027-01-01T00:01:00Z", r.list().getFirst().get("lastSeen"));
        assertEquals(1, logged.size(), "logged once: " + logged);
        assertFalse(logged.getFirst().contains("not reverse dns"), "what a file says isn't logged: " + logged);
    }

    @Test void aCorruptFileIsLoggedOnceAndTheServerStartsWithNoneThenReplacesIt() throws Exception {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), "{\"format\": 1, \"clients\": [");
        var r = registry();
        assertEquals(List.of(), r.list());
        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.getFirst().contains("clients.json"), logged.toString());
        assertNull(r.label(List.of("org.example.app")));
        r.register(app("org.example.app"));
        assertEquals(1, clientsOnDisk().size(), "the next registration replaces it");
        assertEquals(1, logged.size(), "and logs nothing more: " + logged);
    }

    @Test void aFileNotJsonOrNotAnObjectOrTooBigIsLikewiseEmpty() throws Exception {
        Files.createDirectories(file().getParent());
        for (String content : List.of("[]", "not json", "{\"format\": 1, \"clients\": {}}", "{\"format\": 1}",
                "{\"clients\": []}", " ".repeat((1 << 20) + 1) + "{}")) {
            Files.writeString(file(), content);
            logged.clear();
            assertEquals(List.of(), registry().list(), content.strip());
            assertEquals(1, logged.size(), logged.toString());
        }
        Files.delete(file());
        Files.createDirectory(file());
        logged.clear();
        assertEquals(List.of(), registry().list(), "a folder in its place");
        assertEquals(1, logged.size(), logged.toString());
    }

    @Test void noFileIsNoAppsAndNothingLogged() {
        assertEquals(List.of(), registry().list());
        assertTrue(logged.isEmpty(), logged.toString());
        assertFalse(Files.exists(file()), "nothing written until an app registers");
    }

    @Test void aFileOfAnUnknownFormatIsLoggedAndLeftAsItIs() throws Exception {
        Files.createDirectories(file().getParent());
        String newer = "{\"format\": 2, \"clients\": [{\"id\": \"org.example.app\"}], \"more\": true}";
        Files.writeString(file(), newer);
        var r = registry();
        assertEquals(List.of(), r.list());
        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.getFirst().contains("format 2"), logged.toString());
        assertEquals("org.example.app", r.register(app("org.example.app")).get("id"), "registered, in memory");
        r.close();
        assertEquals(newer, Files.readString(file()), "a newer Fornax4j's file is never written over");
    }

    @Test void aCrashMidWriteLeavesTheOldFile() throws Exception {
        registry().register(app("org.example.app"));
        String before = Files.readString(file());
        var r = new ClientRegistry(file(), clock, logged::add, Runnable::run, (from, to) -> {
            throw new IOException("the machine went off before the rename");
        });
        var entry = r.register(app("org.example.other"));
        assertEquals("org.example.other", entry.get("id"), "held in memory");
        assertEquals(before, Files.readString(file()), "the old file, whole");
        try (var files = Files.list(file().getParent())) {
            assertEquals(List.of(), files.filter(f -> f.getFileName().toString().endsWith(".tmp")).toList(),
                    "no temporary file left");
        }
        assertTrue(logged.stream().anyMatch(l -> l.contains("couldn't save")), logged.toString());
        assertEquals(2, r.list().size());
    }

    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "POSIX modes")
    @Test void theFileIsTheUsersAlone() throws Exception {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), "{\"format\": 1, \"clients\": []}");
        Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("rw-r--r--"));
        registry().register(app("org.example.app"));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));
        Files.delete(file());
        registry().register(app("org.example.app"));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())), "a new one too");
    }

    @Test void registeringAgainKeepsRegisteredAndUpdatesTheRest() throws Exception {
        var r = registry();
        r.register(app("org.example.app"));
        later(Duration.ofDays(3));
        var entry = r.register(app("org.example.app", "Example App 3", "[0.4.20,0.5)", null));
        assertEquals("2027-01-02T09:00:00Z", entry.get("registered"), "kept from the first time");
        assertEquals("2027-01-05T09:00:00Z", entry.get("lastSeen"));
        assertEquals("Example App 3", entry.get("name"));
        assertEquals("[0.4.20,0.5)", entry.get("versions"));
        assertNull(entry.get("appVersion"), "as registered now");
        assertEquals("2027-01-02T09:00:00Z", registry().list().getFirst().get("registered"), "on disk too");
    }

    @Test void lastSeenIsWrittenAtMostOnceAMinutePerApp() throws Exception {
        var r = registry();
        r.register(app("org.example.app"));
        r.register(app("org.example.other"));
        later(Duration.ofSeconds(30));
        assertEquals("org.example.app", r.label(List.of("org.example.app")));
        assertEquals("2027-01-02T09:00:00Z", r.list().getFirst().get("lastSeen"), "not within a minute");
        later(Duration.ofSeconds(31));
        assertEquals("org.example.app", r.label(List.of("org.example.app")));
        assertEquals("2027-01-02T09:01:01Z", r.list().getFirst().get("lastSeen"), "a minute on");
        assertEquals("2027-01-02T09:01:01Z", clientsOnDisk().getFirst().get("lastSeen"), "and saved");
        assertEquals("2027-01-02T09:00:00Z", clientsOnDisk().get(1).get("lastSeen"), "another app's as it was");
        later(Duration.ofSeconds(20));
        r.label(List.of("org.example.app"));
        r.label(List.of("org.example.other"));
        assertEquals("2027-01-02T09:01:01Z", r.list().getFirst().get("lastSeen"));
        assertEquals("2027-01-02T09:01:21Z", r.list().get(1).get("lastSeen"), "the other's minute is its own");
        assertEquals("2027-01-02T09:00:00Z", clientsOnDisk().get(1).get("lastSeen"),
                "not saved within a minute of the last save");
        r.close();
        assertEquals("2027-01-02T09:01:21Z", clientsOnDisk().get(1).get("lastSeen"), "saved on close");
    }

    /**
     * Two servers on the account share the file (Studio's and a second one, or an old one stopping as a new one starts),
     * each with the registry it read at its start: neither writes over the other's registrations, nor an app's newer
     * entry with its own older one when it saves a {@code lastSeen}.
     */
    @Test void serversSharingTheFileKeepEachOthersRegistrations() throws Exception {
        var a = registry();
        var b = registry();
        a.register(app("org.example.a"));
        b.register(app("org.example.b"));
        assertEquals(List.of("org.example.a", "org.example.b"), clientsOnDisk().stream().map(c -> c.get("id")).toList(),
                "b's save kept a's registration");

        later(Duration.ofSeconds(10));
        b.register(app("org.example.a", "Renamed", "0.5", null));   // a's app, registering again through b
        later(Duration.ofMinutes(2));
        assertEquals("org.example.a", a.label(List.of("org.example.a")));   // a saves the app's lastSeen
        a.close();
        b.close();
        var onDisk = clientsOnDisk();
        assertEquals(List.of("org.example.a", "org.example.b"), onDisk.stream().map(c -> c.get("id")).toList());
        assertEquals("Renamed", onDisk.getFirst().get("name"), "b's newer registration, not a's older one");
        assertEquals("0.5", onDisk.getFirst().get("versions"));
        assertEquals("2027-01-02T09:00:00Z", onDisk.getFirst().get("registered"), "kept from the first time");
        assertEquals("2027-01-02T09:02:10Z", onDisk.getFirst().get("lastSeen"), "a's later sighting");
    }

    /** A newer Fornax4j's server that writes its format while this one runs: this one leaves the file from then on. */
    @Test void aFileOfAnUnknownFormatWrittenSinceTheStartIsLeftAsItIs() throws Exception {
        var r = registry();
        r.register(app("org.example.app"));
        String newer = "{\"format\": 2, \"clients\": []}";
        Files.writeString(file(), newer);
        assertEquals("org.example.other", r.register(app("org.example.other")).get("id"), "registered, in memory");
        r.close();
        assertEquals(newer, Files.readString(file()));
        assertEquals(1, logged.size(), logged.toString());
        assertEquals(2, r.list().size());
    }

    /**
     * Another server that holds {@code clients.json.lock} and doesn't let go (wedged, not crashed): a registration, on
     * its request thread, and the server's close wait a bounded time, then keep the app in memory and log it once.
     */
    @Test void aLockHeldWithoutEndHoldsNeitherARegistrationNorCloseUp() throws Exception {
        Files.createDirectories(file().getParent());
        Path lock = file().resolveSibling(ClientRegistry.FILE + ".lock");
        Path src = Files.writeString(dir.resolve("Holder.java"), """
                class Holder {
                    public static void main(String[] a) throws Exception {
                        try (var ch = java.nio.channels.FileChannel.open(java.nio.file.Path.of(a[0]),
                                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
                            ch.lock();
                            System.out.println("locked");
                            System.out.flush();
                            System.in.read();   // until the test ends
                        }
                    }
                }
                """);
        Process holder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                src.toString(), lock.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            assertEquals("locked", holder.inputReader().readLine());
            var r = new ClientRegistry(file(), clock, logged::add, Runnable::run, DataFiles::moveOver,
                    Duration.ofMillis(200));
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
                assertEquals("org.example.app", r.register(app("org.example.app")).get("id"));
                r.register(app("org.example.other"));
                r.close();
            });
            assertEquals(2, r.list().size(), "kept in memory");
            assertFalse(Files.exists(file()), "nothing written under another's lock");
            assertEquals(1, logged.size(), logged.toString());
            assertTrue(logged.getFirst().contains("clients.json.lock"), logged.toString());
        } finally {
            holder.destroyForcibly().waitFor();
        }
    }

    /**
     * A save that fails (here, a file where the registry's folder should be) is tried again for an app seen at most once
     * a minute, as a save that works is: not by every request that names an app, each on a thread of its own.
     */
    @Test void aFailingSaveIsntTriedAgainByEveryLabelledRequest() throws Exception {
        Files.writeString(file().getParent(), "not a folder");
        var saves = new java.util.concurrent.atomic.AtomicInteger();
        var r = new ClientRegistry(file(), clock, logged::add, run -> {
            saves.incrementAndGet();
            run.run();
        }, DataFiles::moveOver);
        r.register(app("org.example.app"));
        // the save's failure alone: at the start no file is there, on JDK 22 (ENOTDIR, a plain FileSystemException)
        // as on 25 (a NoSuchFileException); the CI's Java 22 job caught a second line here
        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.getFirst().startsWith("warning: couldn't save the client registry"), logged.toString());
        for (int i = 0; i < 5; i++) {
            later(Duration.ofSeconds(1));
            assertEquals("org.example.app", r.label(List.of("org.example.app")));
        }
        assertEquals(0, saves.get(), "within a minute of the failed save");
        later(Duration.ofMinutes(1));
        r.label(List.of("org.example.app"));
        assertEquals(1, saves.get(), "a minute on, tried again");
    }

    /** Something other than a file at {@code clients.json.lock} (a FIFO, which opening would wait on): a failed save. */
    @Test @DisabledOnOs(OS.WINDOWS) void aLockThatIsntAFileIsRefusedNotWaitedOn() throws Exception {
        Files.createDirectories(file().getParent());
        Path lock = file().resolveSibling(ClientRegistry.FILE + ".lock");
        assertEquals(0, new ProcessBuilder("mkfifo", lock.toString()).inheritIO().start().waitFor());
        var r = registry();
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> r.register(app("org.example.app")));
        assertEquals(1, r.list().size(), "kept in memory");
        assertFalse(Files.exists(file()));
        assertEquals(1, logged.size(), logged.toString());
    }

    @Test void connectedIsSeenInTheLastFiveMinutes() {
        var r = registry();
        r.register(app("org.example.app"));
        assertEquals(true, r.list().getFirst().get("connected"));
        later(Duration.ofMinutes(4).plusSeconds(59));
        assertEquals(true, r.list().getFirst().get("connected"));
        later(Duration.ofSeconds(1));
        assertEquals(false, r.list().getFirst().get("connected"));
        r.label(List.of("org.example.app"));
        assertEquals(true, r.list().getFirst().get("connected"), "seen again");
    }

    @Test void aLabelCountsOnlyWhenItIsOneRegisteredId() {
        var r = registry();
        r.register(app("org.example.app"));
        assertEquals("org.example.app", r.label(List.of("org.example.app")));
        assertEquals("org.example.app", r.label(List.of(" org.example.app ")), "as a header's value is read, stripped");
        assertNull(r.label(null), "none");
        assertNull(r.label(List.of()), "none");
        assertNull(r.label(List.of("org.example.other")), "not registered");
        assertNull(r.label(List.of("ORG.EXAMPLE.APP")), "ids are exact");
        assertNull(r.label(List.of("org.example.app", "org.example.app")), "sent twice");
        assertNull(r.label(List.of("x".repeat(10_000))), "garbage");
        assertTrue(logged.isEmpty(), "nothing of a label is logged: " + logged);
    }

    @Test void withoutAFileItIsInMemoryAlone() {
        var r = new ClientRegistry(null, clock, logged::add);
        r.register(app("org.example.app"));
        assertEquals(1, r.list().size());
        r.close();
        assertTrue(logged.isEmpty(), logged.toString());
    }

    @Test void itIsThreadSafe() throws Exception {
        var r = registry();
        List<Thread> threads = new ArrayList<>();
        Map<String, Throwable> failed = new java.util.concurrent.ConcurrentHashMap<>();
        for (int t = 0; t < 8; t++) {
            int n = t;
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    for (int i = 0; i < 20; i++) {
                        r.register(app("org.example.t" + n + "x" + i));
                        r.label(List.of("org.example.t" + n + "x" + i));
                        r.list();
                    }
                } catch (Throwable e) { failed.put("t" + n, e); }
            }));
        }
        for (Thread t : threads) t.join();
        assertEquals(new HashMap<>(), failed);
        assertEquals(160, r.list().size());
        r.close();
        assertEquals(160, clientsOnDisk().size());
    }

    /** The seeds {@link #savesKeepTheirInvariantsHoweverTheyRace} draws its rounds from: a failure names its round's. */
    static final long RACE_SEED = 1450L;
    static final int RACE_ROUNDS = 3;

    /**
     * The saves as a whole (#1450): three servers share the file, registering and labelling at once, while another
     * process (a child JVM) holds the lock for random stretches, some past the bounded wait, and the lock path is in
     * turn a FIFO and a folder, and at times the rename that ends a save fails (a full disk). Throughout, no request fails or waits past the bounded lock times (I1), and a save for
     * {@code lastSeen} alone is tried at most once a minute, failing or not (I3). Once the lock is free and the servers
     * stop, every registration answered 200 is in the file, as one of its 200s (I2); the file holds at most 256
     * entries, each passing the checks (I5); nothing is written beside it; and each run of failures is logged once (I4).
     * Seeded; the threads' timing isn't, as in {@code ShutdownRouteTest.theStopIsEndedExactlyOnceHoweverItRaces}.
     */
    @Test @DisabledOnOs(OS.WINDOWS) void savesKeepTheirInvariantsHoweverTheyRace() throws Exception {
        Path src = Files.writeString(dir.resolve("Holder.java"), """
                class Holder {
                    public static void main(String[] a) throws Exception {
                        var in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
                        java.nio.channels.FileChannel ch = null;
                        for (String line; (line = in.readLine()) != null; ) {
                            if (line.startsWith("lock ")) {
                                ch = java.nio.channels.FileChannel.open(java.nio.file.Path.of(line.substring(5)),
                                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
                                ch.lock();
                                System.out.println("locked");
                            } else {
                                ch.close();
                                System.out.println("unlocked");
                            }
                            System.out.flush();
                        }
                    }
                }
                """);
        Process holder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                src.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (var toHolder = new java.io.PrintWriter(holder.outputWriter(), true);
             var fromHolder = holder.inputReader()) {
            var seeds = new Random(RACE_SEED);
            int failedSaves = 0;
            for (int i = 0; i < RACE_ROUNDS; i++) failedSaves += race(seeds.nextLong(), toHolder, fromHolder);
            assertTrue(failedSaves > 0, "the rounds made no save fail, so tested nothing of failing");
        } finally {
            holder.destroyForcibly().waitFor();
        }
    }

    /** One round of {@link #savesKeepTheirInvariantsHoweverTheyRace}; the runs of failed saves it logged. */
    int race(long seed, java.io.PrintWriter toHolder, java.io.BufferedReader fromHolder) throws Exception {
        String at = "seed " + seed;
        var rnd = new Random(seed);
        Path roundDir = Files.createDirectories(dir.resolve(Long.toHexString(seed)));
        Path file = roundDir.resolve("fornax/" + ClientRegistry.FILE);
        Files.createDirectories(file.getParent());
        Path lock = file.resolveSibling(ClientRegistry.FILE + ".lock");
        Duration lockWait = Duration.ofMillis(150);
        // I1's bound: the wait for another save of this JVM (2 x lockWait) and for the file lock, and the write itself
        long saveBound = lockWait.toMillis() * 3 + 1_000;
        long labelBound = 1_000;   // a label does no I/O: its save is on a thread of its own
        // held (write) to change what's at the lock path, so never while a save is between its look at the path and
        // its open: that race is the owner's to plant, and left
        var swap = new ReentrantReadWriteLock(true);
        Instant start = now.get();
        int servers = 3;
        List<ClientRegistry> registries = new ArrayList<>();
        List<List<String>> logs = new ArrayList<>();
        List<AtomicInteger> flushes = new ArrayList<>();
        List<Thread> flushThreads = new CopyOnWriteArrayList<>();
        Map<String, Set<String>> answered = new ConcurrentHashMap<>();   // id: the names it was answered 200 with
        Queue<String> failures = new ConcurrentLinkedQueue<>();
        AtomicLong longest = new AtomicLong();
        AtomicInteger labels = new AtomicInteger();
        var renameFails = new java.util.concurrent.atomic.AtomicBoolean();
        DataFiles.Mover mover = (from, to) -> {
            if (renameFails.get()) throw new IOException("no space left on the device");
            DataFiles.moveOver(from, to);
        };
        for (int s = 0; s < servers; s++) {
            List<String> log = new CopyOnWriteArrayList<>();
            AtomicInteger flushed = new AtomicInteger();
            logs.add(log);
            flushes.add(flushed);
            registries.add(new ClientRegistry(file, clock, log::add, save -> {
                flushed.incrementAndGet();
                Thread t = Thread.ofVirtual().unstarted(() -> {
                    swap.readLock().lock();
                    try {
                        long t0 = System.nanoTime();
                        save.run();
                        long ms = (System.nanoTime() - t0) / 1_000_000;
                        if (ms > saveBound) failures.add(at + ": a background save took " + ms + " ms");
                    } catch (Throwable e) {
                        failures.add(at + ": a background save threw " + e);
                    } finally {
                        swap.readLock().unlock();
                    }
                });
                flushThreads.add(t);
                t.start();
            }, mover, lockWait));
        }
        var stop = new java.util.concurrent.atomic.AtomicBoolean();
        List<Thread> workers = new ArrayList<>();
        for (int s = 0; s < servers; s++) {
            for (int w = 0; w < 2; w++) {
                var r = registries.get(s);
                var wr = new Random(rnd.nextLong());
                String who = s + "." + w, own = "org.example.s" + s + ".app";
                workers.add(Thread.ofPlatform().start(() -> {
                    for (int n = 0; !stop.get(); n++) {
                        // an app of this server's alone, or one that registers through each of them
                        String id = wr.nextInt(4) == 0 ? "org.example.app" + wr.nextInt(20) : own + wr.nextInt(60);
                        boolean registers = wr.nextInt(10) == 0;
                        String name = "App " + who + "." + n;
                        swap.readLock().lock();
                        try {
                            long t0 = System.nanoTime();
                            if (registers) {
                                r.register(app(id, name, "0.4", null));
                                answered.computeIfAbsent(id, k -> ConcurrentHashMap.newKeySet()).add(name);
                            } else if (r.label(List.of(id)) != null) {
                                labels.incrementAndGet();
                            }
                            long ms = (System.nanoTime() - t0) / 1_000_000;
                            longest.accumulateAndGet(ms, Math::max);
                            if (ms > (registers ? saveBound : labelBound))
                                failures.add(at + ": a " + (registers ? "registration" : "label") + " took " + ms + " ms");
                        } catch (Throwable e) {
                            failures.add(at + ": a request failed: " + e);
                        } finally {
                            swap.readLock().unlock();
                        }
                        java.util.concurrent.locks.LockSupport.parkNanos(wr.nextInt(10_000_000));
                    }
                }));
            }
        }
        int steps = 20 + rnd.nextInt(10);
        for (int i = 0; i < steps; i++) {
            later(Duration.ofSeconds(rnd.nextInt(20)));
            int ms = rnd.nextInt(250);
            switch (rnd.nextInt(5)) {
                case 0 -> Thread.sleep(ms);   // the lock free
                case 1 -> {   // another process holds it, at times past the bounded wait: wedged a while
                    toHolder.println("lock " + lock);
                    assertEquals("locked", fromHolder.readLine(), at);
                    // now and then for longer than a request may wait: one that waited it out would be caught
                    Thread.sleep(rnd.nextInt(6) == 0 ? saveBound + 200 + rnd.nextInt(300) : ms + rnd.nextInt(200));
                    toHolder.println("unlock");
                    assertEquals("unlocked", fromHolder.readLine(), at);
                }
                case 2 -> {   // a FIFO at the lock path, which an open would wait on
                    lockPath(swap, lock, "fifo");
                    Thread.sleep(ms);
                    lockPath(swap, lock, "none");
                }
                case 3 -> {   // a folder there: the lock fails
                    lockPath(swap, lock, "folder");
                    Thread.sleep(ms);
                    lockPath(swap, lock, "none");
                }
                default -> {   // the lock taken and the file merged, then the rename fails
                    renameFails.set(true);
                    Thread.sleep(ms);
                    renameFails.set(false);
                }
            }
        }
        stop.set(true);
        for (Thread t : workers) assertTrue(t.join(Duration.ofMillis(saveBound * 2)), at + ": a request never ended");
        for (Thread t : flushThreads) assertTrue(t.join(Duration.ofMillis(saveBound * 2)), at + ": a save never ended");
        // the lock free now: each server stops, and saves what it holds
        for (var r : registries) {
            long t0 = System.nanoTime();
            r.close();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (ms > saveBound) failures.add(at + ": a close took " + ms + " ms");
        }
        assertEquals(List.of(), List.copyOf(failures), at);

        // I3: a save for an app seen at most once a minute, by the test's clock, however the saves went
        long minutes = Duration.between(start, now.get()).toMinutes();
        for (int s = 0; s < servers; s++)
            assertTrue(flushes.get(s).get() <= 1 + minutes, at + ": server " + s + " tried " + flushes.get(s).get()
                    + " saves for apps seen in " + minutes + " minutes, of " + labels.get() + " labels");
        // I4: a run of failed saves logged once, and nothing else logged
        int failedRuns = 0;
        for (int s = 0; s < servers; s++) {
            List<String> log = logs.get(s);
            long failing = log.stream().filter(l -> l.contains("couldn't save")).count();
            long again = log.stream().filter(l -> l.contains("is saved again")).count();
            assertEquals(log.size(), failing + again, at + ": " + log);
            assertTrue(failing <= again + 1, at + ": a run of failures logged more than once: " + log);
            failedRuns += (int) failing;
        }
        // I2: every registration answered 200 in the file, as one of the 200s it was answered
        List<Map<String, Object>> onDisk = clients(file);
        Map<String, Object> names = new HashMap<>();
        for (var c : onDisk) assertNull(names.put((String) c.get("id"), c.get("name")), at + ": an id twice");
        for (var e : answered.entrySet())
            assertTrue(names.containsKey(e.getKey()) && e.getValue().contains(names.get(e.getKey())),
                    at + ": " + e.getKey() + " is " + names.get(e.getKey()) + " in the file, answered " + e.getValue());
        // and an app that registered through one server alone is in the file as that server holds it: its last 200
        for (var r : registries)
            for (var c : r.list())
                if (((String) c.get("id")).startsWith("org.example.s"))
                    assertEquals(c.get("name"), names.get((String) c.get("id")), at + ": " + c.get("id"));
        // I5: at most 256, each passing the checks, as a server starting on it finds
        assertTrue(onDisk.size() <= ClientRegistry.MAX_CLIENTS, at);
        List<String> startLog = new ArrayList<>();
        assertEquals(onDisk.size(), new ClientRegistry(file, clock, startLog::add).list().size(), at);
        assertEquals(List.of(), startLog, at);
        // nothing written but the file and its lock, no temporary file left
        try (var files = Files.list(file.getParent())) {
            assertEquals(Set.of(ClientRegistry.FILE, ClientRegistry.FILE + ".lock"),
                    files.map(f -> f.getFileName().toString()).collect(java.util.stream.Collectors.toSet()), at);
        }
        try (var files = Files.list(roundDir)) { assertEquals(List.of(file.getParent()), files.toList(), at); }
        return failedRuns;
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> clients(Path file) throws IOException {
        return (List<Map<String, Object>>) ((Map<String, Object>) org.fornax4j.Json.parse(Files.readString(file)))
                .get("clients");
    }

    /** Puts {@code what} at the lock path ("fifo", "folder", or "none"), while no save of this JVM is under way. */
    static void lockPath(ReentrantReadWriteLock swap, Path lock, String what) throws Exception {
        swap.writeLock().lock();
        try {
            Files.deleteIfExists(lock);
            switch (what) {
                case "fifo" -> assertEquals(0, new ProcessBuilder("mkfifo", lock.toString()).inheritIO().start().waitFor());
                case "folder" -> Files.createDirectory(lock);
                default -> { }
            }
        } finally {
            swap.writeLock().unlock();
        }
    }
}
