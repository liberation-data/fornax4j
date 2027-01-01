package org.fornax4j.cli;

import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.SharedLocations;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * {@code fornax server} in the foreground, in a JVM of its own (#1261): one for the shared server's data directory
 * reads the account's model cache whatever its HF_HOME and HF_HUB_CACHE say, and names the variables it ignored and an
 * older data directory left under XDG_DATA_HOME (not on macOS, which it never moved); one of its own
 * (FORNAX_DATA_DIR) keeps its environment's cache; and a shared server's config that isn't taken fails the shared one
 * but only warns one of its own. The account's home is
 * faked by the tests' stand-in for the passwd entry ({@link TestAccountHome}, told by a file in the sandbox's home),
 * while {@code HOME} and {@code user.home} are the sandbox's; offline, no model loaded.
 */
@EnabledOnOs(value = {OS.LINUX, OS.MAC}, disabledReason = "the fake account's folders are checked as POSIX ones")
class SharedServerForegroundTest {
    @TempDir Path tmp;

    Path account() { return tmp.resolve("account"); }

    Path accountData() {
        return ServerDiscovery.defaultDataDir(System.getProperty("os.name"), n -> null, account().toString());
    }

    /** {@code fornax server --port 0} as the account, in the sandbox {@code box}'s HF_HOME and HF_HUB_CACHE. */
    ProcessBuilder server(boolean shared) throws Exception {
        assumeFalse(Files.exists(Path.of("/etc/fornax4j", SharedLocations.FILE)), "a machine config here decides");
        Files.createDirectories(account());
        Path box = Files.createDirectories(tmp.resolve("box"));
        TestAccountHome.point(box, account());
        var pb = ChildJvm.builder(tmp, "-Duser.home=" + box, Main.class.getName(), "server", "--port", "0");
        pb.environment().put("HOME", box.toString());
        if (shared) pb.environment().remove(ServerDiscovery.DATA_DIR_ENV);
        pb.environment().put("HF_HOME", tmp.resolve("box/hf").toString());
        pb.environment().put("HF_HUB_CACHE", tmp.resolve("box/hub").toString());
        pb.environment().put("XDG_DATA_HOME", tmp.resolve("box/data").toString());
        return pb;
    }

    record Served(Process p, StringBuffer out) {}

    Served serve(ProcessBuilder pb) throws Exception {
        Process p = pb.start();
        var out = new StringBuffer();
        var up = new CompletableFuture<Void>();
        ChildJvm.read(p, out, "http://127.0.0.1:", up);
        up.get(2, TimeUnit.MINUTES);
        assertTrue(p.isAlive(), out::toString);
        return new Served(p, out);
    }

    static String models(Path dataDir) throws Exception {
        var s = ServerDiscovery.find(dataDir).orElseThrow(() -> new AssertionError("no server in " + dataDir));
        try (var http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            var r = http.send(HttpRequest.newBuilder(URI.create(s.openAiBase() + "/models"))
                    .header("Authorization", "Bearer " + s.token().reveal()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            return r.body();
        }
    }

    @Test void theSharedServerReadsTheAccountsCacheAndSaysWhatItIgnored() throws Exception {
        ModelsTest.put(account().resolve(".cache/huggingface/hub"), "Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf");
        Path older = Files.createDirectories(tmp.resolve("box/data/fornax/server"));
        var s = serve(server(true));
        try {
            String said = s.out().toString();
            assertTrue(said.contains("ignoring HF_HUB_CACHE=" + tmp.resolve("box/hub") + ", HF_HOME="
                    + tmp.resolve("box/hf") + ", which name another cache"), said);
            // the older one under XDG_DATA_HOME: only where XDG_DATA_HOME moved it, so not on macOS, whose data
            // directory was always ~/Library/Application Support's (Server.formerDataDir, #1281)
            if (OS.MAC.isCurrentOs()) assertFalse(said.contains("the one it used before"), said);
            else assertTrue(said.contains("the one it used before, " + older + ", is left as it is"), said);
            assertTrue(models(accountData()).contains("\"qwen3-0.6b\""), "the account's cache's model");
            assertFalse(Files.exists(tmp.resolve("box/hub")), "nothing made in the sandbox's cache");
        } finally {
            s.p().destroyForcibly();
        }
    }

    @Test void aServerOfItsOwnKeepsItsEnvironmentsCache() throws Exception {
        ModelsTest.put(tmp.resolve("box/hub"), "Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf");
        var s = serve(server(false));   // FORNAX_DATA_DIR: tmp/data
        try {
            assertFalse(s.out().toString().contains("ignoring"), s.out()::toString);
            assertTrue(models(tmp.resolve("data")).contains("\"qwen3-0.6b\""), "its own cache's model");
        } finally {
            s.p().destroyForcibly();
        }
    }

    /**
     * A model the shared server can't download from its config's hub-endpoint (#1274) fails naming that Hub, the one
     * it asked, not HF_ENDPOINT's, which it didn't, and saying to set offline in its config, as HF_HUB_OFFLINE doesn't
     * reach it.
     */
    @Test void aModelItCantDownloadNamesTheConfigsHub() throws Exception {
        cantReachTheConfigsHub("qwen3-0.6b");
    }

    /** So does a Hub reference the catalogue doesn't know, which the server resolves as it loads it (#1274). */
    @Test void aReferenceItCantDownloadNamesTheConfigsHub() throws Exception {
        cantReachTheConfigsHub("acme/unknown-GGUF:Q4_K_M");
    }

    private void cantReachTheConfigsHub(String model) throws Exception {
        int port;
        try (var s = new java.net.ServerSocket(0)) { port = s.getLocalPort(); }   // closed again: nothing listens
        var pb = server(true);
        pb.command().addAll(java.util.List.of("-m", model));
        pb.environment().put("HF_ENDPOINT", "http://127.0.0.1:1");
        Path config = Files.createDirectories(SharedLocations.userConfigDir(System.getProperty("os.name"),
                account().toString())).resolve(SharedLocations.FILE);
        Files.writeString(config, "hub-endpoint = http://127.0.0.1:" + port + "\n");

        Process p = pb.start();
        var out = new StringBuffer();
        Thread reader = ChildJvm.read(p, out, null, new CompletableFuture<>());
        try {
            assertTrue(p.waitFor(2, TimeUnit.MINUTES), out::toString);
            reader.join();
            assertEquals(1, p.exitValue(), out::toString);
            assertTrue(out.toString().contains("couldn't reach http://127.0.0.1:" + port + " ("), out::toString);
            assertTrue(out.toString().contains("with offline = true in " + config + ", Fornax4j uses only what is "
                    + "already downloaded"), out::toString);
            assertFalse(out.toString().contains("HF_HUB_OFFLINE"), out::toString);
            assertFalse(out.toString().contains("java.net."), out::toString);
        } finally {
            p.destroyForcibly();
        }
    }

    /**
     * A model the shared server can't download because its config says offline = true (#1274) fails with the Hub's
     * refusal as it is worded, naming the file, not as an exception's class and message.
     */
    @Test void aModelItCantDownloadOfflineSaysWhyInWords() throws Exception {
        var pb = server(true);
        pb.command().addAll(java.util.List.of("-m", "qwen3-0.6b"));
        Path config = Files.createDirectories(SharedLocations.userConfigDir(System.getProperty("os.name"),
                account().toString())).resolve(SharedLocations.FILE);
        Files.writeString(config, "offline = true\n");

        Process p = pb.start();
        var out = new StringBuffer();
        Thread reader = ChildJvm.read(p, out, null, new CompletableFuture<>());
        try {
            assertTrue(p.waitFor(2, TimeUnit.MINUTES), out::toString);
            reader.join();
            assertEquals(1, p.exitValue(), out::toString);
            assertTrue(out.toString().contains("offline = true in " + config), out::toString);
            assertFalse(out.toString().contains("HubException"), out::toString);
        } finally {
            p.destroyForcibly();
        }
    }

    @Test void aMalformedConfigFailsTheSharedServerAndWarnsOneOfItsOwn() throws Exception {
        Path config = Files.createDirectories(SharedLocations.userConfigDir(System.getProperty("os.name"),
                account().toString())).resolve(SharedLocations.FILE);
        Files.writeString(config, "model_cache = /x\n");

        Process p = server(true).start();
        var out = new StringBuffer();
        Thread reader = ChildJvm.read(p, out, null, new CompletableFuture<>());
        try {
            assertTrue(p.waitFor(2, TimeUnit.MINUTES), out::toString);
            reader.join();
            assertEquals(1, p.exitValue(), out::toString);
            assertTrue(out.toString().contains("fornax server: the Fornax4j shared server's config " + config
                    + " has the key model_cache"), out::toString);
        } finally {
            p.destroyForcibly();
        }

        var s = serve(server(false));
        try {
            assertTrue(s.out().toString().contains("[fornax] warning: the Fornax4j shared server's config " + config),
                    s.out()::toString);
            assertTrue(s.out().toString().contains("is named, so it starts as a server of its own"), s.out()::toString);
        } finally {
            s.p().destroyForcibly();
        }
    }
}
