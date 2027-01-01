package org.fornax4j.api;

import com.sun.net.httpserver.HttpServer;
import org.fornax4j.api.SharedServer.Environment;
import org.fornax4j.api.internal.AccountHome;
import org.fornax4j.api.internal.ServerLock;
import org.fornax4j.api.SharedServer.Options;
import org.fornax4j.api.SharedServerException.IncompatibleServer;
import org.fornax4j.api.SharedServerException.NotInstalled;
import org.fornax4j.api.SharedServerException.NotRunning;
import org.fornax4j.api.SharedServerException.ServerStartFailed;
import org.fornax4j.api.SharedServerException.StartTimedOut;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link SharedServer#connect}, with no real server: a stand-in for a running one (a {@code server.json} naming this
 * JVM's pid, and an HTTP server that attests for its token and answers {@code /v1/info} as told), and stand-in
 * launchers, shell scripts that say what they were run with, put the file in place or not, and exit with the code
 * {@code fornax server --detach} would. fornax-cli's SharedServerLaunchTest runs the real one.
 */
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "the stand-in launchers are shell scripts")
class SharedServerTest {
    @TempDir Path tmp;
    HttpServer server;
    int port;
    /** What the stand-in's /v1/info says: a version, or null for a 404, as a server from before #1187. */
    volatile String infoVersion = "0.4.5";
    /**
     * How long the stand-in takes over each {@code /v1/info} before it answers: a server busy enough to miss the
     * version's check ({@link SharedServer#INFO_TIMEOUT}).
     */
    volatile long infoDelayMillis;
    /**
     * How many {@code /health} the stand-in answers late, past discovery's token check
     * ({@link ServerDiscovery#HEALTH_TIMEOUT}), as a server busy loading a model does, before it answers in time.
     */
    final java.util.concurrent.atomic.AtomicInteger slowHealth = new java.util.concurrent.atomic.AtomicInteger();
    /** How late a slow {@code /health} is answered: past discovery's 2 seconds. */
    static final long SLOW_HEALTH_MILLIS = ServerDiscovery.HEALTH_TIMEOUT.toMillis() + 500;
    /** How many {@code /v1/models} the stand-in refuses (401) before it answers, as for a token it no longer takes. */
    final java.util.concurrent.atomic.AtomicInteger refuseModels = new java.util.concurrent.atomic.AtomicInteger();
    /** Each request the stand-in had, as "path Authorization". */
    final List<String> requests = new CopyOnWriteArrayList<>();
    /** Each request the stand-in had, as "path Fornax4j-Client", the header's values joined by a comma (null for none). */
    final List<String> labels = new CopyOnWriteArrayList<>();
    /** The bodies of the stand-in's {@code POST /v1/clients}. */
    final List<String> registrations = new CopyOnWriteArrayList<>();
    /** What the stand-in answers {@code POST /v1/clients}: 404 by default, as a server from before registration (#1450). */
    volatile int clientsStatus = 404;

    static final String TOKEN = ServerDiscoveryTest.TOKEN;

    @BeforeEach void serve() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            requests.add(path + " " + ex.getRequestHeaders().getFirst("Authorization"));
            var label = ex.getRequestHeaders().get("Fornax4j-Client");
            labels.add(path + " " + (label == null ? null : String.join(",", label)));
            if (path.equals("/v1/clients"))
                registrations.add(ex.getRequestMethod() + " " + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            long delay = path.equals("/health")
                    ? (slowHealth.getAndUpdate(n -> Math.max(0, n - 1)) > 0 ? SLOW_HEALTH_MILLIS : 0)
                    : path.equals("/v1/info") ? infoDelayMillis : 0;
            if (delay > 0) try { Thread.sleep(delay); } catch (InterruptedException e) { return; }
            String challenge = ex.getRequestHeaders().getFirst("X-Desk-Challenge");
            if (path.equals("/health") && challenge != null && challenge.length() > 23) {
                String nonce = challenge.substring(0, 22);
                if (ServerDiscoveryTest.mac(TOKEN, "fornax-challenge.v1.", nonce).equals(challenge.substring(23)))
                    ex.getResponseHeaders().set("X-Desk-Attestation", ServerDiscoveryTest.mac(TOKEN, "fornax-attest.v1.", nonce));
            }
            String body = null;
            int status = 200;
            if (path.equals("/v1/info")) {
                if (infoVersion == null) status = 404;
                else body = "{\"version\": \"" + infoVersion + "\", \"line\": null, \"plugins\": [], \"installed\": \"unknown\"}";
            } else if (path.equals("/v1/clients")) {
                status = clientsStatus;
                if (status == 200) body = "{\"id\": \"org.example.app\"}";
            } else if (path.equals("/v1/models") && refuseModels.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                status = 401;
            } else if (path.equals("/v1/models")) {
                body = "{\"object\": \"list\", \"data\": []}";
            } else if (!path.equals("/health")) {
                status = 404;
            }
            byte[] b = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
            if (b.length > 0) try (var out = ex.getResponseBody()) { out.write(b); }
            ex.close();
        });
        server.start();
        port = server.getAddress().getPort();
        Files.createDirectories(hostDir(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    @AfterEach void stop() { server.stop(0); }

    Path data() { return tmp.resolve("data"); }

    Path hostDir() { return ServerDiscovery.hostDir(data()); }

    Path home() { return tmp.resolve("home"); }

    /** The stand-in server's discovery file, as a server writes it: this JVM's pid, which is alive. */
    String discoveryFile() {
        return ServerDiscoveryTest.file("http://127.0.0.1:" + port, port, ProcessHandle.current().pid(), "");
    }

    /** Puts the stand-in's discovery file in place, as a server that runs already would have. */
    void running() throws IOException { ServerDiscoveryTest.ownerOnly(ServerDiscovery.file(data()), discoveryFile()); }

    /** A machine with only {@code vars}, and a home of its own under tmp, so no real install is found. */
    Environment env(Map<String, String> vars) {
        Map<String, String> all = new HashMap<>(Map.of("PATH", "/usr/bin:/bin"));
        all.putAll(vars);
        return new Environment(all, System.getProperty("os.name"), home().toString(), machineConfig());
    }

    /** The machine's config folder, under tmp: never /etc/fornax4j. */
    Path machineConfig() { return tmp.resolve("etc/fornax4j"); }

    /** The shared server's data directory for the account whose home is {@link #home}, with no config. */
    Path sharedData() { return ServerDiscovery.defaultDataDir(System.getProperty("os.name"), n -> null, home().toString()); }

    /**
     * An app with a home and a Hugging Face cache of its own (a sandbox, a per-app {@code HOME}), and the other
     * variables that once moved the shared server's places: none of them is the account's.
     */
    Map<String, String> sandboxed() {
        Path box = tmp.resolve("sandbox");
        return Map.of("HOME", box.toString(), "HF_HOME", box.resolve("hf").toString(), "HF_HUB_CACHE",
                box.resolve("hub").toString(), "XDG_DATA_HOME", box.resolve("data").toString(), "XDG_CACHE_HOME",
                box.resolve("cache").toString(), "LOCALAPPDATA", box.resolve("local").toString(),
                "HF_ENDPOINT", "https://mirror.example", "HF_HUB_OFFLINE", "1", "FORNAX_MODEL_DIRS",
                box.resolve("comfy").toString());
    }

    static List<String> launcherEnv(Path launcher) throws IOException {
        return Files.readAllLines(Path.of(launcher + ".env"));
    }

    Environment env() { return env(Map.of()); }

    Options.Builder options() {
        return Options.builder().dataDir(data()).timeout(Duration.ofSeconds(10)).clientVersion(null);
    }

    /**
     * A stand-in launcher at {@code path}: records its arguments in {@code path.args}, its environment in
     * {@code path.env} and its pid in {@code path.pid}, then runs {@code body}.
     */
    Path launcher(Path path, String body) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, "#!/bin/sh\n"
                + "echo \"$@\" > '" + path + ".args'\n"
                + "env > '" + path + ".env'\n"
                + "echo $$ > '" + path + ".pid'\n"
                + body + "\n");
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        return path;
    }

    Path launcher(String body) throws IOException { return launcher(tmp.resolve("bin/fornax"), body); }

    /** A body that puts the stand-in's discovery file in place, as a server that starts does, and says so. */
    String serves(int code) throws IOException {
        Path prepared = ServerDiscoveryTest.ownerOnly(tmp.resolve("prepared.json"), discoveryFile());
        Path file = ServerDiscovery.file(data());
        return "cp '" + prepared + "' '" + file + ".tmp' && chmod 600 '" + file + ".tmp' && mv '" + file + ".tmp' '"
                + file + "'\n"
                + "echo http://127.0.0.1:" + port + "/v1\n"
                + "echo pid " + ProcessHandle.current().pid() + "\n"
                + "exit " + code;
    }

    static boolean ran(Path launcher) { return Files.exists(Path.of(launcher + ".args")); }

    static String args(Path launcher) throws IOException { return Files.readString(Path.of(launcher + ".args")).strip(); }

    // ---- a server running already ----

    @Test void aRunningServerIsJoinedWithoutStartingOne() throws Exception {
        running();
        Path l = launcher(serves(0));
        var s = SharedServer.connect(options().serverCommand(l).build(), env());
        assertEquals(port, s.port());
        assertEquals(ProcessHandle.current().pid(), s.pid());
        assertFalse(ran(l), "nothing started");
    }

    /** Its version comes from /v1/info, asked with its token, which /health, the attestation, is never sent. */
    @Test void itsVersionIsAskedOfTheServerWithItsToken() throws Exception {
        running();
        infoVersion = "0.4.9";
        var s = SharedServer.connect(options().clientVersion("0.4.7").build(), env());
        assertEquals(port, s.port());
        assertTrue(requests.contains("/v1/info Bearer " + TOKEN), requests.toString());
        assertTrue(requests.stream().filter(r -> r.startsWith("/health")).allMatch(r -> r.endsWith(" null")),
                "the token never goes to an unattested server: " + requests);
        assertTrue(requests.indexOf("/v1/info Bearer " + TOKEN) > 0, "after the attestation");
    }

    @Test void anIncompatibleServerIsRefusedSayingWhatWasFoundAndWanted() throws Exception {
        running();
        infoVersion = "0.5.0";
        var e = assertThrows(IncompatibleServer.class,
                () -> SharedServer.connect(options().clientVersion("0.4.7").build(), env()));
        assertEquals("0.5.0", e.found());
        assertEquals("[0.4.7,0.5)", e.wanted());
        assertEquals(ProcessHandle.current().pid(), e.pid());
        assertTrue(e.getMessage().contains("0.5.0") && e.getMessage().contains("[0.4.7,0.5)"), e.getMessage());
        assertFalse(e.getMessage().contains(TOKEN));
        // an older one on the line too
        infoVersion = "0.4.6";
        assertThrows(IncompatibleServer.class, () -> SharedServer.connect(options().clientVersion("0.4.7").build(), env()));
        // and a range asked for in its place
        assertEquals(port, SharedServer.connect(options().clientVersion("0.4.7").versions("0.4").build(), env()).port());
        infoVersion = "0.5.0";
        assertEquals(port, SharedServer.connect(options().versions("[0.4,0.6)").build(), env()).port());
        var dev = assertThrows(IncompatibleServer.class, () -> {
            infoVersion = "dev";
            SharedServer.connect(options().versions("0.4").build(), env());
        });
        assertEquals("dev", dev.found(), "a build from source is in * alone");
    }

    /** A server from before /v1/info answers it 404: the version in its server.json (0.4.5) is taken. */
    @Test void aServerWithoutInfoIsCheckedByItsDiscoveryFile() throws Exception {
        running();
        infoVersion = null;
        assertEquals(port, SharedServer.connect(options().clientVersion("0.4.5").build(), env()).port());
        var e = assertThrows(IncompatibleServer.class,
                () -> SharedServer.connect(options().clientVersion("0.4.6").build(), env()));
        assertEquals("0.4.5", e.found(), "the file's version");
    }

    /** A client with no version (classes outside a jar) checks none, so doesn't even ask. */
    @Test void aClientWithNoVersionChecksNone() throws Exception {
        running();
        infoVersion = "9.0.0";
        assertEquals(port, SharedServer.connect(options().build(), env()).port());
        assertTrue(requests.stream().noneMatch(r -> r.startsWith("/v1/info")), requests.toString());
        assertEquals("*", Options.builder().clientVersion(null).build().range().toString());
    }

    // ---- start(false) ----

    @Test void startFalseFindsOnly() throws Exception {
        Path l = launcher(serves(0));
        var e = assertThrows(NotRunning.class,
                () -> SharedServer.connect(options().serverCommand(l).start(false).build(), env()));
        assertEquals(data().toAbsolutePath().toString(), e.dataDir());
        assertFalse(ran(l));
        running();
        assertEquals(port, SharedServer.connect(options().start(false).build(), env()).port());
    }

    // ---- starting one: the exit codes ----

    /** Exit 0: the server the data directory then attests, with the arguments and environment it was run with. */
    @Test void exit0IsTheServerFoundAgain() throws Exception {
        Path l = launcher(serves(0));
        var e = env(Map.of("KEEP", "1", "JAVA_TOOL_OPTIONS", "-Dx=1", "_JAVA_OPTIONS", "-Dy=1",
                "JDK_JAVA_OPTIONS", "-Dz=1", "FORNAX_API_KEY", "fxk_someone", "FORNAX_KEYS_FILE", "/k"));
        var s = SharedServer.connect(options().serverCommand(l).build(), e);
        assertEquals(port, s.port());
        String args = args(l);
        assertTrue(args.matches("server --detach --wait (9|10) --data-dir " + java.util.regex.Pattern.quote(
                data().toAbsolutePath().toString())), args);
        List<String> childEnv = Files.readAllLines(Path.of(l + ".env"));
        assertTrue(childEnv.contains("KEEP=1"), childEnv.toString());
        // named here rather than read from CLEARED, so that one dropped from it is caught
        for (String cleared : List.of("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "FORNAX_API_KEY",
                "FORNAX_KEYS_FILE"))
            assertTrue(childEnv.stream().noneMatch(v -> v.startsWith(cleared + "=")), cleared + " " + childEnv);
    }

    /**
     * The data directory is always passed as --data-dir, one the app didn't name too: a launcher from before #1261
     * would otherwise resolve the old XDG location (XDG_DATA_HOME, or on Windows LOCALAPPDATA) for the shared server.
     * A --detach given the shared one is still plain, which an installed unit serves (DetachRouteTest).
     */
    @Test void theDataDirIsAlwaysPassed() throws Exception {
        Path l = launcher("exit 1");
        var e = env(Map.of(ServerDiscovery.DATA_DIR_ENV, data().toString()));
        assertThrows(ServerStartFailed.class, () -> SharedServer.connect(
                Options.builder().clientVersion(null).serverCommand(l).build(), e));
        assertTrue(args(l).matches("server --detach --wait (29|30) --data-dir "
                + java.util.regex.Pattern.quote(data().toAbsolutePath().toString())), args(l));
        assertTrue(Files.readAllLines(Path.of(l + ".env")).contains(ServerDiscovery.DATA_DIR_ENV + "=" + data()));
    }

    // ---- the shared server's places are the account's (#1261) ----

    /**
     * An app with a home and a cache of its own starts the shared server for the account's data directory, and gives
     * the launcher the account's cache, as HF_HOME, with nothing of the app's that would win over it.
     */
    @Test void aSandboxedAppStartsTheServerOnTheAccountsDataDirAndCache() throws Exception {
        Path l = launcher("exit 1");
        var e = env(sandboxed());
        var refused = assertThrows(NotRunning.class, () -> SharedServer.connect(
                Options.builder().clientVersion(null).serverCommand(l).start(false).build(), e));
        assertEquals(sharedData().toAbsolutePath().toString(), refused.dataDir(), "looked for in the account's");
        assertThrows(ServerStartFailed.class, () -> SharedServer.connect(
                Options.builder().clientVersion(null).serverCommand(l).build(), e));
        assertTrue(args(l).matches("server --detach --wait (29|30) --data-dir "
                + java.util.regex.Pattern.quote(sharedData().toAbsolutePath().toString())), args(l));
        List<String> childEnv = launcherEnv(l);
        assertTrue(childEnv.contains("HF_HOME=" + home().resolve(".cache/huggingface")), childEnv.toString());
        // nothing of the app's that would move its cache, its Hub or its model folders
        for (String v : List.of("HF_HUB_CACHE", "HF_ENDPOINT", "HF_HUB_OFFLINE", "FORNAX_MODEL_DIRS"))
            assertTrue(childEnv.stream().noneMatch(x -> x.startsWith(v + "=")), v + " " + childEnv);
        // HOME the account's, never the app's (#1276): the Vulkan loader finds drivers and implicit layers under it
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        assertTrue(childEnv.contains("HOME=" + (windows ? tmp.resolve("sandbox") : home())), childEnv.toString());
    }

    /**
     * The shared server's launcher is given only what the allowlist passes (#1261): nothing of the app's that picks
     * what it runs (FORNAX_JAVA, FORNAX_CLI_LIB, JAVA_OPTS, FORNAX_OPTS, FORNAX_SERVER_COMMAND) or moves its places;
     * what the app's environment says that the server ignores is said first, from the app's environment, once.
     */
    @Test void theSharedServersLauncherIsGivenTheAllowlistAndTheIgnoredAreSaid() throws Exception {
        Map<String, String> vars = new HashMap<>(sandboxed());
        Path appHome = tmp.resolve("app/fornax");   // with sets 0.4.8 kept there, which the server doesn't read
        Files.createDirectories(appHome.resolve("sets"));
        Files.writeString(appHome.resolve("sets/a.json"), "{}");
        vars.putAll(Map.of("FORNAX_JAVA", "/app/java", "FORNAX_CLI_LIB", "/app/lib", "JAVA_OPTS", "-Dapp=1",
                "FORNAX_OPTS", "-Dapp=2", "FORNAX_HOME", appHome.toString(), "PATH", "/usr/bin:/bin", "APP_SETTING", "1"));
        Path l = launcher("exit 1");
        assertThrows(ServerStartFailed.class, () -> SharedServer.connect(
                Options.builder().clientVersion(null).serverCommand(l).build(), env(vars)));
        List<String> childEnv = launcherEnv(l);
        for (String v : List.of("FORNAX_JAVA", "FORNAX_CLI_LIB", "JAVA_OPTS", "FORNAX_OPTS", "FORNAX_HOME",
                "XDG_DATA_HOME", "XDG_CACHE_HOME", "HF_HUB_CACHE", "APP_SETTING"))
            assertTrue(childEnv.stream().noneMatch(x -> x.startsWith(v + "=")), v + " " + childEnv);
        assertTrue(childEnv.contains("PATH=/usr/bin:/bin"), childEnv.toString());

        var shared = env(vars).locations();
        List<String> said = new ArrayList<>();
        var child = SharedServer.childEnvironment(vars, shared, SharedLocations.accountSets(home().toString()),
                null, () -> home().toString(), said::add);
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        // and the app's HOME, which the server isn't given on Linux and macOS (#1276), in the same one message
        String home = SharedLocations.ignoredHome(vars::get, System.getProperty("os.name"), () -> home().toString());
        assertEquals(windows, home == null, home);
        assertEquals(List.of(shared.ignoredVariables(vars::get, SharedLocations.accountSets(home().toString()))
                + (windows ? "" : "; " + home)), said);
        assertTrue(said.getFirst().contains("HF_HOME=" + tmp.resolve("sandbox/hf"))
                && said.getFirst().contains("FORNAX_HOME=" + appHome), said.toString());
        assertEquals(shared.modelCache().toString(), child.get("HF_HOME"));
        assertEquals(windows ? vars.get("HOME") : home().toString(), child.get("HOME"), "the account's (#1276)");
        said.clear();
        var own = SharedServer.childEnvironment(vars, null, null, null, () -> home().toString(), said::add);
        assertEquals(List.of(), said, "an app's own server ignores nothing of its environment");
        assertEquals(vars.get("HOME"), own.get("HOME"), "an app's own server has the app's HOME");

        // the app's GPU driver variables (#1276): not given to the server, and said in the same one message
        vars.put("VK_ICD_FILENAMES", "/app/icd.json");
        said.clear();
        child = SharedServer.childEnvironment(vars, shared, SharedLocations.accountSets(home().toString()), null,
                () -> home().toString(), said::add);
        assertFalse(child.containsKey("VK_ICD_FILENAMES"), child.toString());
        assertEquals(List.of(shared.ignoredVariables(vars::get, SharedLocations.accountSets(home().toString())) + "; "
                + shared.ignoredDriverVariables(vars::get, false) + (windows ? "" : "; " + home)), said);
        said.clear();
        SharedServer.childEnvironment(Map.of("VK_ICD_FILENAMES", "/app/icd.json"), shared, null, null,
                () -> home().toString(), said::add);
        assertEquals(List.of(shared.ignoredDriverVariables(Map.of("VK_ICD_FILENAMES", "/app/icd.json")::get, false)),
                said, "alone");
    }

    /**
     * A config's data-dir doesn't move the fine-tune sets (#1275; moving them is #1330): the launcher's are the
     * account's, as the server's are (FornaxHome.sharedSets), never the data-dir's sets folder. So a FORNAX_HOME naming
     * the account's folder is nothing to say, and sets in the data-dir's sets folder are said to be ignored.
     */
    @Test void aConfiguredDataDirDoesntMoveTheSets() throws Exception {
        String os = System.getProperty("os.name");
        Path account = SharedLocations.accountSets(os, home().toString()), srv = tmp.resolve("srv");
        Files.createDirectories(account);
        Files.writeString(account.resolve("a.json"), "{}");
        Path userConfig = SharedLocations.userConfigDir(os, home().toString());
        Files.createDirectories(userConfig);
        Files.writeString(userConfig.resolve(SharedLocations.FILE), "data-dir = " + srv + "\n");
        var e = env(Map.of("FORNAX_HOME", account.getParent().toString()));
        var shared = e.locations();
        assertEquals(srv, shared.dataDir(), "the config is read");
        Path sets = SharedServer.sets(e, shared);
        assertEquals(account, sets, "the account's, not the data-dir's");
        assertNull(shared.ignoredVariables(e.variables()::get, sets), "the launcher says nothing of the sets in use");

        Files.createDirectories(srv.resolve("sets"));
        Files.writeString(srv.resolve("sets/b.json"), "{}");
        var f = env(Map.of("FORNAX_HOME", srv.toString()));
        assertEquals(account, SharedServer.sets(f, f.locations()), "sets in the data-dir's folder don't move them");
        String said = f.locations().ignoredVariables(f.variables()::get, account);
        assertTrue(said.contains("ignoring the fine-tune sets in " + srv.resolve("sets")), said);
    }

    /**
     * A launcher whose Java no installer wrote in (from before 0.4.9) is given the app's JAVA_HOME, where it finds its
     * Java; one with its Java written in isn't (#1261).
     */
    @Test void onlyALauncherWithNoJavaWrittenInIsGivenTheAppsJavaHome() throws Exception {
        Map<String, String> vars = new HashMap<>(sandboxed());
        vars.put("JAVA_HOME", "/app/jdk");
        Path old = launcher("FORNAX_DEFAULT_JAVA='@FORNAX_JAVA@'\nexit 1");
        assertThrows(ServerStartFailed.class, () -> SharedServer.connect(
                Options.builder().clientVersion(null).serverCommand(old).build(), env(vars)));
        assertTrue(launcherEnv(old).contains("JAVA_HOME=/app/jdk"), launcherEnv(old).toString());
        Path rendered = launcher(tmp.resolve("rendered/fornax"), "FORNAX_DEFAULT_JAVA='/opt/jdk/bin/java'\nexit 1");
        assertThrows(ServerStartFailed.class, () -> SharedServer.connect(
                Options.builder().clientVersion(null).serverCommand(rendered).build(), env(vars)));
        assertTrue(launcherEnv(rendered).stream().noneMatch(x -> x.startsWith("JAVA_HOME=")),
                launcherEnv(rendered).toString());
    }

    /** The server running for the account's data directory is the one an app joins, whatever its own home says. */
    @Test void aSandboxedAppJoinsTheAccountsServer() throws Exception {
        Files.createDirectories(ServerDiscovery.hostDir(sharedData()),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        ServerDiscoveryTest.ownerOnly(ServerDiscovery.file(sharedData()), discoveryFile());
        Path l = launcher("exit 1");
        var s = SharedServer.connect(Options.builder().clientVersion(null).serverCommand(l).build(), env(sandboxed()));
        assertEquals(port, s.port());
        assertFalse(ran(l), "nothing started");
    }

    /** The machine's config moves both, for every app; the launcher is given its cache. */
    @Test void theMachinesConfigNamesThePlaces() throws Exception {
        Files.createDirectories(machineConfig());
        Path data = tmp.resolve("srv/data"), cache = tmp.resolve("srv/models");
        Files.writeString(machineConfig().resolve(SharedLocations.FILE), "data-dir = " + data + "\nmodel-cache = " + cache + "\n");
        Path l = launcher("exit 1");
        var e = env(sandboxed());
        var refused = assertThrows(NotRunning.class, () -> SharedServer.connect(
                Options.builder().clientVersion(null).serverCommand(l).start(false).build(), e));
        assertEquals(data.toString(), refused.dataDir());
        assertThrows(ServerStartFailed.class, () -> SharedServer.connect(
                Options.builder().clientVersion(null).serverCommand(l).build(), e));
        assertTrue(launcherEnv(l).contains("HF_HOME=" + cache), launcherEnv(l).toString());
    }

    /**
     * The configured model-dirs reach the launcher as FORNAX_MODEL_DIRS, in place of the app's: an installed launcher
     * from before model-dirs, which reads only that, still starts the shared server with the configured folders.
     */
    @Test void theConfiguredModelDirsReachTheLauncherAsFornaxModelDirs() throws Exception {
        Files.createDirectories(machineConfig());
        Path comfy = tmp.resolve("srv/comfy"), more = tmp.resolve("srv/more");
        Files.writeString(machineConfig().resolve(SharedLocations.FILE), "model-dirs = " + comfy + ":" + more + "\n");
        Path l = launcher("exit 1");
        assertThrows(ServerStartFailed.class, () -> SharedServer.connect(
                Options.builder().clientVersion(null).serverCommand(l).build(), env(sandboxed())));
        List<String> childEnv = launcherEnv(l);
        assertTrue(childEnv.contains("FORNAX_MODEL_DIRS=" + comfy + ":" + more), childEnv.toString());
        assertEquals(1, childEnv.stream().filter(x -> x.startsWith("FORNAX_MODEL_DIRS=")).count(), childEnv.toString());
    }

    /** A malformed config is a failure that names it, never a quiet fall back to the default. */
    @Test void aMalformedConfigFailsTheConnect() throws Exception {
        Files.createDirectories(machineConfig());
        Files.writeString(machineConfig().resolve(SharedLocations.FILE), "model_cache = /x\n");
        Path l = launcher("exit 1");
        var x = assertThrows(IllegalStateException.class, () -> SharedServer.connect(
                Options.builder().clientVersion(null).serverCommand(l).build(), env()));
        assertTrue(x.getMessage().contains(machineConfig().resolve(SharedLocations.FILE)
                + " at line 1 has the key model_cache"), x.getMessage());
        assertFalse(ran(l));
    }

    /**
     * A config that isn't taken fails only where the data directory could be the shared one: an app's own, named,
     * starts as its own, its cache the app's, with a warning logged.
     */
    @Test void aMalformedConfigDoesntStopAnAppsOwnServer() throws Exception {
        Files.createDirectories(machineConfig());
        Files.writeString(machineConfig().resolve(SharedLocations.FILE), "model_cache = /x\n");
        Path l = launcher("exit 1");
        assertThrows(ServerStartFailed.class, () -> SharedServer.connect(options().serverCommand(l).build(),
                env(sandboxed())));
        assertTrue(launcherEnv(l).contains("HF_HOME=" + tmp.resolve("sandbox/hf")), launcherEnv(l).toString());
        // and FORNAX_DATA_DIR, a server of its own for that environment, the same
        Map<String, String> vars = new HashMap<>(sandboxed());
        vars.put(ServerDiscovery.DATA_DIR_ENV, data().toString());
        assertThrows(ServerStartFailed.class, () -> SharedServer.connect(
                Options.builder().clientVersion(null).serverCommand(l).build(), env(vars)));
        assertTrue(launcherEnv(l).contains("HF_HUB_CACHE=" + tmp.resolve("sandbox/hub")), launcherEnv(l).toString());
    }

    /**
     * So does an account whose home the OS can't give (a container's uid with no passwd entry): an app's own data
     * directory, named, starts as its own.
     */
    @Test void anUnknownAccountHomeDoesntStopAnAppsOwnServer() {
        var unknown = new Environment(Map.of(), System.getProperty("os.name"), () -> {
            throw new AccountHome.Unknown("can't find this account's home directory from the OS's record of this "
                    + "account: there is no passwd entry for uid 1234", null);
        }, this::machineConfig);
        assertNull(SharedServer.sharedFor(options().build(), unknown, data()), "named: the app's own");
        assertThrows(IllegalStateException.class, () -> SharedServer.sharedFor(
                Options.builder().clientVersion(null).build(), unknown, data()), "unnamed: could be the shared one");
    }

    /** An app's own data directory is another server, of the app's own: its cache is the app's environment's. */
    @Test void anAppsOwnDataDirKeepsItsOwnCache() throws Exception {
        Path l = launcher("exit 1");
        assertThrows(ServerStartFailed.class, () -> SharedServer.connect(options().serverCommand(l).build(),
                env(sandboxed())));
        List<String> childEnv = launcherEnv(l);
        assertTrue(childEnv.contains("HF_HOME=" + tmp.resolve("sandbox/hf")), childEnv.toString());
        assertTrue(childEnv.contains("HF_HUB_CACHE=" + tmp.resolve("sandbox/hub")), childEnv.toString());
        // and its Hub, offline setting and model folders
        assertTrue(childEnv.containsAll(List.of("HF_ENDPOINT=https://mirror.example", "HF_HUB_OFFLINE=1",
                "FORNAX_MODEL_DIRS=" + tmp.resolve("sandbox/comfy"))), childEnv.toString());
    }

    /** What the launcher printed isn't trusted: exit 0 with nothing in the data directory is a failure. */
    @Test void exit0WithNoServerFoundFails() throws Exception {
        Path l = launcher("echo http://127.0.0.1:" + port + "/v1; echo pid 1; exit 0");
        var e = assertThrows(ServerStartFailed.class,
                () -> SharedServer.connect(options().serverCommand(l).timeout(Duration.ofMillis(500)).build(), env()));
        assertEquals(0, e.exitCode());
        assertTrue(e.getMessage().contains("no server answers"), e.getMessage());
    }

    /** Exit 3: another start won the race, and its server is joined. */
    @Test void exit3JoinsTheServerThatWonTheRace() throws Exception {
        Path l = launcher(serves(3).replace("echo http", "echo >&2 fornax server: a Fornax4j server is already "
                + "running; echo http"));
        assertEquals(port, SharedServer.connect(options().serverCommand(l).build(), env()).port());
        // and one that never appears is waited for until the timeout
        Files.delete(ServerDiscovery.file(data()));
        Path lost = launcher(tmp.resolve("lost/fornax"), "exit 3");
        assertThrows(StartTimedOut.class, () -> SharedServer.connect(
                options().serverCommand(lost).timeout(Duration.ofMillis(500)).build(), env()));
    }

    // ---- a server running, but too busy to answer in time (#1215) ----

    /**
     * Holds the data directory's lock, as a running server does, until the returned channel is closed: in this JVM,
     * which {@link ServerLock#held} sees as held without letting it go (fornax-cli's DetachTest has it held by another
     * process).
     */
    java.nio.channels.FileChannel holdLock() throws IOException {
        var ch = java.nio.channels.FileChannel.open(ServerLock.file(data()), java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE);
        ch.lock();
        return ch;
    }

    /** That no request to the stand-in carried a token: nothing is sent it before it has proved itself. */
    void noTokenSent() {
        for (String r : requests) assertTrue(r.endsWith(" null"), "the token went with " + r + ": " + requests);
    }

    /**
     * A server running for the data directory, its process alive and holding the data directory's lock, that is too
     * busy to prove its token within {@link ServerDiscovery#HEALTH_TIMEOUT}: looked for again, rather than taken for
     * none, and joined once it answers in time. No launcher is run, as a second server would only wait on the lock.
     */
    @SuppressWarnings("try")   // the lock is held for the block, not used in it
    @Test void aBusyServerIsWaitedForAndJoinedOnceItAnswersWithoutStartingOne() throws Exception {
        running();
        slowHealth.set(1);
        Path l = launcher(serves(0));
        try (var lock = holdLock()) {
            var s = SharedServer.connect(options().serverCommand(l).build(), env());
            assertEquals(port, s.port());
            assertEquals(ProcessHandle.current().pid(), s.pid());
        }
        assertFalse(ran(l), "a busy server is no reason to start one");
        assertEquals(List.of("/health null", "/health null"), requests, "looked for again, never sent the token");
    }

    /**
     * The same server, still busy when the timeout passes: a ServerBusy naming it, not a StartTimedOut, as it was
     * running all along; nothing started, and its server.json left as it was.
     */
    @SuppressWarnings("try")   // the lock is held for the block, not used in it
    @Test void aServerBusyUntilTheTimeoutIsServerBusy() throws Exception {
        running();
        slowHealth.set(Integer.MAX_VALUE);
        Path l = launcher(serves(0));
        SharedServerException.ServerBusy e;
        try (var lock = holdLock()) {
            e = assertThrows(SharedServerException.ServerBusy.class, () -> SharedServer.connect(
                    options().serverCommand(l).timeout(Duration.ofMillis(500)).build(), env()));
        }
        assertFalse(ran(l));
        assertEquals(URI.create("http://127.0.0.1:" + port), e.url());
        assertEquals(ProcessHandle.current().pid(), e.pid());
        assertEquals(Duration.ofMillis(500), e.timeout());
        assertTrue(e.getMessage().contains("is busy"), e.getMessage());
        assertFalse(e.getMessage().contains(TOKEN), e.getMessage());
        noTokenSent();
        assertEquals(discoveryFile(), Files.readString(ServerDiscovery.file(data())), "its server.json is left alone");
    }

    /** start(false) waits for a busy server too, as it is running: a ServerBusy, not a NotRunning. */
    @SuppressWarnings("try")   // the lock is held for the block, not used in it
    @Test void startFalseWaitsForABusyServerToo() throws Exception {
        running();
        slowHealth.set(Integer.MAX_VALUE);
        try (var lock = holdLock()) {
            assertThrows(SharedServerException.ServerBusy.class, () -> SharedServer.connect(
                    options().start(false).timeout(Duration.ofMillis(500)).build(), env()));
            slowHealth.set(1);
            assertEquals(port, SharedServer.connect(options().start(false).build(), env()).port());
        }
    }

    /**
     * Several apps connecting at once to a busy server each wait for it, and join it once it answers: none runs a
     * launcher, so no JVM is started for a second server that couldn't serve.
     */
    @SuppressWarnings("try")   // the lock is held for the block, not used in it
    @Test void connectsAtOnceToABusyServerAllJoinItAndStartNone() throws Exception {
        running();
        int apps = 3;
        slowHealth.set(apps);   // each one's first look is too late
        Path l = launcher(serves(0));
        try (var lock = holdLock(); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<ServerDiscovery.RunningServer>> joined = new ArrayList<>();
            for (int i = 0; i < apps; i++)
                joined.add(pool.submit(() -> {
                    start.await();
                    return SharedServer.connect(options().serverCommand(l).build(), env());
                }));
            start.countDown();
            for (var j : joined) assertEquals(port, j.get(30, java.util.concurrent.TimeUnit.SECONDS).port());
        }
        assertFalse(ran(l), "no launcher run for a busy server");
        noTokenSent();
    }

    /**
     * A server.json a crash left, naming a process that is gone, beside a lock file nobody holds: no server, busy or
     * not, so one is started.
     */
    @Test void aDeadServersFileAndAStaleLockStartOne() throws Exception {
        Process gone = new ProcessBuilder("true").start();
        gone.waitFor();
        ServerDiscoveryTest.ownerOnly(ServerDiscovery.file(data()),
                ServerDiscoveryTest.file("http://127.0.0.1:" + port, port, gone.pid(), ""));
        holdLock().close();   // the lock file is there, held by none, as a crash leaves it
        assertTrue(Files.exists(ServerLock.file(data())));
        Path l = launcher(serves(0));
        assertEquals(port, SharedServer.connect(options().serverCommand(l).build(), env()).port());
        assertTrue(ran(l), "the dead server's file is passed over, and a server started");
    }

    /**
     * A server.json naming a live process that isn't the server (a crashed server's pid given to another process), the
     * lock held by none: as before, it can't prove the file's token, so it is passed over and a server started, and
     * it is never sent the token. Liveness is the pid's alone ({@link ServerDiscovery#alive}); the challenge tells the
     * process apart.
     */
    @Test void aLiveProcessThatIsntTheServerWithTheLockFreeStartsOne() throws Exception {
        Process other = new ProcessBuilder("sleep", "60").start();
        try {
            // the stand-in on its port answers for another token, as another program, or another run, would
            ServerDiscoveryTest.ownerOnly(ServerDiscovery.file(data()), ServerDiscoveryTest.file(
                    "http://127.0.0.1:" + port, port, other.pid(), "").replace(TOKEN, TOKEN.replace('k', 'q')));
            holdLock().close();
            Path l = launcher(serves(0));
            assertEquals(ProcessHandle.current().pid(),
                    SharedServer.connect(options().serverCommand(l).build(), env()).pid());
            assertTrue(ran(l));
            noTokenSent();
        } finally {
            other.destroyForcibly().waitFor();
        }
    }

    /**
     * A launcher that exits 3, its race lost to a server that takes the lock once the launcher has run, then stays too
     * busy to answer until the timeout: a ServerBusy, as that server runs, rather than a StartTimedOut saying one is
     * still starting.
     */
    @Test void exit3ToAServerThatStaysBusyIsServerBusy() throws Exception {
        slowHealth.set(Integer.MAX_VALUE);
        Path taken = tmp.resolve("taken");
        // it waits (up to 10 s) for the lock to be taken before it puts server.json in place and says exit 3
        Path l = launcher("i=0; while [ ! -e '" + taken + "' ] && [ $i -lt 200 ]; do sleep 0.05; i=$((i+1)); done\n"
                + serves(3));
        var lock = new java.util.concurrent.CompletableFuture<java.nio.channels.FileChannel>();
        Thread.ofVirtual().start(() -> {
            try {
                while (!ran(l)) Thread.sleep(10);
                lock.complete(holdLock());
                Files.createFile(taken);
            } catch (Exception e) {
                lock.completeExceptionally(e);
            }
        });
        try {
            var e = assertThrows(SharedServerException.ServerBusy.class, () -> SharedServer.connect(
                    options().serverCommand(l).timeout(Duration.ofMillis(500)).build(), env()));
            assertEquals(port, e.url().getPort());
        } finally {
            lock.get(30, java.util.concurrent.TimeUnit.SECONDS).close();
        }
        assertTrue(ran(l), "no server.json nor lock at first: none was running, so the launcher ran");
        noTokenSent();
    }

    /**
     * A server starting, holding the data directory's lock with no server.json yet: waited for and joined once it
     * serves, rather than a launcher run, whose server would only wait on the lock, then exit 3.
     */
    @SuppressWarnings("try")   // the lock is held for the block, not used in it
    @Test void aServerStartingWithTheLockHeldIsWaitedForAndJoinedWithoutStartingOne() throws Exception {
        Path l = launcher(serves(0));
        try (var lock = holdLock()) {
            var serves = Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(300);
                    running();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            var s = SharedServer.connect(options().serverCommand(l).build(), env());
            serves.join();
            assertEquals(port, s.port());
        }
        assertFalse(ran(l), "a server starting is no reason to start another");
        noTokenSent();
    }

    /**
     * A server holding the lock that lets it go without serving, 3 s into a 10 s timeout: the launcher then run is
     * told what is left of the timeout (7 s at most), not a whole one more, so the wait for the lock and the launcher's
     * are one. Timed from just before connect is called, its options built first, so the launcher can be told at most
     * 7 s and a part, said as 8; a whole timeout of its own would be 10.
     */
    @Test void aLockLetGoWithoutServingLeavesTheLauncherOnlyWhatIsLeft() throws Exception {
        Path l = launcher(serves(0));
        var o = options().serverCommand(l).timeout(Duration.ofSeconds(10)).build();
        var lock = holdLock();
        long t0 = System.nanoTime();
        var letGo = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(Duration.ofNanos(Math.max(0, t0 + Duration.ofSeconds(3).toNanos() - System.nanoTime())));
                lock.close();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        try {
            assertEquals(port, SharedServer.connect(o, env()).port());
        } finally {
            letGo.join();
            lock.close();
        }
        var wait = java.util.regex.Pattern.compile("server --detach --wait (\\d+) .*").matcher(args(l));
        assertTrue(wait.matches(), args(l));
        assertTrue(Integer.parseInt(wait.group(1)) <= 8, "the launcher's wait is what is left: " + args(l));
    }

    /**
     * A server still starting when the timeout passes, holding the lock with no server.json, or one a crash left that
     * names a process gone: a StartTimedOut naming the lock, start(false)'s too, and no launcher run.
     */
    @SuppressWarnings("try")   // the lock is held for the block, not used in it
    @Test void aServerStillStartingAtTheTimeoutIsStartTimedOutAndNoneStarted() throws Exception {
        Process gone = new ProcessBuilder("true").start();
        gone.waitFor();
        Path l = launcher(serves(0));
        Duration t = Duration.ofMillis(300);
        try (var lock = holdLock()) {
            var e = assertThrows(StartTimedOut.class, () -> SharedServer.connect(
                    options().serverCommand(l).timeout(t).build(), env()));
            assertTrue(e.output().contains(ServerLock.file(data()).toString()), e.output());
            assertThrows(StartTimedOut.class, () -> SharedServer.connect(options().start(false).timeout(t).build(),
                    env()));
            ServerDiscoveryTest.ownerOnly(ServerDiscovery.file(data()),
                    ServerDiscoveryTest.file("http://127.0.0.1:" + port, port, gone.pid(), ""));
            assertThrows(StartTimedOut.class, () -> SharedServer.connect(
                    options().serverCommand(l).timeout(t).build(), env()));
        }
        assertFalse(ran(l), "nothing started while a server holds the lock");
        noTokenSent();
    }

    /**
     * A server that proves its token in time but is too slow to say its version ({@link SharedServer#INFO_TIMEOUT},
     * or less with less of the timeout left): a SharedServerException that says so, and no launcher run, as one is
     * running.
     */
    @Test void aServerTooBusyToSayItsVersionFailsWithoutStartingOne() throws Exception {
        running();
        infoDelayMillis = 2500;
        Path l = launcher(serves(0));
        var e = assertThrows(SharedServerException.class, () -> SharedServer.connect(
                options().clientVersion("0.4.5").serverCommand(l).timeout(Duration.ofSeconds(1)).build(), env()));
        assertTrue(e.getMessage().startsWith("couldn't ask the Fornax4j server at http://127.0.0.1:" + port),
                e.getMessage());
        assertFalse(e.getMessage().contains(TOKEN), e.getMessage());
        assertFalse(ran(l));
    }

    @Test void exit4IsStartTimedOutWithWhatItSaid() throws Exception {
        Path l = launcher("echo >&2 'fornax server: the detached server (pid 4242) is still starting after 10 s'; exit 4");
        var e = assertThrows(StartTimedOut.class, () -> SharedServer.connect(options().serverCommand(l).build(), env()));
        assertEquals(Duration.ofSeconds(10), e.timeout());
        assertTrue(e.output().contains("(pid 4242) is still starting"), e.output());
    }

    /** Exit 1: the end of what it said on stderr, its last 20 lines, which hold the server's reason. */
    @Test void exit1IsServerStartFailedWithTheTailOfStderr() throws Exception {
        Path l = launcher("i=1; while [ $i -le 30 ]; do echo >&2 \"log line $i\"; i=$((i+1)); done; "
                + "echo 'not this'; exit 1");
        var e = assertThrows(ServerStartFailed.class, () -> SharedServer.connect(options().serverCommand(l).build(), env()));
        assertEquals(1, e.exitCode());
        assertEquals(l.toString(), e.launcher());
        List<String> lines = e.output().lines().toList();
        assertEquals(SharedServer.TAIL_LINES, lines.size(), e.output());
        assertEquals("log line 11", lines.get(0));
        assertEquals("log line 30", lines.get(lines.size() - 1));
        assertFalse(e.output().contains("not this"), "stdout isn't the failure's");
        assertTrue(e.getMessage().contains("exited before serving") && e.getMessage().endsWith("log line 30"),
                e.getMessage());
    }

    /** More than the 64 KiB of stderr kept: its end is kept, the lines before it dropped. */
    @Test void aLongStderrKeepsItsEnd() throws Exception {
        Path l = launcher("i=1; while [ $i -le 5000 ]; do echo >&2 \"a long log line, number $i\"; i=$((i+1)); done; "
                + "exit 1");
        var e = assertThrows(ServerStartFailed.class, () -> SharedServer.connect(options().serverCommand(l).build(), env()));
        List<String> lines = e.output().lines().toList();
        assertEquals(SharedServer.TAIL_LINES, lines.size(), e.output());
        assertEquals("a long log line, number 4981", lines.get(0));
        assertEquals("a long log line, number 5000", lines.get(lines.size() - 1));
    }

    /** Exit 2, a usage mistake, which connect never makes: likely a launcher from before --detach. */
    @Test void exit2IsAUsageMistakeSaidAsSuch() throws Exception {
        Path l = launcher("echo >&2 'fornax server: unknown option --detach'; exit 2");
        var e = assertThrows(ServerStartFailed.class, () -> SharedServer.connect(options().serverCommand(l).build(), env()));
        assertEquals(2, e.exitCode());
        assertTrue(e.getMessage().contains("usage mistake") && e.getMessage().contains("--detach"), e.getMessage());
        assertTrue(e.output().contains("unknown option"), e.output());
    }

    @Test void anyOtherCodeIsServerStartFailed() throws Exception {
        Path l = launcher("exit 7");
        var e = assertThrows(ServerStartFailed.class, () -> SharedServer.connect(options().serverCommand(l).build(), env()));
        assertEquals(7, e.exitCode());
        assertTrue(e.getMessage().contains("code 7"), e.getMessage());
    }

    /**
     * A launcher that doesn't exit is given up on after the timeout (and its grace), and killed. The grace is 2 s, so
     * that a slow runner has the stand-in's first lines written before it is killed.
     */
    @Test void aLauncherThatHangsTimesOut() throws Exception {
        Path l = launcher("echo >&2 starting; exec sleep 60");
        long t0 = System.nanoTime();
        var e = assertThrows(StartTimedOut.class, () -> SharedServer.connect(options().serverCommand(l)
                .timeout(Duration.ofSeconds(1)).grace(Duration.ofSeconds(2)).build(), env()));
        assertTrue(Duration.ofNanos(System.nanoTime() - t0).compareTo(Duration.ofSeconds(15)) < 0, "gave up in time");
        assertEquals("starting", e.output());
        long pid = Long.parseLong(Files.readString(Path.of(l + ".pid")).strip());
        var p = ProcessHandle.of(pid);
        if (p.isPresent()) p.get().onExit().get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "the launcher is killed");
        assertTrue(args(l).matches("server --detach --wait 1 .*"), "the wait rounded up: " + args(l));
    }

    /**
     * A thread interrupted while it waits stops waiting, the interrupt status set again, and says so; the start goes
     * on: the launcher runs on to start the server for the next caller, and is killed only once its own wait and grace
     * have passed, as one waited for is. The timeout is 1 s and the grace 3 s: the launcher's work after the
     * interrupt, a second's, is done well before.
     */
    @Test void anInterruptedWaitLeavesTheStartGoingAndKeepsTheInterrupt() throws Exception {
        Path started = tmp.resolve("started");
        Path l = launcher("sleep 1\ntouch '" + started + "'\nexec sleep 60");
        var thrown = new java.util.concurrent.CompletableFuture<Throwable>();
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        Thread t = Thread.ofPlatform().start(() -> {
            try {
                SharedServer.connect(options().serverCommand(l).timeout(Duration.ofSeconds(1))
                        .grace(Duration.ofSeconds(3)).build(), env());
                thrown.complete(null);
            } catch (Throwable e) {
                interrupted.set(Thread.currentThread().isInterrupted());
                thrown.complete(e);
            }
        });
        Path pidFile = Path.of(l + ".pid");
        for (int i = 0; i < 500 && !Files.exists(pidFile); i++) Thread.sleep(10);
        t.interrupt();
        Throwable e = thrown.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(SharedServerException.class, e == null ? null : e.getClass(), String.valueOf(e));
        assertTrue(e.getMessage().contains("interrupted"), e.getMessage());
        assertTrue(interrupted.get(), "the interrupt status is set again");
        long pid = Long.parseLong(Files.readString(pidFile).strip());
        for (int i = 0; i < 500 && !Files.exists(started); i++) Thread.sleep(10);
        assertTrue(Files.exists(started), "the launcher went on with the start once its caller stopped waiting");
        var p = ProcessHandle.of(pid);
        if (p.isPresent()) p.get().onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),
                "the launcher is killed past its wait and grace");
    }

    // ---- the launcher ----

    /**
     * Where it looked, said, when nothing is installed and none named: install.sh's record, then its two places,
     * never PATH.
     */
    @Test void notInstalledSaysWhereItLooked() {
        var e = assertThrows(NotInstalled.class, () -> SharedServer.connect(options().build(), env()));
        assertEquals(List.of(home() + "/.local/share/fornax/install.json",
                home() + "/.local/share/fornax/current/bin/fornax", home() + "/.local/bin/fornax"), e.searched());
        for (String p : e.searched()) assertTrue(e.getMessage().contains(p), e.getMessage());
        // FORNAX_HOME and FORNAX_BIN_DIR move the paths, as they move install.sh's; the record stays in the account's
        // home, where install.sh writes it (#1261), with FORNAX_HOME's, where it wrote it up to 0.4.8, after it.
        // XDG_DATA_HOME adds its place after the account's, where install.sh installed up to 0.4.8
        var moved = assertThrows(NotInstalled.class, () -> SharedServer.connect(options().build(),
                env(Map.of("FORNAX_HOME", "/opt/fx", "FORNAX_BIN_DIR", "/opt/bin"))));
        assertEquals(List.of(home() + "/.local/share/fornax/install.json", "/opt/fx/install.json",
                "/opt/fx/current/bin/fornax", "/opt/bin/fornax"), moved.searched());
        var xdg = assertThrows(NotInstalled.class, () -> SharedServer.connect(options().build(),
                env(Map.of("XDG_DATA_HOME", "/xdg", "FORNAX_BIN_DIR", "relative"))));
        assertEquals(List.of(home() + "/.local/share/fornax/install.json", "/xdg/fornax/install.json",
                home() + "/.local/share/fornax/current/bin/fornax", "/xdg/fornax/current/bin/fornax",
                home() + "/.local/bin/fornax"), xdg.searched(), "one that isn't a full path is unset");
    }

    /** A fornax on PATH may be another program: it is never run, nor looked for. */
    @Test void pathIsNeverSearched() throws Exception {
        Path onPath = launcher(tmp.resolve("pathbin/fornax"), serves(0));
        var e = assertThrows(NotInstalled.class, () -> SharedServer.connect(options().build(),
                env(Map.of("PATH", onPath.getParent() + ":/usr/bin:/bin"))));
        assertFalse(ran(onPath));
        assertFalse(e.getMessage().contains(onPath.getParent().toString()), e.getMessage());
        assertTrue(e.searched().stream().noneMatch(p -> p.startsWith(onPath.getParent().toString())));
    }

    /**
     * FORNAX_SERVER_COMMAND, then the installed one, then install.sh's link, and the app's own serverCommand last, for
     * a machine with nothing installed.
     */
    @Test void theLauncherIsTheVariablesThenTheInstalledOneThenTheApps() throws Exception {
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        Path variable = launcher(tmp.resolve("var/fornax"), serves(0));
        Path current = launcher(home().resolve(".local/share/fornax/current/bin/fornax"), serves(0));
        Path link = launcher(home().resolve(".local/bin/fornax"), serves(0));
        var vars = env(Map.of(SharedServer.SERVER_COMMAND_ENV, variable.toString()));
        assertEquals(variable, SharedServer.launcher(option, vars));
        assertEquals(current, SharedServer.launcher(option, env()));
        Files.delete(current);
        assertEquals(link, SharedServer.launcher(option, env()));
        Files.delete(link);
        assertEquals(option, SharedServer.launcher(option, env()));
    }

    /** An installed launcher wins over the app's bundled one: it is the one run. */
    @Test void anInstalledLauncherIsRunInPlaceOfTheApps() throws Exception {
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        Path link = launcher(home().resolve(".local/bin/fornax"), serves(0));
        SharedServer.connect(options().serverCommand(option).build(), env());
        assertTrue(ran(link));
        assertFalse(ran(option), "serverCommand is the fallback");
    }

    /** With nothing installed, the app's bundled launcher is the one run. */
    @Test void theAppsLauncherIsRunWhenNoneIsInstalled() throws Exception {
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        SharedServer.connect(options().serverCommand(option).build(), env());
        assertTrue(ran(option));
    }

    /** FORNAX_SERVER_COMMAND, an override, comes before an installed launcher and the app's. */
    @Test void theVariableOverridesEveryOther() throws Exception {
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        Path variable = launcher(tmp.resolve("var/fornax"), serves(0));
        Path link = launcher(home().resolve(".local/bin/fornax"), serves(0));
        SharedServer.connect(options().serverCommand(option).build(),
                env(Map.of(SharedServer.SERVER_COMMAND_ENV, variable.toString())));
        assertTrue(ran(variable));
        assertFalse(ran(link));
        assertFalse(ran(option));
    }

    /**
     * FORNAX_SERVER_COMMAND naming one that can't be run is said at once, never passed over for an installed one;
     * serverCommand naming one is said only once it is reached, with nothing installed.
     */
    @Test void aNamedLauncherThatIsntExecutableIsNotInstalled() throws Exception {
        Path link = launcher(home().resolve(".local/bin/fornax"), serves(0));
        var v = assertThrows(NotInstalled.class, () -> SharedServer.connect(options().build(),
                env(Map.of(SharedServer.SERVER_COMMAND_ENV, tmp.resolve("missing").toString()))));
        assertTrue(v.getMessage().contains(SharedServer.SERVER_COMMAND_ENV), v.getMessage());
        assertEquals(List.of(tmp.resolve("missing").toString()), v.searched());
        assertFalse(ran(link));

        Path plain = Files.writeString(tmp.resolve("plain"), "#!/bin/sh\nexit 0\n");
        assertEquals(link, SharedServer.launcher(plain, env()), "not reached while one is installed");
        Files.delete(link);
        var e = assertThrows(NotInstalled.class,
                () -> SharedServer.connect(options().serverCommand(plain).build(), env()));
        assertEquals(List.of(home() + "/.local/share/fornax/install.json",
                home() + "/.local/share/fornax/current/bin/fornax", link.toString(), plain.toString()), e.searched());
        assertTrue(e.getMessage().contains("serverCommand") && e.getMessage().contains("isn't an executable file"),
                e.getMessage());
    }

    /**
     * An installed launcher others could change is refused, as sshd's StrictModes would: in a folder others may write
     * (not sticky), group-writable itself, or a link into such a folder. The app's own is used in its place, and with
     * none, the refusal is said.
     */
    @Test void anInstalledLauncherOthersCouldChangeIsRefused() throws Exception {
        Path link = launcher(home().resolve(".local/bin/fornax"), serves(0));
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        Path bin = link.getParent();
        assertEquals(link, SharedServer.launcher(null, env()));

        Files.setPosixFilePermissions(bin, PosixFilePermissions.fromString("rwxrwxrwx"));
        var e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env()));
        assertTrue(e.getMessage().contains("refused " + link + " as it has a directory on its path, "
                + bin.toRealPath()), e.getMessage());
        assertEquals(option, SharedServer.launcher(option, env()), "the app's own in its place");
        Files.setPosixFilePermissions(bin, PosixFilePermissions.fromString("rwxr-xr-x"));

        // a folder further up, ~/.local, as much as the launcher's own
        Files.setPosixFilePermissions(bin.getParent(), PosixFilePermissions.fromString("rwxrwxrwx"));
        e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env()));
        assertTrue(e.getMessage().contains("has a directory on its path, " + bin.getParent().toRealPath()),
                e.getMessage());
        Files.setPosixFilePermissions(bin.getParent(), PosixFilePermissions.fromString("rwxr-xr-x"));

        // install.sh's current, a link to the version installed: taken when it and its target's folders are safe
        Path versions = home().resolve(".local/share/fornax");
        Path installed = launcher(versions.resolve("0.4.7/bin/fornax"), serves(0));
        Files.createSymbolicLink(versions.resolve("current"), versions.resolve("0.4.7"));
        Path current = versions.resolve("current/bin/fornax");
        assertEquals(current, SharedServer.launcher(null, env()));
        Files.setPosixFilePermissions(installed.getParent(), PosixFilePermissions.fromString("rwxrwxrwx"));
        assertEquals(link, SharedServer.launcher(null, env()), "current refused, as its target's folder is shared");
        Files.setPosixFilePermissions(installed.getParent(), PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.delete(versions.resolve("current"));

        Files.setPosixFilePermissions(link, PosixFilePermissions.fromString("rwxrwx---"));
        e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env()));
        assertTrue(e.getMessage().contains("as it can be written by group"), e.getMessage());
        Files.setPosixFilePermissions(link, PosixFilePermissions.fromString("rwx------"));

        Path shared = Files.createDirectories(tmp.resolve("shared"));
        Path elsewhere = launcher(shared.resolve("fornax"), serves(0));
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxrwxrwx"));
        Files.delete(link);
        Files.createSymbolicLink(link, elsewhere);
        e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env()));
        assertTrue(e.getMessage().contains("has a directory on its path, " + shared.toRealPath()), e.getMessage());
        assertFalse(ran(elsewhere));
    }

    /** A server of another version that won the race (exit 3) is refused as any running one is. */
    @Test void aServerOfAnotherVersionThatWonTheRaceIsIncompatible() throws Exception {
        infoVersion = "0.5.1";
        Path l = launcher(serves(3));
        var e = assertThrows(IncompatibleServer.class,
                () -> SharedServer.connect(options().clientVersion("0.4.7").serverCommand(l).build(), env()));
        assertEquals("0.5.1", e.found());
        assertTrue(ran(l));
    }

    // ---- the install record ----

    /** install.sh's install home, where its record is: ~/.local/share/fornax under the test's home. */
    Path installHome() { return home().resolve(".local/share/fornax"); }

    /** The install record, {@code json}, put in place as install.sh writes it: 0644, in the install home. */
    Path record(String json) throws IOException {
        Path file = Files.createDirectories(installHome()).resolve("install.json");
        Files.writeString(file, json);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        return file;
    }

    /** A format 1 record naming {@code launcher}, of {@code version}, with a field of a later writer's. */
    Path record(Path launcher, String version) throws IOException {
        return record("{\"format\": 1, \"launcher\": \"" + launcher + "\", \"version\": \"" + version + "\", "
                + "\"installedBy\": \"install.sh\", \"installedAt\": \"2026-12-23T01:02:03Z\", "
                + "\"later\": {\"x\": [1]}}");
    }

    /** The versioned launcher install.sh records: in fornax-cli-VERSION, never current. */
    Path installed(String version) throws IOException {
        return launcher(installHome().resolve("fornax-cli-" + version + "/bin/fornax"), serves(0));
    }

    /**
     * The launcher the record names is run, ahead of install.sh's plain paths and the app's own, and a field the
     * reader doesn't know is passed over.
     */
    @Test void theRecordedLauncherIsRun() throws Exception {
        Path recorded = installed("0.4.7");
        record(recorded, "0.4.7");
        Path current = launcher(installHome().resolve("current/bin/fornax"), serves(0));
        Path link = launcher(home().resolve(".local/bin/fornax"), serves(0));
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        SharedServer.connect(options().serverCommand(option).build(), env());
        assertTrue(ran(recorded));
        assertFalse(ran(current) || ran(link) || ran(option));
        // With FORNAX_HOME the record is still the account's, as install.sh writes it there (#1261), and wins over
        // FORNAX_HOME's current; one where install.sh up to 0.4.8 wrote it, in FORNAX_HOME, is read when the account's
        // home has none
        Path moved = Files.createDirectories(tmp.resolve("fx"));
        Path movedCurrent = launcher(moved.resolve("current/bin/fornax"), serves(0));
        assertEquals(recorded, SharedServer.launcher(option, env(Map.of("FORNAX_HOME", moved.toString()))));
        Files.move(installHome().resolve("install.json"), moved.resolve("install.json"));
        assertEquals(current, SharedServer.launcher(option, env()));
        assertEquals(recorded, SharedServer.launcher(option, env(Map.of("FORNAX_HOME", moved.toString()))));
        Files.delete(moved.resolve("install.json"));
        assertEquals(movedCurrent, SharedServer.launcher(option, env(Map.of("FORNAX_HOME", moved.toString()))));
    }

    /**
     * An install under a custom XDG_DATA_HOME, where install.sh put it up to 0.4.8, is still found, its record and its
     * current both; the account's install home wins when both have one (#1261).
     */
    @Test void aLegacyXdgInstallIsFoundAndTheAccountsWins() throws Exception {
        Path xdg = tmp.resolve("xdg"), legacyHome = xdg.resolve("fornax");
        Path legacy = launcher(legacyHome.resolve("fornax-cli-0.4.7/bin/fornax"), serves(0));
        Files.writeString(legacyHome.resolve("install.json"), "{\"format\": 1, \"launcher\": \"" + legacy
                + "\", \"version\": \"0.4.7\"}");
        Path legacyCurrent = launcher(legacyHome.resolve("current/bin/fornax"), serves(0));
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        var withXdg = env(Map.of("XDG_DATA_HOME", xdg.toString()));
        assertEquals(legacy, SharedServer.launcher(option, withXdg), "the legacy record, with none of the account's");
        Files.delete(legacyHome.resolve("install.json"));
        assertEquals(legacyCurrent, SharedServer.launcher(option, withXdg), "the legacy current, with no record");

        Path recorded = installed("0.4.9");
        record(recorded, "0.4.9");
        assertEquals(recorded, SharedServer.launcher(option, withXdg), "the account's record before the legacy current");
        Files.delete(installHome().resolve("install.json"));
        Path current = launcher(installHome().resolve("current/bin/fornax"), serves(0));
        assertEquals(current, SharedServer.launcher(option, withXdg), "the account's current before the legacy one");
        assertEquals(current, SharedServer.launcher(option, env()), "without XDG_DATA_HOME: only the account's");
    }

    /**
     * FORNAX_SERVER_COMMAND, then the record, then install.sh's current and link, then the app's serverCommand: each
     * found once those before it are gone.
     */
    @Test void theRecordComesAfterTheVariableAndBeforeEveryOther() throws Exception {
        Path variable = launcher(tmp.resolve("var/fornax"), serves(0));
        Path recorded = installed("0.4.7");
        Path file = record(recorded, "0.4.7");
        Path current = launcher(installHome().resolve("current/bin/fornax"), serves(0));
        Path link = launcher(home().resolve(".local/bin/fornax"), serves(0));
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        assertEquals(variable, SharedServer.launcher(option,
                env(Map.of(SharedServer.SERVER_COMMAND_ENV, variable.toString()))));
        assertEquals(recorded, SharedServer.launcher(option, env()));
        Files.delete(file);
        assertEquals(current, SharedServer.launcher(option, env()));
        Files.delete(current);
        assertEquals(link, SharedServer.launcher(option, env()));
        Files.delete(link);
        assertEquals(option, SharedServer.launcher(option, env()));
    }

    /**
     * A record that can't be read as one (not JSON, not an object, no format, no full path for the launcher, a field
     * of the wrong kind) or of a format this reader doesn't know is no record: install.sh's plain paths are looked at
     * next, and with none, the failure says why the record was passed over.
     */
    @Test void aRecordOfAnUnknownFormatOrMalformedIsPassedOver() throws Exception {
        Path recorded = installed("0.4.7");
        Path link = launcher(home().resolve(".local/bin/fornax"), serves(0));
        Map<String, String> cases = Map.of(
                "{\"format\": 2, \"launcher\": \"" + recorded + "\"}", "is of format 2",
                "{\"format\": 1, \"launcher\": ", "isn't JSON",
                "[1]", "isn't a JSON object",
                "{\"launcher\": \"" + recorded + "\"}", "says no format",
                "{\"format\": \"1\", \"launcher\": \"" + recorded + "\"}", "says no format",
                "{\"format\": 1, \"launcher\": \"bin/fornax\"}", "names no launcher by its full path",
                "{\"format\": 1}", "names no launcher by its full path",
                "{\"format\": 1, \"launcher\": \"" + recorded + "\", \"version\": 47}", "has a version that isn't");
        for (var c : cases.entrySet()) {
            Path file = record(c.getKey());
            assertEquals(link, SharedServer.launcher(null, env()), c.getKey());
            Files.delete(link);
            var e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env()), c.getKey());
            assertTrue(e.getMessage().contains("refused the install record " + file + " as it " + c.getValue()),
                    e.getMessage());
            launcher(link, serves(0));
        }
        record("x".repeat(20_000));
        assertEquals(link, SharedServer.launcher(null, env()), "one far longer than a record");
    }

    /**
     * A record others could change is refused, as an installed launcher is: written by group or others, in a folder
     * they may write, or another user's. So is one that is a FIFO, not a file.
     */
    @Test void aRecordOthersCouldChangeIsRefused() throws Exception {
        Path recorded = installed("0.4.7");
        Path file = record(recorded, "0.4.7");
        Path link = launcher(home().resolve(".local/bin/fornax"), serves(0));
        assertEquals(recorded, SharedServer.launcher(null, env()));

        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw-r--"));
        assertEquals(link, SharedServer.launcher(null, env()), "group may write it");
        // nor is a legacy record, in FORNAX_HOME, read in place of the account's refused one (#1261)
        Path fx = Files.createDirectories(tmp.resolve("fx-legacy"));
        Path theirs = launcher(fx.resolve("fornax-cli-0.4.6/bin/fornax"), serves(0));
        Path legacyRecord = fx.resolve("install.json");
        Files.writeString(legacyRecord, "{\"format\": 1, \"launcher\": \"" + theirs + "\"}");
        Files.setPosixFilePermissions(legacyRecord, PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals(link, SharedServer.launcher(null, env(Map.of("FORNAX_HOME", fx.toString()))),
                "the account's record refused, the legacy one isn't read");
        Files.delete(link);
        var e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env()));
        assertTrue(e.getMessage().contains("refused the install record " + file + " as it can be written by group"),
                e.getMessage());
        launcher(link, serves(0));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--rw-"));
        assertEquals(link, SharedServer.launcher(null, env()), "others may write it");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals(recorded, SharedServer.launcher(null, env()));

        // its folder, the install home, or one further up
        for (Path dir : List.of(installHome(), installHome().getParent())) {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxrwxrwx"));
            assertEquals(link, SharedServer.launcher(null, env()), dir + " may be written by others");
            Files.delete(link);
            e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env()));
            assertTrue(e.getMessage().contains("refused the install record " + file + " as it has a directory on its "
                    + "path, " + dir.toRealPath()), e.getMessage());
            launcher(link, serves(0));
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        }

        // a link to a record in a folder others may write
        Path shared = Files.createDirectories(tmp.resolve("shared"));
        Path elsewhere = Files.move(file, shared.resolve("install.json"));
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxrwxrwx"));
        Files.createSymbolicLink(file, elsewhere);
        assertEquals(link, SharedServer.launcher(null, env()), "through a link into a shared folder");
        Files.delete(file);
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxr-xr-x"));

        // a FIFO, whose open would wait for a writer, is no file
        Process mkfifo = new ProcessBuilder("mkfifo", file.toString()).inheritIO().start();
        assertEquals(0, mkfifo.waitFor());
        Files.delete(link);
        e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env()));
        assertTrue(e.getMessage().contains("refused the install record " + file + " as it isn't a regular file"),
                e.getMessage());
    }

    /**
     * The launcher a record names has to be one to run: there, executable, and reached by a path no one else may
     * change, as an installed one is; else it is passed over for install.sh's plain paths, saying why with none.
     */
    @Test void aRecordedLauncherThatIsMissingNotExecutableOrSharedIsPassedOver() throws Exception {
        Path recorded = installed("0.4.7");
        Path file = record(recorded, "0.4.7");
        Path link = launcher(home().resolve(".local/bin/fornax"), serves(0));

        Files.setPosixFilePermissions(recorded, PosixFilePermissions.fromString("rw-------"));
        assertEquals(link, SharedServer.launcher(null, env()), "not executable");
        Files.delete(link);
        var e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env()));
        assertTrue(e.getMessage().contains("refused the install record " + file + " as the launcher it names, "
                + recorded + ", isn't an executable file"), e.getMessage());
        Files.delete(recorded);
        e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env()));
        assertTrue(e.getMessage().contains(recorded + ", isn't an executable file"), "missing: " + e.getMessage());

        launcher(recorded, serves(0));
        Files.setPosixFilePermissions(recorded, PosixFilePermissions.fromString("rwxrwx---"));
        e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env()));
        assertTrue(e.getMessage().contains("refused the launcher the install record " + file + " names, " + recorded
                + ", as it can be written by group"), e.getMessage());
        Path app = launcher(tmp.resolve("app/fornax"), serves(0));
        assertEquals(app, SharedServer.launcher(app, env()), "the app's own in its place");
        assertFalse(ran(recorded));
    }

    /**
     * A record of another line than the client wants is still the one run, not passed over for the app's bundled
     * launcher: the server it starts is then refused by its own version, as a running one of that version would be.
     */
    @Test void aRecordOfAnotherLineIsRunAndItsServerRefused() throws Exception {
        infoVersion = "0.5.1";
        Path recorded = installed("0.5.1");
        record(recorded, "0.5.1");
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        var e = assertThrows(IncompatibleServer.class, () -> SharedServer.connect(
                options().clientVersion("0.4.7").serverCommand(option).build(), env()));
        assertEquals("0.5.1", e.found());
        assertTrue(ran(recorded));
        assertFalse(ran(option), "the app's bundled launcher isn't run in the install's place");
    }

    // ---- an installed launcher too old for the app (olderInstall) ----

    /**
     * An install whose record says a version below the range is passed over before it runs, for the app's own
     * launcher, and the app is told which and why, once: so no server older than the app wants is started.
     */
    @Test void anOlderRecordedInstallIsPassedOverForTheAppsOwn() throws Exception {
        infoVersion = "0.4.9";
        Path recorded = installed("0.4.8");
        record(recorded, "0.4.8");
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        List<SharedServer.OlderInstall> told = new CopyOnWriteArrayList<>();
        var s = SharedServer.connect(options().clientVersion("0.4.9").serverCommand(option).olderInstall(told::add)
                .build(), env());
        assertEquals(port, s.port());
        assertFalse(ran(recorded), "passed over before it runs");
        assertTrue(ran(option));
        assertEquals(List.of(new SharedServer.OlderInstall(recorded, "0.4.8", "it is version 0.4.8, older than "
                + "[0.4.9,0.5)")), told);
    }

    /** A launcher from before --detach exits 2 at it: the app's own is run in its place, and the app told. */
    @Test void anInstalledLauncherWithoutDetachIsPassedOverAtExit2() throws Exception {
        Path link = launcher(home().resolve(".local/bin/fornax"), "echo >&2 'unknown option --detach'; exit 2");
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        List<SharedServer.OlderInstall> told = new CopyOnWriteArrayList<>();
        var s = SharedServer.connect(options().serverCommand(option).olderInstall(told::add).build(), env());
        assertEquals(port, s.port());
        assertTrue(ran(link) && ran(option));
        assertEquals(List.of(new SharedServer.OlderInstall(link, null, "it has no --detach (exit 2)")), told);
    }

    /**
     * The app's own launcher is checked as any serverCommand is, before the app is told: one that isn't an executable
     * file is NotInstalled, naming it, and nothing is passed over.
     */
    @Test void theAppsOwnLauncherIsCheckedBeforeAnInstallIsPassedOverForIt() throws Exception {
        Path link = launcher(home().resolve(".local/bin/fornax"), "exit 2");
        Path missing = tmp.resolve("app/missing/fornax");
        List<SharedServer.OlderInstall> told = new CopyOnWriteArrayList<>();
        var e = assertThrows(NotInstalled.class, () -> SharedServer.connect(
                options().serverCommand(missing).olderInstall(told::add).build(), env()));
        assertTrue(e.getMessage().contains(missing.toString()), e.getMessage());
        assertTrue(ran(link));
        assertEquals(List.of(), told);
    }

    /**
     * Without olderInstall nothing is passed over, as before; nor with it, an install in the range or newer, a
     * failure other than exit 2, or FORNAX_SERVER_COMMAND's launcher, which an operator named.
     */
    @Test void onlyAnOlderInstallIsPassedOverAndOnlyWhenAsked() throws Exception {
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        List<SharedServer.OlderInstall> told = new CopyOnWriteArrayList<>();
        Path link = launcher(home().resolve(".local/bin/fornax"), "exit 2");
        var e = assertThrows(ServerStartFailed.class,
                () -> SharedServer.connect(options().serverCommand(option).build(), env()));
        assertEquals(2, e.exitCode());
        assertFalse(ran(option), "not asked for");
        launcher(link, "exit 1");
        assertEquals(1, assertThrows(ServerStartFailed.class, () -> SharedServer.connect(
                options().serverCommand(option).olderInstall(told::add).build(), env())).exitCode());
        assertFalse(ran(option), "a server that failed isn't a launcher too old");
        Path variable = launcher(tmp.resolve("var/fornax"), "exit 2");
        assertEquals(2, assertThrows(ServerStartFailed.class, () -> SharedServer.connect(
                options().serverCommand(option).olderInstall(told::add).build(),
                env(Map.of(SharedServer.SERVER_COMMAND_ENV, variable.toString())))).exitCode());
        assertFalse(ran(option), "the operator's launcher is never passed over");
        Files.delete(link);
        infoVersion = "0.5.1";
        Path recorded = installed("0.5.1");
        record(recorded, "0.5.1");
        assertThrows(IncompatibleServer.class, () -> SharedServer.connect(
                options().clientVersion("0.4.9").serverCommand(option).olderInstall(told::add).build(), env()));
        assertTrue(ran(recorded), "a newer install is run, and its server refused by its version");
        assertFalse(ran(option));
        assertEquals(List.of(), told);
    }

    /** A machine with only {@code vars}, as {@link #env(Map)}, and its install record for all users at {@code system}. */
    Environment env(Map<String, String> vars, Path system) {
        Map<String, String> all = new HashMap<>(Map.of("PATH", "/usr/bin:/bin"));
        all.putAll(vars);
        return new Environment(all, System.getProperty("os.name"), () -> home().toString(), this::machineConfig,
                system);
    }

    /** The machine's record under tmp, as a Linux package writes it: 0644, naming {@code launcher}. */
    Path systemRecord(Path launcher, String version) throws IOException {
        Path file = Files.createDirectories(tmp.resolve("root/usr/share/fornax4j")).resolve("install.json");
        Files.writeString(file, "{\"format\": 1, \"launcher\": \"" + launcher + "\", \"version\": \"" + version
                + "\", \"installedBy\": \"dnf\"}");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        return file;
    }

    /**
     * The machine's record, which Fornax4j Studio's rpm and deb write for all users (#1457), is read when the account
     * has no install of its own, before the app's own launcher; the account's own comes first; and NotInstalled lists
     * where it looked, the machine's record last.
     */
    @Test void theMachinesRecordIsReadAfterTheAccountsOwn() throws Exception {
        Path usr = launcher(tmp.resolve("root/usr/bin/fornax"), serves(0));
        Path system = systemRecord(usr, "0.4.14");
        Path app = launcher(tmp.resolve("app/fornax"), serves(0));
        assertEquals(new SharedServer.Found(usr, SharedServer.Installed.Source.INSTALLED, "0.4.14"),
                SharedServer.found(null, env(Map.of(), system)));
        assertEquals(usr, SharedServer.launcher(app, env(Map.of(), system)), "before the app's own");

        Path mine = launcher(home().resolve(".local/bin/fornax"), serves(0));
        assertEquals(mine, SharedServer.launcher(null, env(Map.of(), system)), "the account's own first");

        Files.delete(mine);
        Files.delete(system);
        var e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env(Map.of(), system)));
        assertEquals(system.toString(), e.searched().getLast());
        assertFalse(e instanceof SharedServerException.InstallMoved);
    }

    /** The machine's record is taken only as the account's is: one that others could change names no launcher. */
    @DisabledOnOs(OS.WINDOWS)
    @Test void aMachinesRecordOthersCouldChangeIsRefused() throws Exception {
        Path usr = launcher(tmp.resolve("root/usr/bin/fornax"), serves(0));
        Path system = systemRecord(usr, "0.4.14");
        Files.setPosixFilePermissions(system, PosixFilePermissions.fromString("rw-rw-rw-"));
        var e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env(Map.of(), system)));
        assertTrue(e.getMessage().contains("refused the install record " + system), e.getMessage());
        assertFalse(ran(usr));
    }

    /**
     * A record of an app that can be moved (Fornax4j Studio's, which names its {@code app}) is followed while the app
     * is there, and passed over once it has moved or been removed: then the other places are tried, and with none an
     * InstallMoved names the record and where the app was, rather than the launcher being run.
     */
    @Test void aRecordOfAnAppThatHasMovedIsPassedOverAndSaidSo() throws Exception {
        Path bundle = Files.createDirectories(tmp.resolve("Applications/Fornax Studio.app"));
        Path studio = launcher(home().resolve("Library/Application Support/Fornax Studio/shared-server/fornax"),
                serves(0));
        Path file = record("{\"format\": 1, \"launcher\": \"" + studio + "\", \"version\": \"0.4.14\", "
                + "\"installedBy\": \"fornax-studio\", \"app\": \"" + bundle + "\"}");
        assertEquals(new SharedServer.Found(studio, SharedServer.Installed.Source.INSTALLED, "0.4.14"),
                SharedServer.found(null, env()));

        Files.delete(bundle);
        var e = assertThrows(SharedServerException.InstallMoved.class, () -> SharedServer.launcher(null, env()));
        assertEquals(file.toString(), e.record());
        assertEquals(bundle.toString(), e.app());
        assertTrue(e.getMessage().contains("has moved or been removed since it was last opened: open it once"),
                e.getMessage());
        assertTrue(e.searched().contains(file.toString()), e.searched().toString());

        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        assertEquals(option, SharedServer.launcher(option, env()), "the app's own in its place");
        Path mine = launcher(home().resolve(".local/bin/fornax"), serves(0));
        assertEquals(mine, SharedServer.launcher(null, env()), "an install of the account's in its place");
        assertFalse(ran(studio));
    }

    /** A record whose app is there but whose launcher has gone is the app's moved one too, not a refusal. */
    @Test void aRecordOfAnAppWhoseLauncherHasGoneIsMoved() throws Exception {
        Path bundle = Files.createDirectories(tmp.resolve("Applications/Fornax Studio.app"));
        Path studio = home().resolve("Library/Application Support/Fornax Studio/shared-server/fornax");
        record("{\"format\": 1, \"launcher\": \"" + studio + "\", \"app\": \"" + bundle + "\"}");
        var e = assertThrows(SharedServerException.InstallMoved.class, () -> SharedServer.launcher(null, env()));
        assertEquals(bundle.toString(), e.app());
    }

    /** An app named by a link to its folder is there; a file where its folder was isn't. */
    @DisabledOnOs(OS.WINDOWS)
    @Test void anAppIsThereOnlyAsAFolder() throws Exception {
        Path bundle = Files.createDirectories(tmp.resolve("Applications/Fornax Studio.app"));
        Path link = Files.createSymbolicLink(tmp.resolve("Studio.app"), bundle);
        Path studio = launcher(home().resolve("Library/Application Support/Fornax Studio/shared-server/fornax"),
                serves(0));
        record("{\"format\": 1, \"launcher\": \"" + studio + "\", \"app\": \"" + link + "\"}");
        assertEquals(studio, SharedServer.launcher(null, env()), "a link to the app's folder");

        Files.delete(bundle);
        Files.writeString(bundle, "not an app");
        var e = assertThrows(SharedServerException.InstallMoved.class, () -> SharedServer.launcher(null, env()));
        assertEquals(link.toString(), e.app());
    }

    /** The machine's record's launcher is checked as an installed one is: one others could change isn't run. */
    @DisabledOnOs(OS.WINDOWS)
    @Test void aMachinesLauncherOthersCouldChangeIsRefused() throws Exception {
        Path usr = launcher(tmp.resolve("root/usr/bin/fornax"), serves(0));
        Path system = systemRecord(usr, "0.4.14");
        Files.setPosixFilePermissions(usr.getParent(), PosixFilePermissions.fromString("rwxrwxrwx"));
        var e = assertThrows(NotInstalled.class, () -> SharedServer.launcher(null, env(Map.of(), system)));
        assertTrue(e.getMessage().contains("the launcher the install record " + system + " names, " + usr
                + ", as it has a directory on its path"), e.getMessage());
        assertFalse(e instanceof SharedServerException.InstallMoved);
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        assertEquals(option, SharedServer.launcher(option, env(Map.of(), system)), "the app's own in its place");
        assertFalse(ran(usr));
    }

    /**
     * The account's record refused, or its app's moved, the machine's is still read; with both moved, or the
     * machine's refused, the account's moved app is the one said, with the refusal.
     */
    @DisabledOnOs(OS.WINDOWS)
    @Test void theMachinesRecordIsReadPastTheAccountsRefusedOrMovedOne() throws Exception {
        Path usr = launcher(tmp.resolve("root/usr/bin/fornax"), serves(0));
        Path system = systemRecord(usr, "0.4.14");
        Path file = record(installed("0.4.7"), "0.4.7");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw-r--"));
        assertEquals(usr, SharedServer.launcher(null, env(Map.of(), system)), "the account's refused");

        Path gone = tmp.resolve("Applications/Gone.app");
        Path studio = launcher(home().resolve("Library/Application Support/Fornax Studio/shared-server/fornax"),
                serves(0));
        record("{\"format\": 1, \"launcher\": \"" + studio + "\", \"app\": \"" + gone + "\"}");
        assertEquals(new SharedServer.Found(usr, SharedServer.Installed.Source.INSTALLED, "0.4.14"),
                SharedServer.found(null, env(Map.of(), system)),
                "the account's moved");

        Files.writeString(system, "{\"format\": 1, \"launcher\": \"" + usr + "\", \"app\": \"" + tmp.resolve("Old.app")
                + "\"}");
        var e = assertThrows(SharedServerException.InstallMoved.class,
                () -> SharedServer.launcher(null, env(Map.of(), system)));
        assertEquals(file.toString(), e.record(), "both moved: the account's first");
        assertEquals(gone.toString(), e.app());

        systemRecord(usr, "0.4.14");
        Files.setPosixFilePermissions(system, PosixFilePermissions.fromString("rw-rw-rw-"));
        e = assertThrows(SharedServerException.InstallMoved.class,
                () -> SharedServer.launcher(null, env(Map.of(), system)));
        assertEquals(file.toString(), e.record());
        assertTrue(e.getMessage().contains("refused the install record " + system), e.getMessage());
        assertEquals(system.toString(), e.searched().getLast());
        assertFalse(ran(usr) || ran(studio));
    }

    /** The machine's record's version is the one olderInstall judges, as the account's is. */
    @Test void anOlderMachineInstallIsPassedOverForTheAppsOwn() throws Exception {
        infoVersion = "0.4.9";
        Path usr = launcher(tmp.resolve("root/usr/bin/fornax"), serves(0));
        Path system = systemRecord(usr, "0.4.8");
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        List<SharedServer.OlderInstall> told = new CopyOnWriteArrayList<>();
        var s = SharedServer.connect(options().clientVersion("0.4.9").serverCommand(option).olderInstall(told::add)
                .build(), env(Map.of(), system));
        assertEquals(port, s.port());
        assertFalse(ran(usr), "passed over before it runs");
        assertTrue(ran(option));
        assertEquals(List.of(new SharedServer.OlderInstall(usr, "0.4.8", "it is version 0.4.8, older than "
                + "[0.4.9,0.5)")), told);
    }

    /**
     * An app's environment looks for the machine's record under the stand-in for {@code /} when a source gives one
     * (these tests' {@code TestSystemRoot}, so no test runs the machine's own install), and at the real place when
     * none does, as in every published jar ({@link #theMachinesRecordIsWhereLinuxPackagesWriteIt}).
     */
    @Test void anAppLooksForTheMachinesRecordUnderTheTestsRoot() {
        String os = System.getProperty("os.name"), root = AccountHome.systemRoot();
        assertNotNull(root);
        assertEquals(SharedServer.systemRecord(os, root), Environment.current().systemRecord());
        Path r = Environment.current().systemRecord();
        if (r != null) assertTrue(r.startsWith(root), r.toString());
    }

    /** On Linux, where the packages write it; none on macOS or Windows, where an app can be moved. */
    @Test void theMachinesRecordIsWhereLinuxPackagesWriteIt() {
        assertEquals(Path.of("/usr/share/fornax4j/install.json"), SharedServer.systemRecord("Linux", null));
        assertEquals(Path.of("/t/usr/share/fornax4j/install.json"), SharedServer.systemRecord("Linux", "/t"));
        assertNull(SharedServer.systemRecord("Mac OS X", null));
        assertNull(SharedServer.systemRecord("Windows 11", null));
    }

    /** Windows has no installer yet, so no record is looked for there. */
    @Test void noRecordIsLookedForOnWindows() throws Exception {
        record(installed("0.4.7"), "0.4.7");
        List<String> searched = new java.util.ArrayList<>(), refused = new java.util.ArrayList<>();
        var windows = new Environment(Map.of(), "Windows 11", home().toString(), null);
        assertTrue(SharedServer.installRecord(windows, searched, refused).isEmpty());
        assertEquals(List.of(), searched);
        assertEquals(List.of(), refused);
    }

    // ---- elsewhere ----

    @Test void windowsJoinsARunningServerButStartsNoneYet() throws Exception {
        Path l = launcher(serves(0));
        var windows = new Environment(Map.of(), "Windows 11", home().toString(), null);
        var e = assertThrows(UnsupportedOperationException.class,
                () -> SharedServer.connect(options().serverCommand(l).build(), windows));
        assertTrue(e.getMessage().contains("isn't available on Windows yet"), e.getMessage());
        assertFalse(ran(l));
        running();
        assertEquals(port, SharedServer.connect(options().build(), windows).port());
    }

    /** On Windows connect starts none yet, so a fresh start would run nothing: none, whatever launcher is named. */
    @Test void installedIsEmptyOnWindows() throws Exception {
        Path l = launcher(serves(0));
        Path variable = launcher(tmp.resolve("var/fornax"), serves(0));
        assertEquals(Optional.empty(), SharedServer.installed(options().serverCommand(l).build(),
                new Environment(Map.of(), "Windows 11", home().toString(), null)));
        assertEquals(Optional.empty(), SharedServer.installed(options().build(), new Environment(
                Map.of(SharedServer.SERVER_COMMAND_ENV, variable.toString()), "Windows 11", home().toString(), null)));
        assertFalse(ran(l) || ran(variable));
    }

    /**
     * Fornax.shared(): a Fornax whose every model is on the shared server, sent its token. Join only: it has the real
     * machine's places, so one that found no server must never start the user's launcher or /usr/bin/fornax (#1457).
     */
    @Test void fornaxSharedIsOnTheServerWithItsToken() throws Exception {
        running();
        try (Fornax fornax = Fornax.shared(options().start(false).build())) {
            assertEquals(List.of(), fornax.models());
            assertFalse(fornax.toString().contains(TOKEN), fornax.toString());
        }
        assertTrue(requests.contains("/v1/models Bearer " + TOKEN), requests.toString());
    }

    /**
     * Fornax.shared() joined again through SharedServer itself, with its options (#1214): a request refused for its
     * token joins by {@link SharedServer#connect}, is sent once more, and {@code onRejoin} is told; a follow-up's
     * discovery file is the options' data directory's, and an adoption's join never starts a server.
     */
    @Test void fornaxSharedJoinsAgainThroughSharedServerWithItsOptions() throws Exception {
        running();
        var told = new CopyOnWriteArrayList<ServerDiscovery.RunningServer>();
        Options o = options().onRejoin(told::add).build();
        try (Fornax fornax = Fornax.shared(o)) {
            refuseModels.set(1);
            assertEquals(List.of(), fornax.models());
            assertEquals(1, told.size(), "told of the join");
            assertEquals(port, told.get(0).port());
        }
        assertEquals(2, requests.stream().filter(r -> r.equals("/v1/models Bearer " + TOKEN)).count(),
                "sent once more");
        assertEquals(port, SharedServer.listed(o).orElseThrow().port());
        assertTrue(o.start());
        assertFalse(o.notStarting().start());
        Files.delete(ServerDiscovery.file(data()));
        assertTrue(SharedServer.listed(o).isEmpty());
    }

    /** A proxy selector that records each URI it is asked about, and proxies none of them. */
    static final class RecordingSelector extends ProxySelector {
        final List<URI> asked = new CopyOnWriteArrayList<>();

        @Override public List<Proxy> select(URI uri) {
            asked.add(uri);
            return List.of(Proxy.NO_PROXY);
        }

        @Override public void connectFailed(URI uri, SocketAddress sa, IOException e) { }

        boolean askedAbout(int port) { return asked.stream().anyMatch(u -> u.getPort() == port); }
    }

    /**
     * Fornax.shared()'s client talks to the shared server directly: the JVM's proxy selector is never asked, as the
     * shared server is always on this machine. Join only, as {@link #fornaxSharedIsOnTheServerWithItsToken}.
     */
    @Test void fornaxSharedNeverAsksTheProxySelector() throws Exception {
        running();
        var selector = new RecordingSelector();
        var before = ProxySelector.getDefault();
        try {
            ProxySelector.setDefault(selector);
            try (Fornax fornax = Fornax.shared(options().start(false).build())) {
                assertEquals(List.of(), fornax.models());
            }
        } finally {
            ProxySelector.setDefault(before);
        }
        assertTrue(requests.contains("/v1/models Bearer " + TOKEN), requests.toString());
        assertFalse(selector.askedAbout(port), selector.asked.toString());
    }

    /** Whether the JVM's proxy selector was asked about {@code port} as {@code config}'s Fornax listed its models. */
    static boolean selectorAsked(FornaxConfig config, int port) {
        var selector = new RecordingSelector();
        var before = ProxySelector.getDefault();
        try {
            ProxySelector.setDefault(selector);
            try (Fornax fornax = Fornax.open(config)) { fornax.models(); }
            catch (RuntimeException e) { }   // only whether it asked matters, not whether it got through
        } finally {
            ProxySelector.setDefault(before);
        }
        return selector.askedAbout(port);
    }

    /**
     * The documented path of a config's own, connect and then name the server, talks to it directly too. Join only:
     * this connect has the real machine's places, so one that found no server must never start the user's launcher
     * or /usr/bin/fornax (#1457).
     */
    @Test void aServerJoinedThenConfiguredNeverAsksTheProxySelector() throws Exception {
        running();
        var s = SharedServer.connect(options().start(false).build());
        assertFalse(selectorAsked(FornaxConfig.builder().server(s.url(), s.token().reveal()).build(), port));
        assertTrue(requests.contains("/v1/models Bearer " + TOKEN), requests.toString());
    }

    /** {@code localhost} is this machine too, though a name: it is talked to directly. */
    @Test void aLocalhostServerNeverAsksTheProxySelector() {
        assertFalse(selectorAsked(FornaxConfig.builder().server(URI.create("http://localhost:" + port)).build(), port));
    }

    /** IPv6's loopback, which a URI's host keeps in its brackets, and a name in capitals are this machine as well. */
    @Test void anIpv6OrCapitalisedLoopbackServerNeverAsksTheProxySelector() {
        for (String url : List.of("http://[::1]:" + port, "http://LOCALHOST:" + port)) {
            var config = FornaxConfig.builder().server(URI.create(url)).connectTimeout(Duration.ofMillis(500)).build();
            assertFalse(selectorAsked(config, port), url);
        }
    }

    /** A server elsewhere goes through the JVM's proxy selector, as it may need a proxy. */
    @Test void aServerElsewhereAsksTheProxySelector() {
        var config = FornaxConfig.builder().server(URI.create("http://192.0.2.1:9"))
                .connectTimeout(Duration.ofMillis(200)).build();
        assertTrue(selectorAsked(config, 9));
    }

    /**
     * The JVM's proxy selector is read at each request: one set after the server's client was made (by a first request)
     * is still followed, not the one there when it was made.
     */
    @Test void aServerElsewhereAsksTheProxySelectorSetAfterItsClientWasMade() {
        var config = FornaxConfig.builder().server(URI.create("http://192.0.2.1:9"))
                .connectTimeout(Duration.ofMillis(200)).build();
        var selector = new RecordingSelector();
        var before = ProxySelector.getDefault();
        try (Fornax fornax = Fornax.open(config)) {
            assertThrows(RuntimeException.class, fornax::models);   // makes the client: nothing answers
            ProxySelector.setDefault(selector);
            assertThrows(RuntimeException.class, fornax::models);   // only whether it asked matters
        } finally {
            ProxySelector.setDefault(before);
        }
        assertTrue(selector.askedAbout(9), selector.asked.toString());
    }

    @Test void theOptionsDefaultsAndBounds() {
        var d = Options.defaults();
        assertEquals(SharedServer.DEFAULT_TIMEOUT, d.timeout());
        assertNull(d.versions());
        assertNull(d.dataDir());
        assertNull(d.serverCommand());
        assertTrue(d.start());
        assertThrows(IllegalArgumentException.class, () -> Options.builder().timeout(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> Options.builder().timeout(Duration.ofDays(2)));
        assertThrows(IllegalArgumentException.class, () -> Options.builder().versions("0.4.7"));
        assertEquals("[0.4.7,0.5)", Options.builder().versions(" [0.4.7,0.5) ").build().versions());
    }

    // ---- what a fresh start would run (#1451) ----

    static Optional<SharedServer.Installed> installedAs(Path launcher, String version,
                                                        SharedServer.Installed.Source source) {
        return Optional.of(new SharedServer.Installed(launcher, version, source));
    }

    /**
     * The account's install record: its launcher and the version it records, ahead of install.sh's plain paths and
     * the app's own; nothing is run to find it.
     */
    @Test void installedIsTheRecordsLauncherAndVersion() throws Exception {
        Path recorded = installed("0.4.7");
        record(recorded, "0.4.7");
        Path link = launcher(home().resolve(".local/bin/fornax"), serves(0));
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        assertEquals(installedAs(recorded, "0.4.7", SharedServer.Installed.Source.INSTALLED),
                SharedServer.installed(options().serverCommand(option).build(), env()));
        assertFalse(ran(recorded) || ran(link) || ran(option), "nothing is run");
    }

    /**
     * The record may say anything as its version, and an app shows it: so only one CompatibilityLine reads, stripped,
     * else null, as /v1/info's installed_version; the launcher found is the same.
     */
    @Test void installedSaysARecordedVersionOnlyWhenItIsOne() throws Exception {
        Path recorded = installed("0.4.7");
        for (String notAVersion : List.of("/home/alex/.local/bin/fornax", "0.4.16 (restart now)", "dev", "")) {
            record(recorded, notAVersion);
            assertEquals(installedAs(recorded, null, SharedServer.Installed.Source.INSTALLED),
                    SharedServer.installed(options().build(), env()), notAVersion);
        }
        record(recorded, " 0.4.16-SNAPSHOT\\n");
        assertEquals(installedAs(recorded, "0.4.16-SNAPSHOT", SharedServer.Installed.Source.INSTALLED),
                SharedServer.installed(options().build(), env()), "stripped");
        assertFalse(ran(recorded));
    }

    /** An install from before the record, at one of install.sh's paths: installed, with no version to say. */
    @Test void installedAtAnInstallPathHasNoVersion() throws Exception {
        Path link = launcher(home().resolve(".local/bin/fornax"), serves(0));
        assertEquals(installedAs(link, null, SharedServer.Installed.Source.INSTALLED),
                SharedServer.installed(options().build(), env()));
        assertFalse(ran(link));
    }

    /** The machine's record, which a Linux package writes for all users: its launcher and version. */
    @Test void installedIsTheMachinesRecord() throws Exception {
        Path usr = launcher(tmp.resolve("root/usr/bin/fornax"), serves(0));
        Path system = systemRecord(usr, "0.4.14");
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        assertEquals(installedAs(usr, "0.4.14", SharedServer.Installed.Source.INSTALLED),
                SharedServer.installed(options().serverCommand(option).build(), env(Map.of(), system)));
        assertFalse(ran(usr));
    }

    /**
     * FORNAX_SERVER_COMMAND's launcher comes before any install, and records no version; one that isn't an
     * executable file starts nothing, so there is none.
     */
    @Test void installedIsTheOverride() throws Exception {
        Path recorded = installed("0.4.7");
        record(recorded, "0.4.7");
        Path variable = launcher(tmp.resolve("var/fornax"), serves(0));
        assertEquals(installedAs(variable, null, SharedServer.Installed.Source.OVERRIDE), SharedServer.installed(
                options().build(), env(Map.of(SharedServer.SERVER_COMMAND_ENV, variable.toString()))));
        assertEquals(Optional.empty(), SharedServer.installed(options().build(),
                env(Map.of(SharedServer.SERVER_COMMAND_ENV, tmp.resolve("none/fornax").toString()))));
        assertFalse(ran(variable) || ran(recorded));
    }

    /** With no install, the app's own serverCommand, which records no version. */
    @Test void installedIsTheAppsOwnWhenNoneIsInstalled() throws Exception {
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        assertEquals(installedAs(option, null, SharedServer.Installed.Source.APP),
                SharedServer.installed(options().serverCommand(option).build(), env()));
        assertFalse(ran(option));
    }

    /**
     * An install whose record says a version below the range is passed over for the app's own, as connect would,
     * when the app asks for that (olderInstall); the app isn't told, as nothing was passed over yet. Without the ask,
     * or with an install in the range, the install.
     */
    @Test void installedPassesOverAnOlderInstallAsConnectWould() throws Exception {
        Path recorded = installed("0.4.8");
        record(recorded, "0.4.8");
        Path option = launcher(tmp.resolve("app/fornax"), serves(0));
        List<SharedServer.OlderInstall> told = new CopyOnWriteArrayList<>();
        var older = options().clientVersion("0.4.9").serverCommand(option);
        assertEquals(installedAs(option, null, SharedServer.Installed.Source.APP),
                SharedServer.installed(older.olderInstall(told::add).build(), env()));
        assertEquals(List.of(), told, "nothing is passed over until a start");
        assertEquals(installedAs(recorded, "0.4.8", SharedServer.Installed.Source.INSTALLED),
                SharedServer.installed(options().clientVersion("0.4.9").serverCommand(option).build(), env()),
                "without olderInstall");
        assertEquals(installedAs(recorded, "0.4.8", SharedServer.Installed.Source.INSTALLED),
                SharedServer.installed(options().clientVersion("0.4.8").serverCommand(option)
                        .olderInstall(told::add).build(), env()), "in the range");
        assertFalse(ran(recorded) || ran(option));
    }

    /**
     * An older install passed over for an app's own launcher that isn't there: connect would start nothing (it says
     * NotInstalled), so none, rather than the install it passes over or a launcher that can't run.
     */
    @Test void installedIsEmptyWhenTheOlderInstallsReplacementIsMissing() throws Exception {
        Path recorded = installed("0.4.8");
        record(recorded, "0.4.8");
        Path missing = tmp.resolve("app/fornax");
        var o = options().clientVersion("0.4.9").serverCommand(missing).olderInstall(older -> {}).build();
        assertThrows(SharedServerException.NotInstalled.class, () -> SharedServer.connect(o, env()));
        assertEquals(Optional.empty(), SharedServer.installed(o, env()));
        assertFalse(ran(recorded));
    }

    /** Nothing installed and no launcher of the app's: nothing would be started. */
    @Test void installedIsEmptyWhenNotInstalled() {
        assertEquals(Optional.empty(), SharedServer.installed(options().build(), env()));
    }

    /** The only install an app's that has moved: nothing would be started, so none, rather than an InstallMoved. */
    @Test void installedIsEmptyWhenTheInstallHasMoved() throws Exception {
        Path gone = tmp.resolve("Applications/Gone.app");
        Path studio = launcher(home().resolve("Library/Application Support/Fornax Studio/shared-server/fornax"),
                serves(0));
        record("{\"format\": 1, \"launcher\": \"" + studio + "\", \"app\": \"" + gone + "\"}");
        assertThrows(SharedServerException.InstallMoved.class, () -> SharedServer.launcher(null, env()));
        assertEquals(Optional.empty(), SharedServer.installed(options().build(), env()));
        assertFalse(ran(studio));
    }

    // ---- registering the app (#1450) ----

    /**
     * With a client set, connect registers the app once it has attested the server, with its token, id, name and
     * range; and the connection names it on every request.
     */
    @Test void connectRegistersTheAppAndTheConnectionNamesIt() throws Exception {
        running();
        clientsStatus = 200;
        Options o = options().client("org.example.app", "Example App").versions("[0.4,0.6)").build();
        assertEquals(port, SharedServer.connect(o, env()).port());
        assertEquals(1, registrations.size(), registrations.toString());
        Object sent = org.fornax4j.api.internal.Json.parse(registrations.getFirst().substring("POST ".length()));
        assertEquals("org.example.app", org.fornax4j.api.internal.Json.get(sent, "id"));
        assertEquals("Example App", org.fornax4j.api.internal.Json.get(sent, "name"));
        assertEquals("[0.4,0.6)", org.fornax4j.api.internal.Json.get(sent, "versions"));
        assertTrue(registrations.getFirst().startsWith("POST "), registrations.toString());
        assertTrue(requests.contains("/v1/clients Bearer " + TOKEN), requests.toString());
        int health = requests.indexOf(requests.stream().filter(r -> r.startsWith("/health")).findFirst().orElseThrow());
        assertTrue(requests.indexOf("/v1/clients Bearer " + TOKEN) > health, "after the attestation: " + requests);

        requests.clear();
        labels.clear();
        try (Fornax fornax = Fornax.shared(o)) {
            assertEquals(List.of(), fornax.models());
        }
        assertTrue(labels.contains("/v1/models org.example.app"), labels.toString());
        assertTrue(labels.stream().filter(l -> !l.startsWith("/health") && !l.startsWith("/v1/info") && !l.startsWith("/v1/clients"))
                .allMatch(l -> l.endsWith(" org.example.app")), "every request the connection sends: " + labels);
    }

    /** The default range, where the app gives none, is the one connect checks: * for a client with no version. */
    @Test void theRangeRegisteredIsTheOneConnectChecks() throws Exception {
        running();
        clientsStatus = 200;
        infoVersion = "0.4.9";
        SharedServer.connect(options().clientVersion("0.4.7").client("org.example.app", "App").build(), env());
        assertEquals("[0.4.7,0.5)", org.fornax4j.api.internal.Json.get(
                org.fornax4j.api.internal.Json.parse(registrations.getFirst().substring("POST ".length())), "versions"));
    }

    /** Without a client, nothing is registered and no request is labelled. */
    @Test void withoutAClientNothingIsRegisteredOrLabelled() throws Exception {
        running();
        clientsStatus = 200;
        try (Fornax fornax = Fornax.shared(options().build())) {
            assertEquals(List.of(), fornax.models());
        }
        assertEquals(List.of(), registrations);
        assertTrue(labels.stream().allMatch(l -> l.endsWith(" null")), labels.toString());
    }

    /** A server from before registration answers 404: it is joined all the same, and its requests still labelled. */
    @Test void aServerWithoutTheRouteIsStillJoined() throws Exception {
        running();
        clientsStatus = 404;
        Options o = options().client("org.example.app", "Example App").build();
        assertEquals(port, SharedServer.connect(o, env()).port());
        try (Fornax fornax = Fornax.shared(o)) {
            assertEquals(List.of(), fornax.models());
        }
        assertTrue(labels.contains("/v1/models org.example.app"), labels.toString());
    }

    /** A registration the server refuses, or fails, never fails connect. */
    @Test void aFailedRegistrationDoesntFailConnect() throws Exception {
        running();
        for (int status : new int[]{400, 401, 409, 500, 503}) {
            clientsStatus = status;
            registrations.clear();
            assertEquals(port, SharedServer.connect(options().client("org.example.app", "App").build(), env()).port(),
                    String.valueOf(status));
            assertEquals(1, registrations.size(), "tried: " + status);
        }
        // and one that doesn't answer at all: the stand-in gone once attested
        clientsStatus = 200;
        var s = SharedServer.connect(options().client("org.example.app", "App").build(), env());
        server.stop(0);
        assertDoesNotThrow(() -> SharedServer.register(s, options().client("org.example.app", "App").build(),
                System.nanoTime() + Duration.ofSeconds(2).toNanos()));
    }

    /** The builder checks the id and name as the server does, and takes both or neither. */
    @Test void theClientIsCheckedAsTheServerChecksIt() {
        assertThrows(IllegalArgumentException.class, () -> Options.builder().client("app", "App"));
        assertThrows(IllegalArgumentException.class, () -> Options.builder().client("org.example.app", ""));
        assertThrows(IllegalArgumentException.class, () -> Options.builder().client("org.example.app", "Bell\u0007"));
        assertThrows(IllegalArgumentException.class, () -> Options.builder().client("org.example.app", "a".repeat(101)));
        assertThrows(IllegalArgumentException.class, () -> Options.builder().client("org." + "a".repeat(197), "App"));
        assertThrows(IllegalArgumentException.class, () -> Options.builder().client("org.example.app", null));
        assertThrows(IllegalArgumentException.class, () -> Options.builder().client(null, "App"));
        Options o = Options.builder().client("org.example.app", "App").build();
        assertEquals("org.example.app", o.clientId());
        assertEquals("App", o.clientName());
        assertNull(Options.builder().client("org.example.app", "App").client(null, null).build().clientId(), "unset");
        assertTrue(o.toString().contains("client=org.example.app"), o.toString());
    }
}
