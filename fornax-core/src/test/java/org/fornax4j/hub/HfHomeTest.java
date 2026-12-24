package org.fornax4j.hub;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.HfCache;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Where the cache and token are for each environment, as huggingface_hub has them; in a JVM of its own, to set the environment. */
class HfHomeTest {
    @TempDir Path dir;

    /** Prints the cache root and the token file. */
    static final class Print {
        public static void main(String[] args) throws Exception {
            System.out.println("root=" + HfCache.root());
            System.out.println("token=" + HubToken.tokenFile());
            System.out.println("found=/" + HubToken.find().orElse("none"));
            HubToken.found().ifPresent(f -> System.out.println("shown=/" + f));
            if (args.length == 0) return;
            try { FornaxHub.builder().endpoint(URI.create(args[0])).build().plan(ModelSet.of("m", ModelSet.Kind.SONG, "M", "e", ModelSet.Part.of("model", "o/m", "m.gguf"))); }
            catch (HubException e) { System.out.println("refused=/" + e.getMessage()); }
            try { FornaxHub.builder().endpoint(URI.create(args[0])).build().resolve(ModelRef.parse("o/m:m.gguf")); }
            catch (HubException e) { System.out.println("listing=/" + e.getMessage().replace('\n', ' ')); }
            try { RepoIndex.standard().info("o/m", "main"); }
            catch (HubException e) { System.out.println("standard=/" + e.getMessage()); }
            try { FornaxHub.builder().endpoint(URI.create(args[0])).token("hf_secret", " ").build().plan(ModelSet.of("m", ModelSet.Kind.SONG, "M", "e", ModelSet.Part.of("model", "o/m", "m.gguf"))); }
            catch (HubException e) { System.out.println("unnamed=/" + e.getMessage()); }
        }
    }

    /**
     * The standard hub and index, with HF_ENDPOINT as set: the hub's description, a model in the cache, and what a
     * listing, a plan and a fetch that need the Hub say.
     */
    static final class Unusable {
        public static void main(String[] args) throws Exception {
            var hub = FornaxHub.builder().modelFolders(ModelFolders.none()).catalogue(List.of()).build();
            System.out.println("hub=/" + hub);
            System.out.println("cached=" + hub.fetch("o/m:Q8_0", PullListener.NONE).get("gguf"));
            try { RepoIndex.standard().info("o/m", "main"); } catch (IllegalArgumentException e) { System.out.println("standard=/" + e.getMessage()); }
            try { hub.plan(ModelSet.of("n", ModelSet.Kind.SONG, "N", "e", ModelSet.Part.of("model", "o/n", "n.gguf"))); }
            catch (IllegalArgumentException e) { System.out.println("plan=/" + e.getMessage()); }
            try { hub.fetch("o/n:Q8_0", PullListener.NONE); } catch (IllegalArgumentException e) { System.out.println("fetch=/" + e.getMessage()); }
        }
    }

    /** The standard hub, and the shared server's ({@link FornaxHub#forShared}): their Hub, offline and folders. */
    static final class Shared {
        public static void main(String[] args) {
            var hub = FornaxHub.builder().catalogue(List.of()).build();
            var shared = hub.forShared(Path.of("/account/hub"), Path.of("/account/token"), Path.of("/account/sets"),
                    new ModelFolders(List.of(Path.of("/account/comfy"))));
            System.out.println("own=/" + hub + " offline " + hub.offline());
            System.out.println("shared=/" + shared + " offline " + shared.offline());
        }
    }

    /**
     * The shared server's hub reads no HF_ENDPOINT, HF_HUB_OFFLINE or FORNAX_MODEL_DIRS of its environment (#1261): the
     * default Hub, online, and the config's folders. A hub of an app's own keeps all three.
     */
    @Test void theSharedHubReadsNoHubSettingsOrFoldersOfItsEnvironment() throws Exception {
        var m = run(Shared.class, Map.of("HF_HUB_OFFLINE", "1", ModelFolders.ENV, dir.resolve("env-models").toString()),
                "http://mirror.example");
        // read back as paths, so each // is one /
        String own = m.get("own").toString(), shared = m.get("shared").toString();
        assertTrue(own.contains("folders " + dir.resolve("env-models")) && own.contains("mirror.example")
                && own.endsWith("offline true"), m.toString());
        assertTrue(shared.contains("folders /account/comfy, https:/huggingface.co") && shared.endsWith("offline false"),
                m.toString());
        assertFalse(shared.contains("env-models") || shared.contains("mirror"), m.toString());
    }

    Map<String, Path> run(Map<String, String> env, String... args) throws Exception { return run(Print.class, env, args); }

    Map<String, Path> run(Class<?> main, Map<String, String> env, String... args) throws Exception {
        var pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + dir.resolve("home"), "-cp", System.getProperty("java.class.path"), main.getName());
        pb.command().addAll(List.of(args));
        pb.redirectErrorStream(true);
        for (String k : List.of("HF_HUB_CACHE", "HF_HOME", "XDG_CACHE_HOME", "HF_TOKEN_PATH", "HF_TOKEN", "HUGGING_FACE_HUB_TOKEN", "HF_HUB_OFFLINE")) pb.environment().remove(k);
        pb.environment().putAll(env);
        if (args.length > 0) pb.environment().put("HF_ENDPOINT", args[0]);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), out);
        Map<String, Path> m = new java.util.HashMap<>();
        for (String line : out.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) m.put(line.substring(0, eq), Path.of(line.substring(eq + 1).trim()));
        }
        return m;
    }

    @Test void defaultsToTheHomeCache() throws Exception {
        var m = run(Map.of());
        assertEquals(dir.resolve("home/.cache/huggingface/hub"), m.get("root"));
        assertEquals(dir.resolve("home/.cache/huggingface/token"), m.get("token"));
    }

    @Test void followsXdgCacheHomeAsHfDoes() throws Exception {
        var m = run(Map.of("XDG_CACHE_HOME", dir.resolve("xdg").toString()));
        assertEquals(dir.resolve("xdg/huggingface/hub"), m.get("root"));
        assertEquals(dir.resolve("xdg/huggingface/token"), m.get("token"));
    }

    @Test void hfHomeThenHfHubCacheWin() throws Exception {
        var m = run(Map.of("XDG_CACHE_HOME", dir.resolve("xdg").toString(), "HF_HOME", dir.resolve("hf").toString()));
        assertEquals(dir.resolve("hf/hub"), m.get("root"));
        assertEquals(dir.resolve("hf/token"), m.get("token"));
        m = run(Map.of("HF_HOME", dir.resolve("hf").toString(), "HF_HUB_CACHE", dir.resolve("cache").toString(),
                "HF_TOKEN_PATH", dir.resolve("t").toString()));
        assertEquals(dir.resolve("cache"), m.get("root"));
        assertEquals(dir.resolve("t"), m.get("token"));
    }

    @Test void readsTheLegacyTokenVariableAfterHfToken() throws Exception {
        assertEquals(Path.of("/none"), run(Map.of()).get("found"));
        assertEquals(Path.of("/hf_old"), run(Map.of("HUGGING_FACE_HUB_TOKEN", "hf_old")).get("found"));
        assertEquals(Path.of("/hf_new"), run(Map.of("HF_TOKEN", "hf_new", "HUGGING_FACE_HUB_TOKEN", "hf_old")).get("found"));
    }

    /** Which token was refused, so that the user knows which to replace; never the token. */
    @Test void aRefusalSaysWhereTheTokenCameFrom() throws Exception {
        var hub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        hub.createContext("/", ex -> { ex.sendResponseHeaders(403, -1); ex.close(); });
        hub.start();
        try {
            String endpoint = "http://127.0.0.1:" + hub.getAddress().getPort();
            Path file = Files.writeString(dir.resolve("login"), "hf_secret");
            for (var env : List.of(Map.of("HF_TOKEN", "hf_secret", "HF_TOKEN_PATH", file.toString()),
                    Map.of("HUGGING_FACE_HUB_TOKEN", "hf_secret"), Map.of("HF_TOKEN_PATH", file.toString()))) {
                var m = run(env, endpoint);
                String from = env.containsKey("HF_TOKEN") ? "HF_TOKEN" : env.containsKey("HUGGING_FACE_HUB_TOKEN") ? "HUGGING_FACE_HUB_TOKEN" : "'" + file + "'";
                String refused = m.get("refused").toString();
                assertTrue(refused.contains("The token from " + from + " was sent"), refused);
                assertTrue(m.get("listing").toString().contains("The token from " + from + " was sent"), m.toString());
                assertTrue(m.get("standard").toString().contains("The token from " + from + " was sent"), m.toString());
                assertTrue(m.get("unnamed").toString().contains("A token was sent."), m.toString());
                assertFalse(m.get("listing").toString().contains("hf_secret"), m.toString());
                assertFalse(refused.contains("hf_secret") || m.get("shown").toString().contains("hf_secret"), m.toString());
            }
            String none = run(Map.of(), endpoint).get("refused").toString();
            assertTrue(none.contains("then set HF_TOKEN"), none);

            // two lines; and the byte order mark some editors put first, which isn't a space to trim
            for (String text : List.of("hf_secret\nhf_other", "\ufeffhf_secret")) {
                var bad = run(Map.of("HF_TOKEN_PATH", Files.writeString(file, text).toString()), endpoint);
                for (String at : List.of("refused", "listing", "standard")) {   // refused with our own message, which doesn't repeat the token
                    assertTrue(bad.get(at).toString().contains("The token from '" + file + "'"), bad.toString());
                    assertFalse(bad.get(at).toString().contains("hf_"), bad.toString());
                }
            }
        } finally { hub.stop(0); }
    }

    /** An HF_ENDPOINT that can't be used doesn't stop the standard hub: the cache is served, and the Hub refused unrepeated. */
    @Test void anUnusableHfEndpointStillServesTheCache() throws Exception {
        String commit = "0123456789abcdef0123456789abcdef01234567";
        Path model = dir.resolve("cache/models--o--m/snapshots/" + commit + "/m-Q8_0.gguf");
        Files.createDirectories(model.getParent());
        Files.write(model, new byte[] {1});
        Files.writeString(Files.createDirectories(dir.resolve("cache/models--o--m/refs")).resolve("main"), commit);
        String password = "pa55-in-the-endpoint";
        var refusals = Map.of("someone:" + password + "@hub.example", "/HF_ENDPOINT has no host; set it to a URL that starts with https://, such as https://huggingface.co",
                "https://someone:" + password + "@hub example", "/HF_ENDPOINT isn't a URL; set it to one such as https://huggingface.co");
        for (var bad : refusals.entrySet()) {
            var m = run(Unusable.class, Map.of("HF_HUB_CACHE", dir.resolve("cache").toString()), bad.getKey());
            assertEquals(model, m.get("cached"), m.toString());
            assertFalse(m.toString().contains(password), m.toString());
            assertTrue(m.get("hub").toString().contains("an unusable Hub URL"), m.toString());
            for (String use : List.of("standard", "plan", "fetch"))
                assertEquals(Path.of(bad.getValue()), m.get(use), use + " " + m);
        }
    }

    @Test void aLeadingTildeIsTheHomeDirectory() throws Exception {
        var m = run(Map.of("HF_HOME", "~/hf", "HF_HUB_CACHE", "~/big/hub"));
        assertEquals(dir.resolve("home/big/hub"), m.get("root"), "not a folder named ~ in the working directory");
        assertEquals(dir.resolve("home/hf/token"), m.get("token"));
    }
}
