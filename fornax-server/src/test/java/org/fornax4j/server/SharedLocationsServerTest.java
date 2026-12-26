package org.fornax4j.server;

import org.fornax4j.LocalRuntime;
import org.fornax4j.Wire;
import org.fornax4j.Worker;
import org.fornax4j.api.SharedLocations;
import org.fornax4j.api.internal.AccountHome;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.PullListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A {@code FornaxServer} built with discovery on the shared server's data directory is the shared server, however it
 * is built, and applies its locations itself (#1273): {@code shared-server.properties} in the account's home, the
 * tests' stand-in for which is a temporary folder (fornax-core's {@code TestAccountHome}), never the real one. What
 * its builder is given wins over the file; a server for another data directory, or with no discovery, is one of its
 * own and takes nothing of it; the workers its loads start are given the locations by its runtime; and its config's
 * backend and CPU opt-in are asked of the JVM's natives as it starts, never as it is built. Its workers are given its
 * driver-environment in place of the JVM's driver variables (#1276).
 */
@EnabledOnOs(value = {OS.LINUX, OS.MAC}, disabledReason = "the account's config is checked as a POSIX file")
class SharedLocationsServerTest {
    @TempDir Path tmp;

    Path config;
    /** The config's driver-environment.VK_ICD_FILENAMES: a list, as the Vulkan loader takes it (#1276). */
    static final String ICD = "/srv/icd/radeon.json:/srv/icd/intel.json";
    Path data, cache, comfy;
    final List<String> logged = new ArrayList<>();
    final List<AutoCloseable> closing = new ArrayList<>();
    String backend, allowCpu;

    /** The tests' account's config, with every location in {@code tmp}: a data directory, a cache with a token, folders. */
    @BeforeEach void config() throws Exception {
        assumeFalse(Files.exists(Path.of("/etc/fornax4j", SharedLocations.FILE)), "a machine config here decides");
        String home = AccountHome.home();
        assertTrue(home.contains("fornax-test-account"), "the tests' account, never the real one: " + home);
        String os = System.getProperty("os.name");
        config = Files.createDirectories(SharedLocations.userConfigDir(os, home)).resolve(SharedLocations.FILE);
        data = tmp.resolve("shared-data");
        cache = Files.createDirectories(tmp.resolve("models"));
        Files.writeString(cache.resolve("token"), "hf_shared\n");
        comfy = Files.createDirectories(tmp.resolve("comfy"));
        Files.writeString(config, SharedLocations.DATA_DIR + " = " + data + "\n" + SharedLocations.MODEL_CACHE + " = "
                + cache + "\n" + SharedLocations.MODEL_DIRS + " = " + comfy + "\n" + SharedLocations.BACKEND
                + " = testbackend\n" + SharedLocations.ALLOW_CPU + " = true\n" + SharedLocations.DRIVER_ENVIRONMENT
                + ".VK_ICD_FILENAMES = " + ICD + "\n");
        backend = System.getProperty("fornax.backend");
        allowCpu = System.getProperty("fornax.allowCpu");
    }

    @AfterEach void restore() throws Exception {
        for (AutoCloseable c : closing.reversed()) c.close();
        if (config != null) Files.deleteIfExists(config);
    }

    /** What the servers' starts asked of the JVM's natives ({@code NativeLibrary.require}), each its arguments. */
    final List<List<Object>> asked = new ArrayList<>();

    /** A server's builder, whose start's ask of the JVM's natives is recorded in {@link #asked}, never made. */
    FornaxServer.Builder builder(Path dataDir) {
        var b = FornaxServer.builder().port(0).dataDir(dataDir).discovery(true).log(logged::add);
        b.natives = (backend, cpu, source, library, cpuAdvice) ->
                asked.add(java.util.Arrays.asList(backend, cpu, source, library, cpuAdvice));
        return b;
    }

    /** The JVM's natives' settings, and the shared server's mark, as the tests found them: none is changed here. */
    void assertTheJvmAsItWas() {
        assertEquals(backend, System.getProperty("fornax.backend"));
        assertEquals(allowCpu, System.getProperty("fornax.allowCpu"));
        assertNull(System.getProperty(SharedLocations.SERVER_PROPERTY));
    }

    FornaxServer built(FornaxServer.Builder b) throws Exception {
        FornaxServer s = b.build();
        closing.add(s);
        return s;
    }

    static FornaxHub runtimeHub(FornaxServer server) {
        return ((ProviderEngines) server.engines()).runtime().settings().hub();
    }

    /**
     * Each location from the file: the cache, its token, the folders, the one Hub; the backend. The sets are the
     * account's though the file sets data-dir, so nothing is kept in its sets folder (#1275; moving them is #1330).
     */
    @Test void aServerForTheSharedDataDirectoryTakesTheConfigsLocations() throws Exception {
        var b = builder(data);
        FornaxHub hub = b.effectiveHub();
        FornaxServer server = built(b);
        assertSame(hub, runtimeHub(server), "the runtime's is the one said before the build");
        assertEquals(cache.resolve("hub"), hub.cacheRoot());
        assertEquals(List.of(comfy), hub.modelFolders().dirs());
        assertEquals(SharedLocations.accountSets(System.getProperty("os.name"), AccountHome.home()), hub.setsFolder(),
                "the account's, not the data-dir's (#1275)");
        assertFalse(Files.exists(data.resolve("sets")), "nothing in the data-dir's sets folder");
        assertTrue(hub.sendsToken(), "the model cache's token file's");
        assertTrue(hub.toString().endsWith(", " + FornaxHub.DEFAULT_ENDPOINT + "]"), hub.toString());
        assertEquals(List.of(), asked, "built: its backend is asked for as it starts");
        assertTheJvmAsItWas();
    }

    /**
     * Its start, before anything else, asks the JVM's natives for its config's backend and CPU opt-in, naming the file,
     * with the advice its natives' failures are to give, made of the locations it applied (#1273); its build asks
     * nothing. A server of its own asks nothing at all.
     */
    @Test void itsStartAsksTheNativesForTheConfigsBackend() throws Exception {
        FornaxServer server = built(builder(data).engines(new NoEngines(List.of())));
        assertEquals(List.of(), asked, "built");
        server.start();
        var l = SharedLocations.resolve();
        assertEquals(List.of(java.util.Arrays.asList("testbackend", true, config.toString(), l.libraryPathAdvice(),
                l.allowCpuAdvice())), asked);
        assertTrue(l.libraryPathAdvice().contains(config.toString()), l.libraryPathAdvice());

        built(builder(tmp.resolve("its-own")).engines(new NoEngines(List.of()))).start();
        assertEquals(1, asked.size(), "a server of its own asks nothing");
    }

    /**
     * A JVM whose natives load with another backend refuses the shared server's start, with the natives' words, and
     * the server is closed: it never serves on natives its config didn't ask for.
     */
    @Test void aJvmWithOtherNativesRefusesItsStart() throws Exception {
        var b = builder(data).engines(new NoEngines(List.of()));
        b.natives = (backend, cpu, source, library, cpuAdvice) -> {
            throw new IllegalStateException("This JVM already runs vulkan natives (allow-cpu false); " + source
                    + " asks for " + backend);
        };
        FornaxServer server = built(b);
        var e = assertThrows(IllegalStateException.class, server::start);
        assertTrue(e.getMessage().contains(config + " asks for testbackend"), e.getMessage());
        // closed: its data directory's lock let go, for the next server
        assertDoesNotThrow(() -> built(builder(data).engines(new NoEngines(List.of()))));
    }

    /** What the builder's hub was given wins over the file, each setting apart; the rest is the file's. */
    @Test void whatTheBuilderIsGivenWinsOverTheFile() throws Exception {
        Path own = Files.createDirectories(tmp.resolve("own/hub")), folder = Files.createDirectories(tmp.resolve("own/f"));
        var given = FornaxHub.builder().cacheRoot(own).endpoint(URI.create("http://127.0.0.1:9")).build();
        FornaxHub hub = runtimeHub(built(builder(data).hub(given)));
        assertEquals(own, hub.cacheRoot(), "given: the builder's");
        assertTrue(hub.toString().endsWith(", http://127.0.0.1:9]"), "given: the builder's " + hub);
        assertEquals(List.of(comfy), hub.modelFolders().dirs(), "not given: the file's");
        assertEquals(SharedLocations.accountSets(System.getProperty("os.name"), AccountHome.home()), hub.setsFolder(),
                "not given: the account's");
        closing.removeLast().close();

        var folders = FornaxHub.builder().modelFolders(new ModelFolders(List.of(folder))).build();
        hub = runtimeHub(built(builder(data).hub(folders)));
        assertEquals(List.of(folder), hub.modelFolders().dirs(), "given: the builder's");
        assertEquals(cache.resolve("hub"), hub.cacheRoot(), "not given: the file's");
        assertTrue(hub.toString().endsWith(", " + FornaxHub.DEFAULT_ENDPOINT + "]"), "not given: the default " + hub);
    }

    /** No token, and fine-tune sets of the app's home, given to the builder's hub, are kept too: given, not defaults. */
    @Test void aTokenAndSetsGivenAreKept() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("app-home"));
        var given = FornaxHub.builder().token((String) null).home(home).build();
        FornaxHub hub = runtimeHub(built(builder(data).hub(given)));
        assertFalse(hub.sendsToken(), "given none: not the cache's token file's");
        assertEquals(home.resolve("sets"), hub.setsFolder(), "given: the app's home's");
        assertEquals(cache.resolve("hub"), hub.cacheRoot(), "not given: the file's");
    }

    /**
     * A build that fails (its port taken) leaves the JVM as it was: its natives' backend and CPU opt-in, and no mark,
     * as nothing is asked of them until the start (#1273).
     */
    @Test void aFailedBuildLeavesTheJvmAsItWas() throws Exception {
        try (var taken = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            assertThrows(java.net.BindException.class, () -> builder(data).port(taken.getLocalPort()).build());
        }
        assertEquals(List.of(), asked);
        assertTheJvmAsItWas();
    }

    /**
     * A server for another data directory is one of its own: its hub is its builder's, and nothing of the file is
     * applied. With no discovery the file isn't even read: one that isn't taken says nothing.
     */
    @Test void aServerOfItsOwnTakesNothingOfTheFile() throws Exception {
        var given = FornaxHub.builder().cacheRoot(Files.createDirectories(tmp.resolve("own"))).build();
        var b = builder(tmp.resolve("another")).hub(given);
        assertSame(given, b.effectiveHub());
        assertSame(given, runtimeHub(built(b)));
        assertTheJvmAsItWas();

        Files.writeString(config, "no-such-key = 1\n");   // a config that isn't taken
        var off = FornaxServer.builder().port(0).dataDir(data).discovery(false).hub(given).log(logged::add);
        assertSame(given, runtimeHub(built(off)));
        assertEquals(List.of(), logged.stream().filter(l -> l.contains(SharedLocations.FILE)).toList(),
                "no discovery: not read");
        // with discovery, it is read to know the shared server's data directory: said, and the server is its own
        assertSame(given, runtimeHub(built(builder(tmp.resolve("third")).hub(given))));
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("warning: ") && l.contains("no-such-key")
                && l.contains("starts as a server of its own")), logged.toString());
    }

    /**
     * The workers its runtime's loads start (an engine run in a worker process) are given its locations by the server,
     * not by a setting of the JVM's: the model cache as HF_HOME and the folders as FORNAX_MODEL_DIRS; a server of its
     * own in the same JVM gives its workers the environment as it is.
     */
    @Test void theWorkersItsLoadsStartAreGivenTheLocations() throws Exception {
        assertEquals(List.of(cache.toString(), comfy.toString()), workerSees(data), "the shared server's");
        assertEquals(List.of(String.valueOf(System.getenv("HF_HOME")),
                String.valueOf(System.getenv("FORNAX_MODEL_DIRS"))), workerSees(tmp.resolve("its-own")),
                "a server of its own's: the environment's");
    }

    /**
     * A cache and folders its builder's hub was given, which win over the file's, are its workers' too: the cache as
     * HF_HUB_CACHE (over the file's HF_HOME) and the folders as FORNAX_MODEL_DIRS; and none, given none.
     */
    @Test void theWorkersAreGivenTheCacheAndFoldersItsBuilderWasGiven() throws Exception {
        Path own = Files.createDirectories(tmp.resolve("own/hub")), folder = Files.createDirectories(tmp.resolve("own/f"));
        var given = FornaxHub.builder().cacheRoot(own).modelFolders(new ModelFolders(List.of(folder))).build();
        assertEquals(List.of(cache.toString(), folder.toString(), own.toString()), workerSees(data, given,
                "HF_HOME", "FORNAX_MODEL_DIRS", "HF_HUB_CACHE"));
        var none = FornaxHub.builder().modelFolders(ModelFolders.none()).build();
        assertEquals(List.of(cache.toString(), "null", "null"), workerSees(data, none, "HF_HOME", "FORNAX_MODEL_DIRS",
                "HF_HUB_CACHE"), "folders given none: none; the cache not given: the file's, by HF_HOME alone");
    }

    /**
     * Its workers are given its driver-environment, and none of the GPU driver variables of the JVM's own (#1276), as
     * a server its launcher starts is; a server of its own's are given the environment's.
     */
    @Test void theWorkersAreGivenItsDriverEnvironment() throws Exception {
        assertEquals(List.of(ICD, "null"), workerSees(data, null, "VK_ICD_FILENAMES", "HSA_TOOLS_LIB"));
        assertEquals(List.of(String.valueOf(System.getenv("VK_ICD_FILENAMES")),
                String.valueOf(System.getenv("HSA_TOOLS_LIB"))), workerSees(tmp.resolve("its-own"), null,
                "VK_ICD_FILENAMES", "HSA_TOOLS_LIB"), "a server of its own's: the environment's");
    }

    /**
     * Started in a process whose driver variables aren't its driver-environment's, it warns once that its workers
     * aren't given them, but its own loads follow them; started by its launcher, which gave it the file's, nothing.
     */
    @Test void itSaysTheDriverVariablesOfItsProcessItsWorkersArentGiven() {
        var l = SharedLocations.resolve();
        var shared = new FornaxServer.Shared(l, FornaxHub.builder().cacheRoot(l.hubCache()).build());
        List<String> said = new ArrayList<>();
        shared.notes(said::add, java.util.Map.of("VK_ICD_FILENAMES", ICD)::get);
        assertEquals(List.of(), said, "its launcher gave it the file's: nothing to say");
        var app = java.util.Map.of("VK_ICD_FILENAMES", "/app/icd.json", "CUDA_INJECTION64_PATH", "/app/inject.so");
        shared.notes(said::add, app::get);
        assertEquals(List.of("warning: " + l.ignoredDriverVariables(app::get, true)), said);
        assertTrue(said.getFirst().contains("VK_ICD_FILENAMES=/app/icd.json, CUDA_INJECTION64_PATH=/app/inject.so")
                && said.getFirst().contains("driver-environment keys in " + config + " (now VK_ICD_FILENAMES, from "
                + config + ")"), said.getFirst());
        // a process with none (a unit that sets none) loads without the file's, while its workers load with it
        said.clear();
        shared.notes(said::add, java.util.Map.<String, String>of()::get);
        assertEquals(List.of("warning: " + l.ignoredDriverVariables(java.util.Map.<String, String>of()::get, true)),
                said);
        assertTrue(said.getFirst().contains("has VK_ICD_FILENAMES unset"), said.getFirst());
    }

    /** The file's hub-endpoint and offline (#1274), the server's Hub and setting where its builder gave neither. */
    @Test void theFilesHubAndOfflineAreTheServersUnlessTheBuilderGivesThem() throws Exception {
        Files.writeString(config, "hub-endpoint = https://mirror.example/hf\noffline = true\n", java.nio.file.StandardOpenOption.APPEND);
        FornaxHub hub = runtimeHub(built(builder(data)));
        assertEquals(URI.create("https://mirror.example/hf"), hub.endpoint(), "the file's");
        assertTrue(hub.offline(), "the file's");
        FornaxHub files = hub;
        String refused = assertThrows(org.fornax4j.hub.HubException.class, () -> files.index().info("o/m", "main")).getMessage();
        assertTrue(refused.contains("offline = true in " + config), "the refusal names the file: " + refused);
        closing.removeLast().close();

        var given = FornaxHub.builder().endpoint(URI.create("http://127.0.0.1:9")).offline(false).build();
        hub = runtimeHub(built(builder(data).hub(given)));
        assertEquals(URI.create("http://127.0.0.1:9"), hub.endpoint(), "given: the builder's");
        assertFalse(hub.offline(), "given: the builder's");
        closing.removeLast().close();

        // one that isn't taken is said, and the server, whose data directory is named, starts as one of its own
        Files.writeString(config, SharedLocations.DATA_DIR + " = " + data + "\nhub-endpoint = ftp://mirror.example\n");
        hub = runtimeHub(built(builder(data)));
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("warning: ") && l.contains(config + " gives hub-endpoint "
                + "a value that isn't an http or https URL with a host, such as https://huggingface.co")), logged.toString());
        assertFalse(hub.toString().contains("mirror.example"), hub.toString());
    }

    /**
     * A download through its API from the file's hub-endpoint, which can't be reached, is refused naming that Hub, with
     * how to make the shared server offline, its file's offline, as hub_unreachable (#1274): never as a bare
     * java.net.ConnectException.
     */
    @Test void aDownloadFromTheFilesHubItCantReachNamesIt() throws Exception {
        int port;
        try (var s = new java.net.ServerSocket(0)) { port = s.getLocalPort(); }   // closed again: nothing listens
        Files.writeString(config, "hub-endpoint = http://127.0.0.1:" + port + "\n", java.nio.file.StandardOpenOption.APPEND);
        FornaxServer server = built(builder(data));
        var e = assertThrows(ApiError.class, () -> server.engines().download("acme/unknown-GGUF:Q4_K_M"));
        assertEquals("hub_unreachable", e.code, e.getMessage());
        assertEquals(502, e.status, e.getMessage());
        assertTrue(e.getMessage().startsWith("couldn't reach http://127.0.0.1:" + port + " ("), e.getMessage());
        // its path cut to the file's name, as every download refusal's is for a caller of the API
        assertTrue(e.getMessage().contains("with offline = true in " + SharedLocations.FILE + ", "), e.getMessage());
        assertFalse(e.getMessage().contains("java.net."), e.getMessage());
    }

    /**
     * Its workers are given its Hub as HF_ENDPOINT and its offline setting as HF_HUB_OFFLINE=1 (#1274): the file's, or
     * the builder's where it gave them; neither for the default Hub, online, whatever the JVM's environment says.
     */
    @Test void theWorkersAreGivenItsHubAndOfflineSetting() throws Exception {
        String[] names = {"HF_ENDPOINT", "HF_HUB_OFFLINE"};
        assertEquals(List.of("null", "null"), workerSees(data, null, names), "the default Hub, online");
        Files.writeString(config, "hub-endpoint = https://mirror.example/\noffline = true\n",
                java.nio.file.StandardOpenOption.APPEND);
        assertEquals(List.of("https://mirror.example", "1"), workerSees(data, null, names), "the file's");
        var given = FornaxHub.builder().endpoint(URI.create("http://127.0.0.1:9")).offline(false).build();
        assertEquals(List.of("http://127.0.0.1:9", "null"), workerSees(data, given, names), "the builder's");
        var unusable = FornaxHub.builder().endpoint(URI.create("someone:pw@hub.example")).build();
        assertEquals(List.of("null", "1"), workerSees(data, unusable, names), "one it can't use: asked nothing");
    }

    /** HF_HOME and FORNAX_MODEL_DIRS of a worker that a load on a server for {@code dataDir} starts. */
    private List<String> workerSees(Path dataDir) throws Exception {
        return workerSees(dataDir, null, "HF_HOME", "FORNAX_MODEL_DIRS");
    }

    /** The variables {@code names} of such a worker, its server's builder given {@code given} as its hub (or none). */
    private List<String> workerSees(Path dataDir, FornaxHub given, String... names) throws Exception {
        Path models = Files.createTempDirectory(tmp, "hf-" + dataDir.getFileName());
        TestEngines.write(models, ModelCatalog.require("qwen3-0.6b"));
        var hub = FornaxHub.builder().cacheRoot(models).modelFolders(ModelFolders.none()).offline(true).build();
        var settings = new LocalRuntime.Settings(hub, 1L << 30, null, 0, 1, List.of(), false, LocalRuntime.EMBEDDINGS,
                LocalRuntime.EMBEDDING_SHA256, ProviderEngines.WORDING, PullListener.NONE, logged::add);
        var fake = new AtomicReference<Fake>();
        var engines = new ProviderEngines(settings, FornaxServer.LanguageEngine.LLAMA_CPP,
                List.of((config, shared) -> { fake.set(new Fake(shared)); return fake.get(); }));
        var worker = new AtomicReference<Worker>();
        // as LlamaModel does with what its provider hands it
        fake.get().loading = (f, options) -> worker.set(new Worker("as-an-engine", options));
        var b = builder(dataDir).engines(engines);
        if (given != null) b.hub(given);
        FornaxServer server = built(b);
        server.fornax().load("qwen3-0.6b");
        closing.add(worker.get());
        var service = worker.get().open("org.fornax4j.TestService", null);
        List<String> seen = new ArrayList<>();
        for (String name : names)
            seen.add(String.valueOf(new Wire.In(service.invoke("var", new Wire.Out().string(name).toBytes())).string()));
        server.close();
        return seen;
    }

    /**
     * A machine's config skipped as another account made it (Windows, #1269) is said in the server's log at start,
     * whether its cache is the config's or one its builder was given.
     */
    @Test void aMachinesConfigSkippedIsLogged() {
        String skipped = "the Fornax4j shared server's config C:\\ProgramData\\fornax4j\\shared-server.properties is "
                + "skipped, as another account made it";
        var l = new SharedLocations(data, "x", cache, "x", List.of(), "x", null, List.of(), SharedLocations.DEFAULT,
                null, null, URI.create(SharedLocations.DEFAULT_HUB_ENDPOINT), SharedLocations.DEFAULT, false,
                SharedLocations.DEFAULT, java.util.Map.of(), SharedLocations.DEFAULT, skipped, null);
        for (Path root : List.of(l.hubCache(), tmp.resolve("own/hub"))) {
            List<String> log = new ArrayList<>();
            new FornaxServer.Shared(l, FornaxHub.builder().cacheRoot(root).build()).notes(log::add);
            assertTrue(log.contains(skipped), root + ": " + log);
        }
    }

}
