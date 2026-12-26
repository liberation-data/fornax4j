package org.fornax4j.cli;

import org.fornax4j.api.SharedLocations;
import org.fornax4j.api.internal.AccountHome;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.RepoIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The shared server's places as fornax-cli takes them (#1261), in process: which cache the CLI's own commands use and
 * say, which server is the shared one when a config isn't taken, the line about an older data directory, and the line
 * about the variables a shared server ignores. Every config is under tmp.
 */
class SharedCacheTest {
    @TempDir Path tmp;

    String home() { return tmp.resolve("account").toString(); }

    SharedLocations defaults() {
        return SharedLocations.resolve(tmp.resolve("etc"), tmp.resolve("account/.config/fornax4j"), "Linux", home());
    }

    SharedLocations configured(String config) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("account/.config/fornax4j"));
        Files.writeString(dir.resolve(SharedLocations.FILE), config);
        return SharedLocations.resolve(tmp.resolve("etc"), dir, "Linux", home());
    }

    /** The account's fine-tune sets, under tmp: never the real account's. */
    Path sets() { return tmp.resolve("account/.local/share/fornax/sets"); }

    /** {@link CliCache#choose} with the tests' account's sets. */
    CliCache choose(java.util.function.Supplier<SharedLocations> shared, java.util.function.Function<String, String> env,
            PrintStream err) {
        return CliCache.choose(shared, this::sets, env, err);
    }

    final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    final PrintStream err = new PrintStream(bytes, true, StandardCharsets.UTF_8);

    String said() { return bytes.toString(StandardCharsets.UTF_8); }

    // ---- the CLI's own commands' cache ----

    /**
     * A config that names a model-cache wins over HF_HOME: what is pulled is what the shared server serves; HF_HOME,
     * naming another, is warned of, with the shared server's own words.
     */
    @Test void aConfiguredModelCacheIsTheCommandsCache() throws Exception {
        var l = configured("model-cache = " + tmp.resolve("models") + "\n");
        var c = choose(() -> l, Map.of("HF_HOME", "/elsewhere")::get, err);
        assertEquals(tmp.resolve("models/hub"), c.root());
        assertEquals("shared-server.properties (" + tmp.resolve("account/.config/fornax4j/shared-server.properties") + ")",
                c.why());
        assertEquals(tmp.resolve("models/token"), c.tokenFile(), "the shared model cache's token, never HF_TOKEN's");
        assertEquals("[fornax] warning: " + l.ignoredVariables(Map.of("HF_HOME", "/elsewhere")::get, sets()) + "\n",
                said().replace(System.lineSeparator(), "\n"));
    }

    /**
     * A config that sets data-dir doesn't move the commands' sets (#1275; moving them is #1330): they are the
     * account's, as the shared server's are, by the commands' own choice, FornaxHome.sharedSets, not the tests'
     * stand-in. A set in the data-dir's sets folder doesn't draw them there.
     */
    @Test void aConfiguredDataDirLeavesTheCommandsSetsTheAccounts() throws Exception {
        Path srv = tmp.resolve("srv");
        Files.createDirectories(srv.resolve("sets"));
        Files.writeString(srv.resolve("sets/b.json"), "{}");
        var l = configured("data-dir = " + srv + "\n");
        assertEquals(srv, l.dataDir(), "the config is read");
        assertEquals(SharedLocations.accountSets(System.getProperty("os.name"),
                org.fornax4j.api.internal.AccountHome.home()), CliCache.choose(() -> l, Map.<String, String>of()::get, err)
                .sets());
    }

    /**
     * With none named, the shared server's default, as the server resolves it (#1261), never the environment's:
     * HF_HOME, HF_HUB_CACHE, XDG_CACHE_HOME, FORNAX_HOME and FORNAX_MODEL_DIRS move nothing, and are warned of, once.
     */
    @Test void withNoneNamedTheSharedServersDefaultIsTheCommandsCache() {
        var l = defaults();
        Map<String, String> env = Map.of("HF_HOME", "/hf", "HF_HUB_CACHE", "/h", "XDG_CACHE_HOME", "/x",
                "FORNAX_HOME", "/f", "FORNAX_MODEL_DIRS", "/comfy");
        var c = choose(() -> l, env::get, err);
        assertEquals(tmp.resolve("account/.cache/huggingface/hub"), c.root());
        assertEquals(CliCache.SHARED_DEFAULT, c.why());
        assertEquals(tmp.resolve("account/.cache/huggingface/token"), c.tokenFile());
        assertEquals(List.of(), c.folders());
        assertEquals(CliCache.SHARED_DEFAULT, c.foldersWhy());
        assertEquals(sets(), c.sets());
        String warned = said();
        assertEquals(1, warned.lines().count(), warned);
        assertEquals("[fornax] warning: " + l.ignoredVariables(env::get, sets()), warned.strip());
        assertTrue(warned.contains("HF_HUB_CACHE=/h, HF_HOME=/hf") && !warned.contains("FORNAX_HOME"),
                "a FORNAX_HOME with no sets, install.sh's place for the versions, is unsaid: " + warned);

        bytes.reset();
        var quiet = choose(() -> l, Map.<String, String>of()::get, err);
        assertEquals(c, quiet, "the same, whatever the environment says");
        assertEquals("", said(), "nothing set: nothing to say");
    }

    /** The commands' hub reads and pulls into the shared server's cache, with its sets. */
    @Test void theCommandsHubIsOnTheSharedServersCacheAndSets() {
        var c = choose(this::defaults, Map.<String, String>of("HF_HOME", "/hf")::get, err);
        var hub = c.hub();
        assertEquals(tmp.resolve("account/.cache/huggingface/hub"), hub.cacheRoot());
        assertEquals(List.of(), hub.modelFolders().dirs());
    }

    /**
     * The commands ask the Hub the shared server's config names, offline where it says so (#1274), and fornax info
     * says so and where from; but a command's own HF_ENDPOINT or HF_HUB_OFFLINE wins, each apart, as what that one
     * command was asked. With neither in a config, the environment's, as before.
     */
    @Test void theCommandsAskTheConfigsHubUnlessTheirOwnEnvironmentNamesOne() throws Exception {
        var l = configured("hub-endpoint = https://mirror.example/hf\noffline = true\n");
        String file = "shared-server.properties (" + tmp.resolve("account/.config/fornax4j/shared-server.properties") + ")";
        var c = choose(() -> l, Map.<String, String>of()::get, err);
        var hub = c.hub();
        assertEquals(URI.create("https://mirror.example/hf"), hub.endpoint());
        assertTrue(hub.offline());
        String refused = assertThrows(org.fornax4j.hub.HubException.class, () -> hub.index().info("o/m", "main")).getMessage();
        assertTrue(refused.contains("offline = true in " + tmp.resolve("account/.config/fornax4j/shared-server.properties")),
                "the refusal names the file that made it offline: " + refused);
        assertEquals("hub-endpoint from " + file + "; offline = true from " + file, c.hubWhy());
        assertEquals("Hub       https://mirror.example/hf, offline (hub-endpoint from " + file + "; offline = true from " + file
                + ")", Info.hubLine(hub, c.hubWhy()));

        var own = choose(() -> l, Map.of("HF_ENDPOINT", "http://127.0.0.1:9")::get, err);
        assertNull(own.endpoint(), "the command's HF_ENDPOINT wins");
        assertEquals(Boolean.TRUE, own.offline(), "the config's offline still applies");
        assertEquals("offline = true from " + file, own.hubWhy());
        var online = choose(() -> l, Map.of("HF_HUB_OFFLINE", "0")::get, err);
        assertEquals(URI.create("https://mirror.example/hf"), online.hub().endpoint());
        assertNull(online.offline(), "the command's HF_HUB_OFFLINE wins");

        var plain = configured("model-dirs = /mnt/models\n");
        var none = choose(() -> plain, Map.<String, String>of()::get, err);
        assertNull(none.endpoint());
        assertNull(none.offline());
        assertNull(none.hubWhy());
        assertEquals("", said(), "nothing to warn of");
    }

    /**
     * A config's offline = false is said as such in fornax info (#1274), not as "offline from" the file, which reads as
     * though the file made it offline; with no config at all, neither key is the config's.
     */
    @Test void infoSaysAConfigsOfflineFalseAsOnline() throws Exception {
        var none = choose(this::defaults, Map.<String, String>of()::get, err);
        assertNull(none.endpoint());
        assertNull(none.offline());
        assertNull(none.hubWhy());

        var l = configured("offline = false\n");
        String file = "shared-server.properties (" + tmp.resolve("account/.config/fornax4j/shared-server.properties") + ")";
        var c = choose(() -> l, Map.<String, String>of()::get, err);
        assertEquals(Boolean.FALSE, c.offline());
        assertEquals("offline = false from " + file, c.hubWhy());
    }

    /**
     * A command that can't reach the config's mirror names the mirror (#1274), not HF_ENDPOINT's Hub, which it didn't
     * ask.
     */
    @Test void anUnreachableMirrorIsTheOneNamed() throws Exception {
        int port;
        try (var s = new java.net.ServerSocket(0)) { port = s.getLocalPort(); }   // closed again: nothing listens
        var l = configured("hub-endpoint = http://127.0.0.1:" + port + "\n");
        FornaxHub hub = choose(() -> l, Map.<String, String>of()::get, err).hub();
        var e = assertThrows(java.io.IOException.class, () -> hub.index().info("org/repo", "main"));
        String m = Main.describe(e);
        assertTrue(m.startsWith("couldn't reach http://127.0.0.1:" + port + " "), m);
        assertTrue(m.contains("with HF_HUB_OFFLINE=1"), "the command's environment wins over the config: " + m);
    }

    /** A user's config the machine's passes over is in fornax info, said once. */
    @Test void aUsersConfigPassedOverIsInInfo() throws Exception {
        Path machine = Files.createDirectories(tmp.resolve("etc"));
        Files.writeString(machine.resolve(SharedLocations.FILE), "model-cache = " + tmp.resolve("srv") + "\n");
        Path dir = Files.createDirectories(tmp.resolve("account/.config/fornax4j"));
        Files.writeString(dir.resolve(SharedLocations.FILE), "model-cache = " + tmp.resolve("mine") + "\n");
        var l = SharedLocations.resolve(machine, dir, "Linux", home());
        var c = choose(() -> l, Map.<String, String>of()::get, err);
        assertEquals(l.userConfigSkipped(), c.note());
        assertEquals("Config    the Fornax4j shared server's config " + dir.resolve(SharedLocations.FILE) + " isn't "
                + "read: the machine's, " + machine.resolve(SharedLocations.FILE) + ", decides, as it doesn't say "
                + "allow-user-config = true", Info.configLine(c.note()));
        Files.delete(machine.resolve(SharedLocations.FILE));
        assertNull(choose(this::defaults, Map.<String, String>of()::get, err).note(), "read: nothing to say");
    }

    /**
     * A machine's config skipped as another account made it (Windows, #1269) is on fornax info's Config line and said
     * by fornax server at start, as a user's passed over is; the defaults are used, not the environment's.
     */
    @Test void aMachinesConfigSkippedIsInInfoAndSaidAtStart() {
        var d = defaults();
        String skipped = "the Fornax4j shared server's config C:\\ProgramData\\fornax4j\\shared-server.properties is "
                + "skipped, as another account made it";
        var l = new SharedLocations(d.dataDir(), d.dataDirFrom(), d.modelCache(), d.modelCacheFrom(), d.modelDirs(),
                d.modelDirsFrom(), null, List.of(), SharedLocations.DEFAULT, null, null, d.hubEndpoint(),
                SharedLocations.DEFAULT, false, SharedLocations.DEFAULT, Map.of(), SharedLocations.DEFAULT, skipped,
                null);
        var c = choose(() -> l, Map.<String, String>of()::get, err);
        assertEquals(skipped, c.note());
        assertEquals("Config    " + skipped, Info.configLine(c.note()));
        assertEquals(d.hubCache(), c.root(), "the shared server's default, not the environment's");
        assertEquals("", said(), "no warning on every command: info and the server say it");
        assertEquals(List.of(skipped), Server.sharedNotes(l, Map.<String, String>of()::get, sets()));
    }

    /** A config that isn't taken is warned of, and the environment's cache used: these commands start no server. */
    @Test void aMalformedConfigIsWarnedOfAndTheEnvironmentsUsed() {
        var c = choose(() -> { throw new IllegalStateException("the Fornax4j shared server's config /c is bad"); },
                Map.of("HF_HOME", "/hf")::get, err);
        assertEquals(Path.of("/hf/hub"), c.root());
        assertTrue(said().startsWith("[fornax] warning: the Fornax4j shared server's config /c is bad; using the cache "
                + "the environment names"), said());
    }

    /**
     * An account whose home the OS can't give (a container's uid with no passwd entry, native access denied) is warned
     * of as a config that isn't taken is, and the environment's cache used: these commands start no shared server.
     */
    @Test void anUnknownAccountHomeIsWarnedOfAndTheEnvironmentsUsed() {
        var c = choose(SharedCacheTest::unknownHome, Map.of("HF_HOME", "/hf")::get, err);
        assertEquals(Path.of("/hf/hub"), c.root());
        assertTrue(said().startsWith("[fornax] warning: can't find this account's home directory"), said());
    }

    /** {@code c}'s hub as {@link CliCache#hub} builds it, but with the tests' own sets folder. */
    FornaxHub hub(CliCache c) {
        var b = FornaxHub.builder().cacheRoot(c.root()).sets(tmp.resolve("sets"));
        if (c.tokenFile() != null) b.tokenFile(c.tokenFile());
        if (c.folders() != null) b.modelFolders(new ModelFolders(c.folders()));
        return b.build();
    }

    /**
     * A config that names model-dirs gives the commands the shared server's folders, never FORNAX_MODEL_DIRS, and its
     * cache, the shared default one when model-cache isn't named: list shows what the shared server sees.
     */
    @Test void configuredModelDirsAreTheCommandsFolders() throws Exception {
        var l = configured("model-dirs = " + tmp.resolve("comfy") + ":" + tmp.resolve("more") + "\n");
        var c = choose(() -> l, Map.of("FORNAX_MODEL_DIRS", "/env-dirs", "HF_HOME", "/hf")::get, err);
        assertEquals(List.of(tmp.resolve("comfy"), tmp.resolve("more")), c.folders());
        String file = "shared-server.properties (" + tmp.resolve("account/.config/fornax4j/shared-server.properties") + ")";
        assertEquals(file, c.foldersWhy());
        assertEquals(tmp.resolve("account/.cache/huggingface/hub"), c.root(), "the shared server's cache, not HF_HOME's");
        assertEquals("the shared server's default", c.why());
        assertEquals(List.of(tmp.resolve("comfy"), tmp.resolve("more")), hub(c).modelFolders().dirs());
    }

    /** A config that names only model-cache gives the shared server's folders too: none, never FORNAX_MODEL_DIRS. */
    @Test void aConfiguredModelCacheAloneGivesTheSharedServersNoFolders() throws Exception {
        var l = configured("model-cache = " + tmp.resolve("models") + "\n");
        var c = choose(() -> l, Map.of("FORNAX_MODEL_DIRS", "/env-dirs")::get, err);
        assertEquals(List.of(), c.folders());
        assertEquals("the shared server's default", c.foldersWhy());
        assertEquals(List.of(), hub(c).modelFolders().dirs());
    }

    /** With neither named, the shared server's folders, none, never FORNAX_MODEL_DIRS. */
    @Test void withNeitherNamedTheSharedServersFoldersAreTheCommands() {
        var c = choose(this::defaults, Map.of("FORNAX_MODEL_DIRS", "/comfy")::get, err);
        assertEquals(List.of(), c.folders());
        assertEquals(CliCache.SHARED_DEFAULT, c.foldersWhy());
    }

    /** fornax list and fornax info say where the folders came from. */
    @Test void listAndInfoSayWhereTheFoldersCameFrom() throws Exception {
        Path cache = tmp.resolve("models/hub"), comfy = Files.createDirectories(tmp.resolve("comfy"));
        ModelsTest.put(cache, "Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf");
        var hub = FornaxHub.builder().cacheRoot(cache).modelFolders(new ModelFolders(List.of(comfy))).offline(true).build();
        var out = new ByteArrayOutputStream();
        assertEquals(0, Listing.run(hub, "the shared server's default", "shared-server.properties (/c)",
                new PrintStream(out, true, StandardCharsets.UTF_8)));
        assertTrue(out.toString(StandardCharsets.UTF_8).startsWith("Cache: " + cache + " (the shared server's default), "
                + "then [" + comfy + "] (shared-server.properties (/c))"), out.toString(StandardCharsets.UTF_8));
        assertEquals("Folders   [" + comfy + "] (shared-server.properties (/c))",
                Info.foldersLine(hub, "shared-server.properties (/c)"));
    }

    /** What {@link SharedLocations#resolve()} throws for an account the OS gives no home for. */
    static SharedLocations unknownHome() {
        throw new AccountHome.Unknown("can't find this account's home directory from the OS's record of this account: "
                + "there is no passwd entry for uid 1234", null);
    }

    /**
     * fornax info's token line, for the shared model cache, names its token file, the one it reads, never HF_TOKEN;
     * for the environment's cache, HF_TOKEN or hf auth login's file, as before.
     */
    @Test void infoSaysTheSharedCachesTokenFile() throws Exception {
        var l = configured("model-cache = " + tmp.resolve("models") + "\n");
        var c = choose(() -> l, Map.<String, String>of()::get, err);
        Path file = tmp.resolve("models/token");
        assertEquals("not set (" + file + ": HF_HOME=" + tmp.resolve("models") + " hf auth login)",
                Info.tokenWords(hub(c), c.tokenFile()));
        Files.writeString(Files.createDirectories(file.getParent()).resolve("token"), "hf_shared\n");
        assertEquals("set (" + file + ")", Info.tokenWords(hub(c), c.tokenFile()));
        String env = Info.tokenWords(FornaxHub.builder().cacheRoot(tmp.resolve("hub")).build(), null);
        assertTrue(env.contains("HF_TOKEN"), env);
    }

    /** fornax list and fornax pull say which cache they used, and why; fornax info's Cache line too. */
    @Test void listAndPullSayTheirCache() throws Exception {
        Path cache = tmp.resolve("models/hub");
        ModelsTest.put(cache, "Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf");
        var hub = FornaxHub.builder().cacheRoot(cache).modelFolders(ModelFolders.none()).offline(true).build();
        var out = new ByteArrayOutputStream();
        assertEquals(0, Listing.run(hub, "shared-server.properties (/c)", null, new PrintStream(out, true, StandardCharsets.UTF_8)));
        assertTrue(out.toString(StandardCharsets.UTF_8).startsWith("Cache: " + cache + " (shared-server.properties (/c))"),
                out.toString(StandardCharsets.UTF_8));

        var pulled = new ByteArrayOutputStream();
        var ps = new PrintStream(pulled, true, StandardCharsets.UTF_8);
        new Pull(hub, "HF_HOME", new RepoIndex(URI.create("http://127.0.0.1:9"), null), ps, ps,
                new BufferedReader(new StringReader("")), false)
                .run(Args.parse(List.of("qwen3-0.6b"), Pull.OPTIONS, Set.of()));
        assertTrue(pulled.toString(StandardCharsets.UTF_8).contains("[fornax] cache: " + cache + " (HF_HOME)"),
                pulled.toString(StandardCharsets.UTF_8));
    }

    // ---- which server is the shared one ----

    /** A config that isn't taken fails the start only where the data directory could be the shared one. */
    @Test void aMalformedConfigFailsOnlyAnUnnamedDataDir() {
        java.util.function.Supplier<SharedLocations> bad = () -> {
            throw new IllegalStateException("the Fornax4j shared server's config /c has the key x");
        };
        assertNull(Server.shared(false, true, tmp.resolve("mine"), bad, err), "named: a server of its own");
        assertTrue(said().startsWith("[fornax] warning: the Fornax4j shared server's config /c has the key x; this "
                + "server's data directory, " + tmp.resolve("mine") + ", is named, so it starts as a server of its own"),
                said());
        assertThrows(IllegalStateException.class, () -> Server.shared(false, false, tmp.resolve("d"), bad, err));
        assertNull(Server.shared(true, false, tmp.resolve("d"), bad, err), "--no-discovery: never read");
    }

    /** So does an account whose home the OS can't give: a named data directory starts as a server of its own. */
    @Test void anUnknownAccountHomeFailsOnlyAnUnnamedDataDir() {
        java.util.function.Supplier<SharedLocations> unknown = SharedCacheTest::unknownHome;
        assertNull(Server.shared(false, true, tmp.resolve("mine"), unknown, err), "named: a server of its own");
        assertTrue(said().contains("is named, so it starts as a server of its own"), said());
        assertThrows(IllegalStateException.class, () -> Server.shared(false, false, tmp.resolve("d"), unknown, err));
    }

    @Test void theSharedDataDirNamedOrNotIsTheSharedServer() {
        var l = defaults();
        assertSame(l, Server.shared(false, false, l.dataDir(), () -> l, err));
        assertSame(l, Server.shared(false, true, l.dataDir(), () -> l, err), "named explicitly, still the shared one");
        assertNull(Server.shared(false, true, tmp.resolve("mine"), () -> l, err));
        assertNull(Server.shared(true, false, l.dataDir(), () -> l, err), "--no-discovery runs one privately");
    }

    // ---- what a shared server says at start ----

    /** The data directory the rule before #1261 gave, under XDG_DATA_HOME, when the new one isn't there yet. */
    @Test void anOlderDataDirIsNamed() throws Exception {
        var l = defaults();
        Path old = Files.createDirectories(tmp.resolve("xdg/fornax/server"));
        Map<String, String> env = Map.of("XDG_DATA_HOME", tmp.resolve("xdg").toString());
        assertEquals("the shared server's data directory is " + l.dataDir() + " now, under the account's home, which "
                + "XDG_DATA_HOME no longer moves; the one it used before, " + old + ", is left as it is: to keep using it, "
                + "set data-dir = " + old + " in " + tmp.resolve("account/.config/fornax4j/shared-server.properties")
                + ", or move it to " + l.dataDir(), Server.formerDataDir(l, env::get, "Linux", home()));
        assertTrue(Server.formerDataDir(l, env::get, "Windows 11", home()) == null, "Windows takes LOCALAPPDATA");
        assertNull(Server.formerDataDir(l, Map.<String, String>of()::get, "Linux", home()), "the same folder");
        Files.createDirectories(l.dataDir());
        assertNull(Server.formerDataDir(l, env::get, "Linux", home()), "the new one is there: nothing to say");
    }

    @Test void anOlderDataDirIsntNamedWhenAConfigNamesOne() throws Exception {
        Files.createDirectories(tmp.resolve("xdg/fornax/server"));
        var l = configured("data-dir = " + tmp.resolve("chosen") + "\n");
        assertNull(Server.formerDataDir(l, Map.of("XDG_DATA_HOME", tmp.resolve("xdg").toString())::get, "Linux", home()));
    }

    /**
     * fornax server says, at start, a user's config the machine's passes over, which it otherwise ignores unsaid
     * (#1261), and the variables it ignores; nothing when there is neither.
     */
    @Test void theServerSaysAUsersConfigPassedOverAndWhatItIgnores() throws Exception {
        assertEquals(List.of(), Server.sharedNotes(defaults(), Map.<String, String>of()::get, sets()));
        // and the GPU driver variables the detached server isn't given (#1276), which it never sees to say
        Map<String, String> drivers = Map.of("VK_ICD_FILENAMES", "/app/icd.json");
        assertEquals(List.of(defaults().ignoredDriverVariables(drivers::get, false)),
                Server.sharedNotes(defaults(), drivers::get, sets()));
        // and, on Linux and macOS, this command's HOME, when it isn't the account's, which the server is given instead
        Map<String, String> sandbox = Map.of("HOME", "/sandbox");
        String os = System.getProperty("os.name");
        assertEquals(os.startsWith("Windows") ? List.of() : List.of(SharedLocations.ignoredHome(sandbox::get, os,
                org.fornax4j.api.internal.AccountHome::home)), Server.sharedNotes(defaults(), sandbox::get, sets()));
        Path machine = Files.createDirectories(tmp.resolve("etc"));
        Files.writeString(machine.resolve(SharedLocations.FILE), "data-dir = " + tmp.resolve("srv") + "\n");
        Path dir = Files.createDirectories(tmp.resolve("account/.config/fornax4j"));
        Files.writeString(dir.resolve(SharedLocations.FILE), "data-dir = " + tmp.resolve("mine") + "\n");
        var l = SharedLocations.resolve(machine, dir, "Linux", home());
        Map<String, String> env = Map.of("HF_HOME", "/hf");
        assertEquals(List.of("the Fornax4j shared server's config " + dir.resolve(SharedLocations.FILE) + " isn't read: "
                + "the machine's, " + machine.resolve(SharedLocations.FILE) + ", decides, as it doesn't say "
                + "allow-user-config = true", l.ignoredVariables(env::get, sets())),
                Server.sharedNotes(l, env::get, sets()));
    }
}
