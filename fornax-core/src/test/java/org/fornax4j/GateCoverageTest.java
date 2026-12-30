package org.fornax4j;

import org.fornax4j.LocalModels.Found;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Chat;
import org.fornax4j.api.ChatDelta;
import org.fornax4j.api.ChatRequest;
import org.fornax4j.api.Embedder;
import org.fornax4j.api.Embeddings;
import org.fornax4j.api.Message;
import org.fornax4j.api.Model;
import org.fornax4j.api.Reply;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FakeHub;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.PullListener;
import org.fornax4j.internal.CallScope;
import org.fornax4j.internal.WarmListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every public entry point of fornax-core that can fetch or lease a model, found by reflection method by method
 * ({@link LocalRuntime}'s own, {@link InProcessProvider}'s and the SPI's it implements, and the capability interfaces
 * its models implement), is driven twice through a stub engine: once with a {@link Gate} that lets everything through
 * and records what it decided, asserting that each fetch and each lease had a decision of its own, made before it, on
 * the files then used, and no more decisions than {@link Entry#decides} says, each with its caller's key bound
 * ({@link CallScope}) on whatever thread it is made; and once with a gate that refuses
 * everything, asserting that nothing is fetched or leased, and that the refusal is what the caller gets. A method that
 * touches no model is listed with why; a public method neither driven nor listed fails {@link #everyEntryPointIsClassified},
 * so a new one has to be thought about. Against a Hub on localhost ({@link FakeHub}), on the CPU, no engine. Each
 * engine module's provider, and the capability interfaces its models implement, which these tests can't reach, are held
 * to the same rule in that module ({@link GateProbe}).
 */
class GateCoverageTest {
    static final String REPO = "Some-Org/Tiny-GGUF", FILE = "tiny-Q4_K_M.gguf", REF = REPO + ":Q4_K_M";

    @TempDir Path dir;
    FakeHub fake;

    @BeforeEach void start() throws Exception {
        fake = new FakeHub();
        fake.add(REPO, FILE, InProcessDownloadTest.chatGguf(4096), true);
    }

    @AfterEach void stop() { fake.close(); }

    // ---- what is driven, and what is listed as touching no model ----

    /** How an entry point is driven: {@code prepare} with the gate letting everything through, then {@code drive}. */
    record Entry(Step prepare, Step drive, List<Gate.Kind> decides) {}

    interface Step { Object run(Env e) throws Exception; }

    static final Step NOTHING = e -> null;
    static final Step ON_DISK = e -> e.runtime.models().find(REF, Capability.CHAT, true);
    static final Step DECIDED = e -> e.found = e.runtime.forCall(REF, Capability.CHAT);
    static final Step CHAT = e -> chat(e).chat(List.of(Message.user("hi")));

    static Entry driven(Step prepare, Step drive, Gate.Kind... decides) { return new Entry(prepare, drive, List.of(decides)); }

    /** Each entry point driven, by its signature ({@link #signature}). */
    static final Map<String, Entry> DRIVEN = new LinkedHashMap<>();
    /** Each entry point that fetches and leases nothing, by its signature, with why. */
    static final Map<String, String> NO_MODEL = new LinkedHashMap<>();

    static {
        Gate.Kind RUN = Gate.Kind.RUN, LOAD = Gate.Kind.LOAD, PIN = Gate.Kind.PIN, INFO = Gate.Kind.INFO;
        // LocalRuntime
        DRIVEN.put("LocalRuntime.warm()", driven(NOTHING, e -> { e.runtime.warm(); return null; }, LOAD));
        DRIVEN.put("LocalRuntime.warm(WarmListener)", driven(NOTHING, e -> { e.runtime.warm(WarmListener.NONE); return null; }, LOAD));
        DRIVEN.put("LocalRuntime.load(Found)", driven(DECIDED, e -> { e.runtime.load(e.found); return null; }, LOAD));
        DRIVEN.put("LocalRuntime.pin(Found)", driven(DECIDED, e -> { e.runtime.pin(e.found); return null; }, PIN));
        DRIVEN.put("LocalRuntime.manage(String,Action)",
                driven(ON_DISK, e -> e.runtime.manage(REF, LocalProvider.Action.LOAD), LOAD));
        DRIVEN.put("LocalRuntime.manage(String,Action,int)",
                driven(ON_DISK, e -> e.runtime.manage(REF, LocalProvider.Action.PIN, 0), PIN));
        DRIVEN.put("LocalRuntime.manage(String,Action,int) unload",
                driven(ON_DISK, e -> e.runtime.manage(REF, LocalProvider.Action.UNLOAD, 0), Gate.Kind.UNLOAD));
        DRIVEN.put("LocalRuntime.manage(String,Action,int) unpin",
                driven(ON_DISK, e -> e.runtime.manage(REF, LocalProvider.Action.UNPIN, 0), Gate.Kind.UNPIN));
        DRIVEN.put("LocalRuntime.estimate(String,List)",
                driven(ON_DISK, e -> e.runtime.estimate(REF, List.of(512)), Gate.Kind.ESTIMATE));
        DRIVEN.put("LocalRuntime.facts(String,Capability)", driven(ON_DISK, e -> e.runtime.facts(REF, Capability.CHAT), INFO));
        DRIVEN.put("LocalRuntime.sizes(String,Capability)", driven(ON_DISK, e -> e.runtime.sizes(REF, Capability.CHAT), INFO));
        DRIVEN.put("LocalRuntime.voices(String,Capability)", driven(ON_DISK, e -> e.runtime.voices(REF, Capability.CHAT), INFO));
        DRIVEN.put("LocalRuntime.contexts(String,Capability)", driven(ON_DISK, e -> e.runtime.contexts(REF, Capability.CHAT), INFO));
        DRIVEN.put("LocalRuntime.defaultContextLength(String,Capability)",
                driven(ON_DISK, e -> e.runtime.defaultContextLength(REF, Capability.CHAT), INFO));
        DRIVEN.put("LocalRuntime.info(String,Capability,Set)",
                driven(ON_DISK, e -> e.runtime.info(REF, Capability.CHAT, Set.of(Capability.CHAT)), INFO, INFO, INFO, INFO));
        DRIVEN.put("LocalRuntime.mayInform(String)", driven(DECIDED, e -> e.runtime.mayInform(e.found.key()), INFO));
        DRIVEN.put("LocalRuntime.forCall(String,Capability)", driven(NOTHING, DECIDED, RUN));
        DRIVEN.put("LocalRuntime.forCall(Resolved)", driven(e -> e.resolved = e.runtime.resolveForCall(REF, Capability.CHAT),
                e -> e.runtime.forCall(e.resolved), RUN));
        DRIVEN.put("LocalRuntime.companionForCall(String,Kind)", driven(GateCoverageTest::vadOnDisk,
                e -> e.runtime.companionForCall("silero-vad", ModelSet.Kind.VAD), RUN));
        DRIVEN.put("LocalRuntime.companionForCall(Resolved)", driven(e -> {
            vadOnDisk(e);
            return e.resolved = e.runtime.resolveCompanionForCall("silero-vad", ModelSet.Kind.VAD);
        }, e -> e.runtime.companionForCall(e.resolved), RUN));
        DRIVEN.put("LocalRuntime.groupForCall(String,String,Map)", driven(GateCoverageTest::upsamplerOnDisk,
                e -> e.runtime.groupForCall("flux3-klein", ModelCatalog.UPSAMPLER, Map.of()), RUN));
        DRIVEN.put("LocalRuntime.withFile(Found,String,Path)",
                driven(DECIDED, e -> e.runtime.withFile(e.found, "gguf", e.embedding), RUN));
        DRIVEN.put("LocalRuntime.pinsOnCall(Found)", driven(e -> {   // a call pins a model its host keeps pinned
            e.runtime.savedPins(id -> true);
            return ON_DISK.run(e);
        }, CHAT, RUN, PIN));
        // an import of a file in the cache already: decided as a download is, and nothing read
        DRIVEN.put("LocalRuntime.importModel(String,Path)", driven(GateCoverageTest::miniLmOnDisk,
                e -> e.runtime.importModel("all-minilm-l6-v2", appFile(e)), Gate.Kind.DOWNLOAD));
        DRIVEN.put("LocalRuntime.download(String)", driven(NOTHING, e -> {
            var d = e.runtime.download(REF);
            return d == null ? null : d.result().get();
        }, Gate.Kind.DOWNLOAD));
        DRIVEN.put("LocalRuntime.cancel(String,boolean)", driven(NOTHING, e -> e.runtime.cancel(REF, true), Gate.Kind.CANCEL));

        NO_MODEL.put("LocalRuntime.in(Shared)", "gives the runtime itself: trusted in-JVM plumbing (see Gate)");
        NO_MODEL.put("LocalRuntime.pool()", "the pool itself: trusted in-JVM plumbing (see Gate)");
        NO_MODEL.put("LocalRuntime.models()", "the lookup itself: trusted in-JVM plumbing (see Gate)");
        NO_MODEL.put("LocalRuntime.downloads()", "the downloads themselves: trusted in-JVM plumbing (see Gate)");
        NO_MODEL.put("LocalRuntime.settings()", "its settings");
        NO_MODEL.put("LocalRuntime.closed()", "whether it is closed");
        NO_MODEL.put("LocalRuntime.close()", "unloads; leases nothing");
        NO_MODEL.put("LocalRuntime.close(Duration)", "unloads; leases nothing");
        NO_MODEL.put("LocalRuntime.gate(Gate)", "sets the gate");
        NO_MODEL.put("LocalRuntime.workerEnvironment(Consumer)", "sets what the workers its loads start are given");
        NO_MODEL.put("LocalRuntime.loadable(Consumer)", "sets the host's check, which the decided load, pin or estimate asks");
        NO_MODEL.put("LocalRuntime.poolKey(String)", "a key's lookup: what a host finds a model in the pool by");
        NO_MODEL.put("LocalRuntime.leases(Capability,Leases)", "a provider registering how it leases");
        NO_MODEL.put("LocalRuntime.leases(Capability,Set,Leases)", "a provider registering how it leases");
        NO_MODEL.put("LocalRuntime.leases(Capability,Set,boolean,Leases)", "a provider registering how it leases");
        NO_MODEL.put("LocalRuntime.runs(Capability,String)", "whether a provider runs an engine");
        NO_MODEL.put("LocalRuntime.leasable()", "the uses providers registered");
        NO_MODEL.put("LocalRuntime.callAdmission()", "how a call leases: a setting");
        NO_MODEL.put("LocalRuntime.reportsUnloaded(Supplier)", "sets what a load's report may name");
        NO_MODEL.put("LocalRuntime.report(String,Loading)",
                "words a load already decided on; names what it unloaded only as reportsUnloaded allows");
        NO_MODEL.put("LocalRuntime.savedPins(Predicate)", "sets which ids a call pins; the call decides (pinsOnCall)");
        NO_MODEL.put("LocalRuntime.savedPins(Predicate,ToIntFunction)", "as savedPins(Predicate)");
        NO_MODEL.put("LocalRuntime.savedPins(Predicate,ToIntFunction,BiPredicate)", "as savedPins(Predicate)");
        NO_MODEL.put("LocalRuntime.onRequested(Consumer)", "sets a listener");
        NO_MODEL.put("LocalRuntime.requested(String)", "marks a model on disk as served; fetches and leases nothing");
        NO_MODEL.put("LocalRuntime.downloadId(String)", "a name's id, worked out without the Hub");
        NO_MODEL.put("LocalRuntime.resolveForCall(String,Capability)", "resolves only: the decision is on its result (forCall)");
        NO_MODEL.put("LocalRuntime.resolveCompanionForCall(String,Kind)", "resolves only, as resolveForCall");
        NO_MODEL.put("LocalRuntime.context(Found,int)", "reads the header of a Found its caller already has");
        NO_MODEL.put("LocalRuntime.defaultContext(Found)", "as context(Found,int)");
        for (String s : List.of("info(String,Set,Entry,Sizes)", "info(String,Capability,Set,Entry,Sizes,Contexts)",
                "info(String,Capability,Set,Entry,Sizes,Contexts,String)",
                "info(String,Capability,Set,Entry,Sizes,Contexts,String,List)"))
            NO_MODEL.put("LocalRuntime." + s, "static: formats what its caller has");

        // the provider SPI
        // refused, a model is left out of the listing, not the listing failed: refused, it lists nothing
        DRIVEN.put("InProcessProvider.models()", new Entry(ON_DISK, e -> {
            var listed = e.provider.models();
            return listed.isEmpty() ? null : listed;
        }, null));
        DRIVEN.put("InProcessProvider.importModel(String,Path,boolean)", driven(GateCoverageTest::miniLmOnDisk,
                e -> e.provider.importModel("all-minilm-l6-v2", appFile(e), false), Gate.Kind.DOWNLOAD));   // its info reads nothing here
        DRIVEN.put("InProcessProvider.download(String,Consumer)", driven(NOTHING, e -> e.provider.download(REF, p -> {}).result().get(),
                Gate.Kind.DOWNLOAD, INFO, INFO, INFO, INFO));   // and listed once downloaded
        DRIVEN.put("InProcessProvider.manage(String,Action)", driven(ON_DISK, e -> e.provider.manage(REF, LocalProvider.Action.LOAD),
                LOAD, INFO, INFO, INFO, INFO));
        DRIVEN.put("InProcessProvider.manage(String,Action,int)",
                driven(ON_DISK, e -> e.provider.manage(REF, LocalProvider.Action.PIN, 0), PIN, INFO, INFO, INFO, INFO));
        DRIVEN.put("InProcessProvider.estimate(String,List)", driven(ON_DISK, e -> e.provider.estimate(REF, List.of(512)),
                Gate.Kind.ESTIMATE));
        NO_MODEL.put("InProcessProvider.open(String)", "finds the model without fetching or leasing it; its calls decide");
        NO_MODEL.put("InProcessProvider.capabilities()", "the provider's uses");
        NO_MODEL.put("InProcessProvider.idleTimeout()", "a setting");
        NO_MODEL.put("InProcessProvider.close()", "stops calls; leases nothing");
        NO_MODEL.put("InProcessProvider.templateTraits(Path)", "an engine hook, on a file its caller has");
        NO_MODEL.put("InProcessProvider.engines()", "the engines it runs");
        NO_MODEL.put("InProcessProvider.readsTemplates()", "whether it reads templates");
        NO_MODEL.put("InProcessProvider.gated()", "whether its runtime has a gate");
        // what a provider's engine module builds on: each goes through call(), driven by the capabilities below
        for (String s : List.of("call(String,Capability,Function)", "call(String,Capability,LoadListener,Function)",
                "call(String,Capability,UnaryOperator,Function)",
                "call(String,Capability,LoadListener,Stopper,Function)", "callAsync(String,Capability,BiFunction)",
                "callAsync(String,Capability,LoadListener,BiFunction)",
                "callAsync(String,Capability,LoadListener,BiFunction,BiFunction)",
                "callAsync(String,Capability,UnaryOperator,BiFunction)",
                "callAsync(String,Capability,UnaryOperator,LoadListener,BiFunction)",
                "callAsyncStopping(String,Capability,Function)",
                "callAsyncStopping(String,Capability,LoadListener,BiFunction,BiFunction)",
                "listening(String,ListenOptions,Consumer,long,SpeechProbabilities,Function)"))
            NO_MODEL.put("InProcessProvider." + s, "leases through call(), which the capability entries drive");
        for (String s : List.of("model(String,Set)", "load(Found)", "load(Found,Context)", "stop(AutoCloseable)",
                "slots(Found)", "extraBytes(Found)", "extraBytes(Found,Context)", "takesContextSize(Found)",
                "contextLength(Found,int)", "voices(Found)", "runtime()", "checkOpen()", "listeningFrames(int)"))
            NO_MODEL.put("InProcessProvider." + s, "an engine module's hook or helper, called once a model is decided");
        NO_MODEL.put("InProcessProvider.holding(String,Capability,String,long,Supplier)",
                "holds budget for a call's own memory inside a call already leased");
        NO_MODEL.put("InProcessProvider.hold(String,Capability,String,long)", "as holding");
        NO_MODEL.put("InProcessProvider.workerOptions()", "the options its engines' workers start with: a value");
        NO_MODEL.put("InProcessProvider.markingFirstOutput(Consumer)",
                "wraps a call's stream of pieces inside a call already leased, to tell the GPU gate its first output");

        // the capability interfaces a model implements
        DRIVEN.put("Chat.chat(List)", driven(NOTHING, CHAT, RUN));
        DRIVEN.put("Chat.chatAsync(List)", driven(NOTHING, e -> chat(e).chatAsync(List.of(Message.user("hi"))).get(), RUN));
        DRIVEN.put("Chat.chat(ChatRequest,Consumer)",
                driven(NOTHING, e -> chat(e).chat(ChatRequest.of(List.of(Message.user("hi"))), d -> {}), RUN));
        DRIVEN.put("Chat.chatAsync(ChatRequest,Consumer)",
                driven(NOTHING, e -> chat(e).chatAsync(ChatRequest.of(List.of(Message.user("hi"))), d -> {}).get(), RUN));
        DRIVEN.put("Embedder.embed(List)", driven(NOTHING, e -> ((Embedder) e.provider.open(e.embedding.toString()))
                .embed(List.of("hi")), RUN));
        NO_MODEL.put("Model.id()", "its name");
        NO_MODEL.put("Model.capabilities()", "its traits");
        NO_MODEL.put("Model.is(Class)", "its traits");
        NO_MODEL.put("Model.as(Class)", "a cast");
    }

    static Chat chat(Env e) { return (Chat) e.provider.open(REF); }

    /** The catalogue's voice detector, in the cache already: its blob named for the catalogue's hash, as the Hub's tools name it. */
    static Object vadOnDisk(Env e) throws Exception {
        ModelSet.Source s = ModelCatalog.byName("silero-vad").orElseThrow().parts().getFirst().primary();
        return ResolvedTest.cached(e.cache, s.repo(), s.revision(), s.file(), "vad".getBytes(), s.sha256());
    }

    /** The catalogue's MiniLM in the cache already, its blob named for the catalogue's hash, as an import would place it. */
    static Object miniLmOnDisk(Env e) throws Exception {
        ModelSet.Source s = ModelCatalog.byName("all-minilm-l6-v2").orElseThrow().parts().getFirst().primary();
        return ResolvedTest.cached(e.cache, s.repo(), s.revision(), s.file(), "minilm".getBytes(), s.sha256());
    }

    /** The file an app ships, to import: an absolute path to a regular file beside the cache. */
    static Path appFile(Env e) throws Exception {
        Path f = e.cache.resolveSibling("app-minilm.gguf");
        if (!java.nio.file.Files.exists(f)) java.nio.file.Files.write(f, "minilm".getBytes());
        return f;
    }

    /** FLUX 3 Image Klein's prompt upsampler in the cache already, each file's blob named for its hash, as the Hub's tools name it. */
    static Object upsamplerOnDisk(Env e) throws Exception {
        for (var part : ModelCatalog.require("flux3-klein").group(ModelCatalog.UPSAMPLER).parts()) {
            ModelSet.Source s = part.primary();
            byte[] content = part.role().getBytes();
            String blob = s.sha256() != null ? s.sha256() : gitSha1(content);
            ResolvedTest.cached(e.cache, s.repo(), s.revision(), s.file(), content, blob);
        }
        return null;
    }

    /** Git's hash of a file's bytes, which names the blob of a file the Hub keeps in git. */
    static String gitSha1(byte[] content) throws Exception {
        var sha1 = java.security.MessageDigest.getInstance("SHA-1");
        sha1.update(("blob " + content.length + "\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return java.util.HexFormat.of().formatHex(sha1.digest(content));
    }

    /** The entry points: by reflection, so that a new one is found without being named here. */
    static Set<String> entryPoints() {
        Set<String> out = new TreeSet<>();
        for (Method m : LocalRuntime.class.getDeclaredMethods())
            if (Modifier.isPublic(m.getModifiers()) && !m.isSynthetic()) out.add(signature(m));
        for (Method m : InProcessProvider.class.getDeclaredMethods())
            if ((Modifier.isPublic(m.getModifiers()) || Modifier.isProtected(m.getModifiers())) && !m.isSynthetic())
                out.add(signature(m));
        for (Method m : LocalProvider.class.getMethods())   // the SPI's, as a provider over this runtime has them
            if (!Modifier.isStatic(m.getModifiers())) out.add(signature(InProcessProvider.class, m));
        for (Class<?> api : List.of(Chat.class, Embedder.class, Model.class))
            for (Method m : api.getMethods()) if (!Modifier.isStatic(m.getModifiers())) out.add(signature(m));
        return out;
    }

    static String signature(Method m) { return signature(m.getDeclaringClass(), m); }

    static String signature(Class<?> on, Method m) {
        return on.getSimpleName() + "." + m.getName() + "(" + Arrays.stream(m.getParameterTypes()).map(Class::getSimpleName)
                .collect(Collectors.joining(",")) + ")";
    }

    @Test void everyEntryPointIsClassified() {
        Set<String> classified = new LinkedHashSet<>(NO_MODEL.keySet());
        DRIVEN.keySet().forEach(k -> classified.add(k.contains(" ") ? k.substring(0, k.indexOf(' ')) : k));
        Set<String> missing = new TreeSet<>(entryPoints());
        missing.removeAll(classified);
        assertEquals(Set.of(), missing, "public entry points neither driven nor listed as touching no model");
        Set<String> gone = new TreeSet<>(classified);
        gone.removeAll(entryPoints());
        assertEquals(Set.of(), gone, "listed, but no longer an entry point");
    }

    // ---- the runs ----

    /** A runtime over a fresh cache, with a stub provider, and the gate to drive it through. */
    final class Env implements AutoCloseable {
        final Path cache;
        final SharedState shared = new SharedState();
        final LocalRuntime runtime;
        final Stub provider;
        final Path embedding;
        final List<Decision> decisions = new CopyOnWriteArrayList<>();
        final List<Found> leases = new CopyOnWriteArrayList<>();
        volatile boolean refusing, recording;
        Found found;
        Resolved resolved;

        Env(String name) throws Exception {
            Path root = Files.createDirectories(dir.resolve(name.replaceAll("[^A-Za-z0-9]", "_")));
            cache = root.resolve("hf");
            FornaxHub hub = FornaxHub.builder().cacheRoot(cache).endpoint(fake.endpoint()).token(fake.token)
                    .modelFolders(ModelFolders.none()).offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10)).build();
            runtime = new LocalRuntime(new LocalRuntime.Settings(hub, 1L << 30, 1L << 29, null, 2048, 1, List.of(REF), true,
                    LocalRuntime.Loading.ON_REQUEST, Map.of(), Map.of(), LocalModels.Wording.IN_PROCESS, PullListener.NONE,
                    s -> {}), MadeUp.roomy());
            shared.get(LocalRuntime.class, () -> runtime);
            provider = new Stub(shared);
            embedding = Files.write(root.resolve("embed.gguf"),
                    GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
            runtime.models().leasing = f -> { if (recording) leases.add(f); };
            runtime.gate((model, kind) -> {
                if (!recording) return;
                decisions.add(new Decision(model, kind, model.onDisk(), CallScope.key()));
                if (refusing) throw new GateRefusedException(model, kind, "refused by the test");
            });
        }

        @Override public void close() {
            provider.close();
            shared.close();
        }
    }

    record Decision(Resolved model, Gate.Kind kind, boolean onDisk, CallScope.Key asker) {}

    /** Who each entry point is driven for: bound on the driving thread, and so on any decision it leads to. */
    static final CallScope.Key ASKER = CallScope.of("test", "asker");

    /** {@code s} run with {@link #ASKER} bound, as a host binds who a call is for. */
    static Object asking(Step s, Env e) throws Exception {
        Exception[] failed = {null};
        Object got = CallScope.call(ASKER, () -> {
            try { return s.run(e); }
            catch (Exception x) {
                failed[0] = x;
                return null;
            }
        });
        if (failed[0] != null) throw failed[0];
        return got;
    }

    @Test void eachFetchAndLeaseHasItsOwnDecision() throws Exception {
        List<String> failures = new ArrayList<>();
        for (var d : DRIVEN.entrySet()) {
            try (Env e = new Env(d.getKey() + " allowed")) {
                d.getValue().prepare().run(e);
                int fetched = fake.contentRequests();
                e.recording = true;
                try { asking(d.getValue().drive(), e); }
                catch (Exception x) { failures.add(d.getKey() + ": failed with a gate that allows it: " + x); continue; }
                e.recording = false;
                check(d.getKey(), d.getValue(), e, fake.contentRequests() - fetched, failures);
            }
        }
        assertEquals(List.of(), failures);
    }

    void check(String name, Entry entry, Env e, int fetches, List<String> failures) throws Exception {
        List<Gate.Kind> kinds = e.decisions.stream().map(Decision::kind).toList();
        if (kinds.isEmpty()) failures.add(name + ": no decision");
        if (entry.decides() != null && !kinds.equals(entry.decides())) failures.add(name + ": decided " + kinds + ", not " + entry.decides());
        if (e.decisions.stream().anyMatch(x -> x.asker() != ASKER)) failures.add(name + ": decided without its caller's key");
        List<Decision> leasing = e.decisions.stream().filter(x -> x.model().use().isPresent()
                && EnumSet.of(Gate.Kind.RUN, Gate.Kind.LOAD, Gate.Kind.PIN).contains(x.kind())).toList();
        if (e.leases.size() > leasing.size()) failures.add(name + ": " + e.leases.size() + " leases, " + leasing.size() + " decisions");
        for (int i = 0; i < Math.min(e.leases.size(), leasing.size()); i++)
            if (!sameFiles(leasing.get(i).model(), e.leases.get(i)))
                failures.add(name + ": leased " + e.leases.get(i).files() + ", decided on " + leasing.get(i).model());
        long fetchDecisions = e.decisions.stream().filter(x -> !x.onDisk()).count();
        if (fetches > 0 && fetchDecisions != 1) failures.add(name + ": " + fetches + " fetches, " + fetchDecisions + " decisions on what wasn't on disk");
    }

    /**
     * A catalogue model not downloaded is estimated from the catalogue, and with a gate decided on as the files its
     * download would fetch: those the catalogue pins, by commit and SHA-256, without asking the Hub anything (#1408). An
     * estimate is cheap and has no side effects; a refusal is what the caller gets, and nothing is fetched either way.
     */
    @Test void aCatalogueEstimateIsDecidedOnThePinnedFilesWithoutTheHub() throws Exception {
        ModelSet set = ModelCatalog.require("qwen3-4b");
        for (boolean refusing : List.of(false, true)) {
            try (Env e = new Env("catalogue estimate " + refusing)) {
                int asked = fake.requests();
                e.recording = true;
                e.refusing = refusing;
                if (refusing)
                    assertTrue(refusal(assertThrows(RuntimeException.class,
                            () -> e.runtime.estimate(set.id(), List.of(4096)))), "the refusal");
                else assertEquals(1, e.runtime.estimate(set.id(), List.of(4096)).size());
                assertEquals(asked, fake.requests(), "the Hub asked nothing");
                assertEquals(List.of(Gate.Kind.ESTIMATE), e.decisions.stream().map(Decision::kind).toList());
                Resolved decided = e.decisions.getFirst().model();
                assertEquals(set.parts().size(), decided.files().size());
                for (int i = 0; i < set.parts().size(); i++) {
                    ModelSet.Source s = set.parts().get(i).primary();
                    Resolved.File f = decided.files().get(i);
                    assertEquals(List.of(s.repo().toLowerCase(java.util.Locale.ROOT), s.revision(), s.file(), s.sha256()),
                            List.of(f.repo().orElseThrow(), f.commit().orElseThrow(), f.path().orElseThrow(),
                                    f.sha256().orElseThrow()), "as the catalogue pins it");
                }
                assertTrue(e.leases.isEmpty(), "nothing leased");
                assertTrue(Files.notExists(e.cache) || !Files.list(e.cache).findAny().isPresent(), "nothing written");
            }
        }
    }

    /** Whether the files leased are those decided on: each by its SHA-256, or by its real path for a file known by it. */
    static boolean sameFiles(Resolved decided, Found leased) throws Exception {
        for (Resolved.File f : decided.files()) {
            Path p = leased.files().get(f.role());
            if (p == null) return false;
            if (f.by() == Resolved.By.PATH ? !p.toRealPath().equals(f.onDisk().orElseThrow())
                    : !ResolvedTest.sha256(Files.readAllBytes(p)).equals(f.sha256().orElseThrow())) return false;
        }
        return true;
    }

    @Test void aRefusalFetchesAndLeasesNothingAndIsWhatTheCallerGets() throws Exception {
        List<String> failures = new ArrayList<>();
        for (var d : DRIVEN.entrySet()) {
            try (Env e = new Env(d.getKey() + " refused")) {
                d.getValue().prepare().run(e);
                int fetched = fake.contentRequests();
                e.recording = e.refusing = true;
                Object got;
                try { got = d.getValue().drive().run(e); }
                catch (Exception x) {
                    if (!refusal(x)) failures.add(d.getKey() + ": failed with " + x + ", not the refusal");
                    got = null;
                }
                e.recording = false;
                if (got != null) failures.add(d.getKey() + ": gave " + got + " though refused");
                if (!e.leases.isEmpty()) failures.add(d.getKey() + ": leased " + e.leases);
                if (fake.contentRequests() != fetched) failures.add(d.getKey() + ": fetched though refused");
            }
        }
        assertEquals(List.of(), failures);
    }

    /** Whether the gate's refusal is what was thrown, or what caused it (an async call's future). */
    static boolean refusal(Throwable t) {
        for (; t != null; t = t.getCause()) if (t instanceof GateRefusedException) return true;
        return false;
    }

    /** An engine that loads nothing, answers every chat with "ok" and every embedding with none. */
    static class Stub extends InProcessProvider {
        Stub(Shared shared) { super(shared, EnumSet.of(Capability.CHAT, Capability.EMBEDDING)); }

        @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

        /** The models it loaded. */
        final List<Found> loaded = new CopyOnWriteArrayList<>();

        @Override protected AutoCloseable load(Found found) {
            loaded.add(found);
            return () -> {};
        }

        @Override protected void stop(AutoCloseable model) {}

        @Override protected boolean takesContextSize(Found found) { return true; }

        final class Handle extends InProcessProvider.Handle implements Chat, Embedder {
            Handle(String id, Set<Capability> traits) { super(id, traits); }

            @Override public Reply chat(List<Message> messages) {
                return call(id(), Capability.CHAT, (AutoCloseable m) -> new Reply("ok", "stop", 1, 1));
            }

            @Override public CompletableFuture<Reply> chatAsync(List<Message> messages) {
                return callAsync(id(), Capability.CHAT, (AutoCloseable m, CompletableFuture<Reply> out) -> new Reply("ok", "stop", 1, 1));
            }

            @Override public CompletableFuture<Reply> chatAsync(ChatRequest request, Consumer<ChatDelta> onDelta) {
                return chatAsync(request.messages());
            }

            @Override public Embeddings embed(List<String> texts) {
                return call(id(), Capability.EMBEDDING, (AutoCloseable m) -> new Embeddings(new float[0][], 0));
            }
        }
    }
}
