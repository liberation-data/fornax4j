package org.fornax4j.cli;

import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.SharedLocations;
import org.fornax4j.api.internal.InstallRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * {@code SharedServer.connect()} (#939) against the real launcher: the installed distribution's bin/fornax
 * ({@code installDist}, which the test task runs first), named as an app names its bundled one, in an app whose home
 * has nothing installed so that it is the one used, starting a real {@code fornax server --detach} on the CPU,
 * offline with an empty cache (no model, so no engine loads) and a data directory under tmp. Each app is a JVM of its
 * own ({@link ConnectMain}) that quits once connected. Every launcher is reached through a wrapper that adds
 * {@code --port=0}, so a server on the default port (a real one, on a developer's machine) is never in the way, and
 * counts its runs. The route is a session of its own
 * ({@code -Dfornax.detach.route=session} in {@code JAVA_OPTS}), so no test touches the user's systemd. Every server a
 * test starts is stopped after it.
 */
@EnabledOnOs(value = {OS.LINUX, OS.MAC}, disabledReason = "--detach is for Linux and macOS")
class SharedServerLaunchTest {
    @TempDir Path tmp;

    /** The pids of the servers started, stopped after each test, pass or fail. */
    private final List<Long> started = new ArrayList<>();

    @AfterEach
    void stopServers() {
        ServerDiscovery.read(ServerDiscovery.file(data())).ifPresent(s -> started.add(s.pid()));
        for (long pid : started)
            ProcessHandle.of(pid).ifPresent(p -> {
                p.destroy();   // SIGTERM: it stops as it does at Ctrl-C
                try { p.onExit().get(20, TimeUnit.SECONDS); }
                catch (Exception e) { p.destroyForcibly(); }
            });
    }

    Path data() { return tmp.resolve("data"); }

    static Path install() { return LauncherTest.install().toAbsolutePath(); }

    /** This JVM's java, which the launcher runs as FORNAX_JAVA: the one the tests build for. */
    static String java() { return ProcessHandle.current().info().command().orElseThrow(); }

    /** A wrapper at {@code at} that counts its runs in {@code at.runs} and runs {@code launcher} with --port=0. */
    Path wrapper(Path at, Path launcher) throws IOException {
        Files.createDirectories(at.getParent());
        Files.writeString(at, "#!/bin/sh\necho run >> '" + at + ".runs'\nexec '" + launcher + "' \"$@\" --port=0\n");
        Files.setPosixFilePermissions(at, PosixFilePermissions.fromString("rwx------"));
        return at;
    }

    Path launcher() throws IOException { return wrapper(tmp.resolve("launcher/fornax"), install().resolve("bin/fornax")); }

    static int runs(Path wrapper) throws IOException {
        Path f = Path.of(wrapper + ".runs");
        return Files.exists(f) ? Files.readAllLines(f).size() : 0;
    }

    /**
     * An app's JVM, connecting with {@code launcher} as its bundled one. An installed launcher comes before an app's
     * own, so the app is given an account home of its own under tmp, where nothing is installed: by the tests'
     * stand-in ({@link TestAccountHome}), as the account's home comes from the passwd entry, never {@code user.home}
     * or {@code HOME}, for the app and, by {@code JAVA_OPTS} and {@code FORNAX_CLI_LIB}, the launcher; and none of the
     * variables that move install.sh's paths or name a launcher in place of the app's.
     */
    ProcessBuilder app(Path launcher) throws IOException {
        Path home = Files.createDirectories(tmp.resolve("home"));
        TestAccountHome.point(home, home);
        var pb = ChildJvm.builder(tmp, "-Duser.home=" + home, ConnectMain.class.getName(), launcher.toString(), "120");
        pb.environment().put("HOME", home.toString());
        pb.environment().keySet().removeAll(List.of("XDG_DATA_HOME", "FORNAX_HOME", "FORNAX_BIN_DIR",
                "FORNAX_SERVER_COMMAND"));
        pb.environment().put("FORNAX_JAVA", java());
        pb.environment().put("FORNAX_CLI_LIB", TestAccountHome.lib(tmp, install()).toString());
        pb.environment().put("JAVA_OPTS", DetachTest.SESSION + " -Duser.home=" + home);
        pb.environment().remove("FORNAX_OPTS");
        return pb;
    }

    record Run(int code, String out, String err) {
        @Override public String toString() { return "exit " + code + "\nstdout:\n" + out + "stderr:\n" + err; }

        long pid() {
            Matcher m = Pattern.compile("(?m)^pid (\\d+)$").matcher(out);
            assertTrue(m.find(), this::toString);
            return Long.parseLong(m.group(1));
        }
    }

    /** Starts {@code pb}, its stdout read and its stderr to a file. */
    record Started(Process p, StringBuffer out, Thread reader, Path err) {}

    Started begin(ProcessBuilder pb) throws IOException {
        Path errFile = Files.createTempFile(tmp, "stderr", ".txt");
        pb.redirectErrorStream(false).redirectError(errFile.toFile());
        Process p = pb.start();
        var out = new StringBuffer();
        return new Started(p, out, ChildJvm.read(p, out, null, new CompletableFuture<>()), errFile);
    }

    Run finish(Started s) throws Exception {
        try {
            assertTrue(s.p().waitFor(3, TimeUnit.MINUTES), s.out()::toString);
            assertTrue(s.reader().join(java.time.Duration.ofSeconds(10)), s.out()::toString);
            ServerDiscovery.read(ServerDiscovery.file(data())).ifPresent(f -> started.add(f.pid()));
            var run = new Run(s.p().exitValue(), s.out().toString(), Files.readString(s.err()));
            Matcher named = Pattern.compile("\\(pid (\\d+)\\)").matcher(run.err());
            while (named.find()) started.add(Long.parseLong(named.group(1)));
            return run;
        } finally {
            s.p().descendants().forEach(d -> started.add(d.pid()));
            s.p().destroyForcibly();
        }
    }

    Run connect(Path launcher) throws Exception { return finish(begin(app(launcher))); }

    /** The server an app started outlives the app, and the data directory attests it; a second app joins it. */
    @Test
    void theServerAnAppStartsOutlivesItAndTheNextAppJoinsIt() throws Exception {
        Path launcher = launcher();
        Run first = connect(launcher);
        assertEquals(0, first.code(), first::toString);
        long pid = first.pid();
        started.add(pid);
        assertTrue(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "it outlives the app: " + first);
        assertEquals(pid, ServerDiscovery.find(data()).orElseThrow().pid(), "attested");
        assertEquals(1, runs(launcher));
        String version = System.getProperty("fornax.cli.version");
        assertTrue(first.out().contains("version " + version), first::toString);
        // the client's version, from fornax-api's manifest, as the default range's lower bound: the check ran
        assertTrue(first.out().contains("versions=[" + version + ","), first::toString);

        Run second = connect(launcher);
        assertEquals(0, second.code(), second::toString);
        assertEquals(pid, second.pid(), "the same server");
        assertEquals(1, runs(launcher), "nothing started for the second app");
    }

    /** Two apps that start one at once end up on one server: the second server exits as already running. */
    @Test
    void twoAppsAtOnceEndWithOneServer() throws Exception {
        Path launcher = launcher();
        Started a = begin(app(launcher)), b = begin(app(launcher));
        Run ra = finish(a), rb = finish(b);
        assertEquals(0, ra.code(), ra::toString);
        assertEquals(0, rb.code(), rb::toString);
        assertEquals(ra.pid(), rb.pid(), "one server for both:\n" + ra + "\n" + rb);
        assertTrue(runs(launcher) >= 1 && runs(launcher) <= 2, "each app ran it at most once");
        started.add(ra.pid());
        assertEquals(ra.pid(), ServerDiscovery.find(data()).orElseThrow().pid());
        if (OS.LINUX.isCurrentOs()) assertEquals(List.of(ra.pid()), servers(), "no second server left running");
    }

    /**
     * An app's own launcher, rendered as an app that bundles Fornax4j renders bin/fornax (its java and jars filled
     * in), with nothing installed: the server is started through it, and runs as it says.
     */
    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "the server's command line is read from /proc")
    void anAppsBundledLauncherStartsTheServer() throws Exception {
        Path bundled = tmp.resolve("app/bin/fornax");
        Files.createDirectories(bundled.getParent());
        String script = Files.readString(install().resolve("bin/fornax"), StandardCharsets.UTF_8);
        for (var e : Map.of("@FORNAX_JAVA@", java(), "@FORNAX_CLI_LIB@", install().resolve("lib").toString()).entrySet())
            script = script.replace("'" + e.getKey() + "'", "'" + e.getValue() + "'");
        Files.writeString(bundled, script);
        Files.setPosixFilePermissions(bundled, PosixFilePermissions.fromString("rwx------"));
        Path launcher = wrapper(tmp.resolve("app/bin/fornax-for-test"), bundled);

        var pb = app(launcher);
        pb.environment().remove("FORNAX_JAVA");   // the bundled launcher's own java, as rendered
        pb.environment().put("JAVA_HOME", "/nonexistent");
        Run run = finish(begin(pb));
        assertEquals(0, run.code(), run::toString);
        long pid = run.pid();
        started.add(pid);
        String cmdline = Files.readString(Path.of("/proc", Long.toString(pid), "cmdline")).replace('\0', ' ');
        assertTrue(cmdline.contains("-Dfornax.launcher=" + bundled.toRealPath()), cmdline);
        assertTrue(cmdline.startsWith(java() + " "), cmdline);
        assertEquals(pid, ServerDiscovery.find(data()).orElseThrow().pid());
    }

    /**
     * An app with a home and a Hugging Face cache of its own (#1261) starts the shared server on the account's data
     * directory and the account's cache, not its own, by the launcher the account's install record names: its
     * {@code HOME} and {@code user.home} are a sandbox's, its {@code PATH} has no fornax, and the app bundles none
     * (its {@code serverCommand} names nothing there). Discovery in the account's data directory finds the server, a
     * model in the account's cache is listed, and an app in another sandbox joins it. The account's home is faked by
     * the tests' stand-in for the passwd entry ({@link TestAccountHome}, told by a file in the sandbox's home), for the
     * app and, by the installed launcher's own settings ({@link #installed}), the launcher and the server; nothing else
     * says where the account is. The app's FORNAX_JAVA, FORNAX_CLI_LIB and JAVA_OPTS name nothing that works, and
     * reach neither (#1261): the shared server's launcher is given only what the allowlist passes.
     */
    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "the server's environment is read from /proc")
    void aSandboxedAppStartsTheAccountsServerOnTheAccountsCache() throws Exception {
        assumeFalse(Files.exists(Path.of("/etc/fornax4j", SharedLocations.FILE)), "a machine config here decides");
        Path account = Files.createDirectories(tmp.resolve("account"));
        Path accountData = ServerDiscovery.defaultDataDir("Linux", n -> null, account.toString());
        Path accountCache = account.resolve(".cache/huggingface");
        ModelsTest.put(accountCache.resolve("hub"), "Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf");
        Path launcher = wrapper(tmp.resolve("launcher/fornax"), installed(account));
        Path versions = Files.createDirectories(account.resolve(".local/share/fornax"));
        Path record = versions.resolve(InstallRecord.FILE);
        Files.writeString(record, "{\"format\": 1, \"launcher\": \"" + launcher + "\", \"version\": \"0.4.9\", "
                + "\"installedBy\": \"install.sh\"}");
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("rw-r--r--"));

        Run first = finish(begin(sandboxed(account, "box1")));
        assertEquals(0, first.code(), first::toString);
        long pid = first.pid();
        started.add(pid);
        var found = ServerDiscovery.find(accountData).orElseThrow(() -> new AssertionError("none in " + accountData));
        assertEquals(pid, found.pid(), "found in the account's data directory");
        assertEquals(1, runs(launcher), "started by the launcher the account's install record names");
        assertFalse(Files.exists(tmp.resolve("box1/data")), "nothing in the app's own XDG_DATA_HOME");
        assertFalse(Files.exists(tmp.resolve("box1/.local/share/fornax/server")), "nothing under the app's own HOME");

        List<String> env = List.of(Files.readString(Path.of("/proc", Long.toString(pid), "environ")).split("\0"));
        assertTrue(env.contains("HF_HOME=" + accountCache), env.toString());
        for (String v : List.of("HF_HUB_CACHE", "XDG_DATA_HOME", "XDG_CACHE_HOME", "FORNAX_CLI_LIB", "FORNAX_JAVA",
                "JAVA_OPTS"))
            assertTrue(env.stream().noneMatch(x -> x.startsWith(v + "=")), v + " " + env);
        String cmdline = Files.readString(Path.of("/proc", Long.toString(pid), "cmdline")).replace('\0', ' ');
        assertFalse(cmdline.contains("-Dapp.option"), "the app's JAVA_OPTS: " + cmdline);

        try (var http = java.net.http.HttpClient.newBuilder().proxy(java.net.http.HttpClient.Builder.NO_PROXY).build()) {
            var models = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(found.openAiBase() + "/models"))
                    .header("Authorization", "Bearer " + found.token().reveal()).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, models.statusCode(), models.body());
            assertTrue(models.body().contains("\"qwen3-0.6b\""), "the account's cache's model: " + models.body());
        }

        Run second = finish(begin(sandboxed(account, "box2")));
        assertEquals(0, second.code(), second::toString);
        assertEquals(pid, second.pid(), "another sandbox joins the same server");
        assertEquals(1, runs(launcher));
    }

    /**
     * The folder of natives for {@link #aStudioStyleInstallsServerFindsItsNativesFolderWithoutALauncher}: the one
     * {@value #STUDIO_NATIVES_ENV} names, read only, when it holds the llama library (a build/native folder, say), so
     * that the server is seen to load them; else an empty folder of the test's, for the command line alone.
     */
    static final String STUDIO_NATIVES_ENV = "FORNAX_TEST_STUDIO_NATIVES";

    /**
     * A Studio-style install (#1404): its natives a folder, not a natives jar, named to a launcher of a version from
     * before {@code -Dfornax.launcher} (as Fornax4j Studio wrote {@code ~/.local/bin/fornax}) as its
     * {@code FORNAX_LIBRARY_PATH}, and no install record. An app's {@code SharedServer.connect()} finds that launcher,
     * which runs {@code server --detach} with no launcher to start the server through again, so the server is this
     * JVM's command line; the shared server's environment drops {@code FORNAX_LIBRARY_PATH}, so the natives reach it
     * as {@code -Dfornax.library.path} on its command line, and it finds them.
     */
    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "the server's command line is read from /proc")
    void aStudioStyleInstallsServerFindsItsNativesFolderWithoutALauncher() throws Exception {
        assumeFalse(Files.exists(Path.of("/etc/fornax4j", SharedLocations.FILE)), "a machine config here decides");
        Path account = Files.createDirectories(tmp.resolve("account"));
        TestAccountHome.point(account, account);
        Path accountData = ServerDiscovery.defaultDataDir("Linux", n -> null, account.toString());
        String given = System.getenv(STUDIO_NATIVES_ENV);
        boolean real = given != null && Path.of(given).isAbsolute()
                && Files.isRegularFile(Path.of(given, System.mapLibraryName("fornax_llama")));
        Path natives = real ? Path.of(given)
                : Files.createDirectories(tmp.resolve("studio/resources/server/native"));
        // the launcher as an older Fornax4j Studio rendered it: no -Dfornax.launcher, so --detach has none to go through
        Path old = tmp.resolve("studio/resources/server/fornax-cli/bin/fornax");
        Files.createDirectories(old.getParent());
        String script = Files.readString(install().resolve("bin/fornax"), StandardCharsets.UTF_8);
        String self = "${self:+\"-D" + Detach.LAUNCHER_PROPERTY + "=$self\"} ";
        assertTrue(script.contains(self), "the launcher passes " + self);
        script = script.replace(self, "");
        for (var e : Map.of("@FORNAX_JAVA@", java(), "@FORNAX_CLI_LIB@", TestAccountHome.lib(tmp, install()).toString(),
                "@FORNAX_LIBRARY_PATH@", natives.toString()).entrySet())
            script = script.replace("'" + e.getKey() + "'", "'" + e.getValue() + "'");
        script = script.replaceFirst("\n", "\nJAVA_OPTS='" + DetachTest.SESSION + " -Duser.home=" + account + "'\n");
        Files.writeString(old, script);
        Files.setPosixFilePermissions(old, PosixFilePermissions.fromString("rwx------"));
        Path launcher = wrapper(account.resolve(".local/bin/fornax"), old);

        Run run = finish(begin(sandboxed(account, "box1")));
        assertEquals(0, run.code(), run::toString);
        long pid = run.pid();
        started.add(pid);
        assertEquals(1, runs(launcher), "started by ~/.local/bin/fornax");
        var found = ServerDiscovery.find(accountData).orElseThrow(() -> new AssertionError("none in " + accountData));
        assertEquals(pid, found.pid());
        List<String> cmdline = List.of(Files.readString(Path.of("/proc", Long.toString(pid), "cmdline")).split("\0"));
        assertTrue(cmdline.contains("-Dfornax.library.path=" + natives), cmdline.toString());
        assertTrue(cmdline.stream().noneMatch(o -> o.startsWith("-D" + Detach.LAUNCHER_PROPERTY + "=")),
                "no launcher to go through: " + cmdline);
        List<String> env = List.of(Files.readString(Path.of("/proc", Long.toString(pid), "environ")).split("\0"));
        assertTrue(env.stream().noneMatch(x -> x.startsWith("FORNAX_LIBRARY_PATH=")), "never in its environment");
        if (!real) return;
        // the natives load: the llama library lists the devices, and the log says none is missing
        try (var http = java.net.http.HttpClient.newBuilder().proxy(java.net.http.HttpClient.Builder.NO_PROXY).build()) {
            var health = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(found.url() + "/health"))
                    .header("Authorization", "Bearer " + found.token().reveal()).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode(), health.body());
            assertFalse(health.body().contains("\"devices\":[]"), "devices listed: " + health.body());
        }
        // the llama library found; a folder without ONNX Runtime (a build/native one) may say that is missing, and
        // where it looked: the folder, as given
        String log = Files.readString(ServerDiscovery.hostDir(accountData).resolve(Detach.LOG_NAME));
        assertFalse(log.contains("could not find " + System.mapLibraryName("fornax_llama")), log);
        assertFalse(log.contains("searched []"), "a search with no folder: " + log);
    }

    /**
     * An app's JVM in the sandbox {@code box} under tmp: its own {@code HOME} and {@code user.home},
     * {@code HF_HOME}, {@code HF_HUB_CACHE}, {@code XDG_DATA_HOME} and {@code XDG_CACHE_HOME}, a {@code PATH} of the
     * system's folders alone, no {@code FORNAX_DATA_DIR}, so the data directory is the shared server's, and a
     * {@code serverCommand} that names nothing, so only an installed launcher can start one; {@code account} is the
     * account's home, by the tests' stand-in, which a file in the sandbox's home tells.
     */
    ProcessBuilder sandboxed(Path account, String box) throws IOException {
        Path home = Files.createDirectories(tmp.resolve(box));
        TestAccountHome.point(home, account);
        var pb = ChildJvm.builder(tmp, "-Duser.home=" + home, ConnectMain.class.getName(),
                tmp.resolve("no-bundled/fornax").toString(), "120");
        pb.environment().keySet().removeAll(List.of(ServerDiscovery.DATA_DIR_ENV, "FORNAX_HOME", "FORNAX_BIN_DIR",
                "FORNAX_SERVER_COMMAND", "FORNAX_OPTS", "XDG_CONFIG_HOME"));
        // the app's own launcher settings, none of which works: the shared server's launcher is given none of them
        pb.environment().put("FORNAX_CLI_LIB", tmp.resolve("app-lib").toString());
        pb.environment().putAll(Map.of("HOME", home.toString(), "HF_HOME", home.resolve("hf").toString(),
                "HF_HUB_CACHE", home.resolve("hub").toString(), "XDG_DATA_HOME", home.resolve("data").toString(),
                "XDG_CACHE_HOME", home.resolve("cache").toString(), "FORNAX_JAVA", tmp.resolve("app-java").toString(),
                "PATH", "/usr/bin:/bin", "JAVA_OPTS", "-Dapp.option=1 -Duser.home=" + home));
        return pb;
    }

    /**
     * The account's installed launcher: bin/fornax with its java and jars filled in, as an app renders it, and its own
     * JVM options, the session route and the stand-in's {@code user.home}, set in it: an installed launcher carries its
     * settings itself, as the shared server's is given nothing of the app's that would choose them (#1261). Its jars
     * are the distribution's and the stand-in's ({@link TestAccountHome#lib}), so the launcher and the server it
     * starts, through it again, find the account at {@code account}.
     */
    Path installed(Path account) throws IOException {
        TestAccountHome.point(account, account);
        Path at = account.resolve(".local/share/fornax/fornax-cli-test/bin/fornax");
        Files.createDirectories(at.getParent());
        String script = Files.readString(install().resolve("bin/fornax"), StandardCharsets.UTF_8);
        for (var e : Map.of("@FORNAX_JAVA@", java(), "@FORNAX_CLI_LIB@", TestAccountHome.lib(tmp, install()).toString())
                .entrySet())
            script = script.replace("'" + e.getKey() + "'", "'" + e.getValue() + "'");
        script = script.replaceFirst("\n", "\nJAVA_OPTS='" + DetachTest.SESSION + " -Duser.home=" + account + "'\n");
        Files.writeString(at, script);
        Files.setPosixFilePermissions(at, PosixFilePermissions.fromString("rwx------"));
        return at;
    }

    /** The pids of the fornax servers running for this test's data directory: their environment names it. */
    List<Long> servers() {
        String dataDir = ServerDiscovery.DATA_DIR_ENV + "=" + data().toAbsolutePath();
        return ProcessHandle.allProcesses().filter(p -> {
            try {
                String cmd = Files.readString(Path.of("/proc", Long.toString(p.pid()), "cmdline"));
                if (!cmd.contains("org.fornax4j.cli.Main\0server")) return false;
                return List.of(Files.readString(Path.of("/proc", Long.toString(p.pid()), "environ")).split("\0"))
                        .contains(dataDir);
            } catch (IOException | RuntimeException e) {
                return false;   // gone, or another user's
            }
        }).map(ProcessHandle::pid).toList();
    }
}
