package org.fornax4j;

import org.fornax4j.LocalModels.Found;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Chat;
import org.fornax4j.api.Message;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FakeHub;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.PullListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A {@link Gate} on a runtime: none changes nothing; with one, two names for the same files share one loaded model and
 * one decision each on equal values, a model resolved to new content never leases the older load, a file changed
 * between its decision and its lease is refused, and a model no decision found is never leased. Against a Hub on
 * localhost ({@link FakeHub}), with a stub engine, on the CPU.
 */
class GateTest {
    static final String REPO = GateCoverageTest.REPO, FILE = GateCoverageTest.FILE, REF = GateCoverageTest.REF;

    @TempDir Path dir;
    FakeHub fake;
    final SharedState shared = new SharedState();
    LocalRuntime runtime;
    GateCoverageTest.Stub provider;
    final List<Resolved> decided = new CopyOnWriteArrayList<>();

    @BeforeEach void start() throws Exception {
        fake = new FakeHub();
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).endpoint(fake.endpoint()).token(fake.token)
                .modelFolders(ModelFolders.none()).offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10)).build();
        runtime = new LocalRuntime(new LocalRuntime.Settings(hub, 1L << 30, 1L << 29, null, 2048, 1, List.of(), true,
                LocalRuntime.Loading.ON_REQUEST, Map.of(), Map.of(), LocalModels.Wording.IN_PROCESS, PullListener.NONE,
                s -> {}), MadeUp.roomy());
        shared.get(LocalRuntime.class, () -> runtime);
        provider = new GateCoverageTest.Stub(shared);
    }

    @AfterEach void stop() {
        provider.close();
        shared.close();
        fake.close();
    }

    /** The reference, in the cache as the Hub's tools lay it out: a blob named for its hash, linked from its snapshot. */
    Path cachedReference() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(4096);
        return ResolvedTest.cached(dir.resolve("hf"), REPO, "c".repeat(40), FILE, content, ResolvedTest.sha256(content));
    }

    void chat(String name) { ((Chat) provider.open(name)).chat(List.of(Message.user("hi"))); }

    /** A gate that lets everything through, keeping what it decided on, and asking each file's SHA-256, as a rule might. */
    void gateHashing() {
        runtime.gate((model, kind) -> {
            decided.add(model);
            model.files().forEach(Resolved.File::sha256);
        });
    }

    /** Without a gate, nothing is resolved, hashed or asked of the Hub, and each model is keyed by its name, as before. */
    @Test void noGateChangesNothing() throws Exception {
        cachedReference();
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        chat(REF);
        chat(local.toString());
        runtime.manage(REF, LocalProvider.Action.PIN, f -> {});
        runtime.sizes(local.toString(), Capability.CHAT);
        runtime.load(runtime.models().find(local.toString(), Capability.CHAT, false));   // found without the runtime: no decision needed
        assertEquals(0, runtime.models().hashes().hashed(), "nothing hashed");
        assertEquals(0, fake.requests(), "nothing asked of the Hub: both on disk");
        assertEquals(java.util.Set.of(LocalModels.key(Capability.CHAT, REF), LocalModels.key(Capability.CHAT, local.toString())),
                runtime.pool().entries().stream().map(ModelPool.Entry::key).collect(java.util.stream.Collectors.toSet()),
                "keyed by name");

        runtime.gate((model, kind) -> {});
        runtime.gate(null);   // and none again: as before
        chat(local.toString());
        assertEquals(0, runtime.models().hashes().hashed());
    }

    /** A reference, and a path to its file in the Hub cache: one model, decided on alike, and loaded once. */
    @Test void twoNamesForTheSameFileShareOneLoadedModel() throws Exception {
        Path link = cachedReference();
        runtime.gate((model, kind) -> decided.add(model));
        chat(REF);
        chat(link.toString());
        assertEquals(2, decided.size());
        assertEquals(decided.get(0).identity(), decided.get(1).identity(), "the same files, decided on");
        assertEquals(1, provider.loaded.size(), "one loaded model, shared");
        assertEquals(1, runtime.pool().entries().size());
    }

    /** A file rewritten since it was loaded resolves to new content, which loads anew rather than lease the older load. */
    @Test void newContentNeverLeasesTheOlderLoad() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        gateHashing();
        chat(local.toString());
        Files.write(local, InProcessDownloadTest.chatGguf(3072));
        chat(local.toString());
        assertEquals(2, provider.loaded.size(), "loaded again, for its new content");
        assertNotEquals(provider.loaded.get(0).key(), provider.loaded.get(1).key());
    }

    /** A file whose hash the gate decided on, changed before the lease, isn't leased. */
    @Test void aFileChangedBetweenItsDecisionAndItsLeaseIsRefused() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        gateHashing();
        Found f = runtime.forCall(local.toString(), Capability.CHAT);
        Files.write(local, InProcessDownloadTest.chatGguf(3072));
        var e = assertThrows(GateRefusedException.class, () -> runtime.load(f));
        assertTrue(e.getMessage().contains("changed"), e.getMessage());
        assertEquals(List.of(), provider.loaded);
    }

    /** With a gate, a model found around the runtime is leased by no one: not by a host's load, nor by the lookup's own lease. */
    @Test void aModelNoDecisionFoundIsNeverLeased() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        runtime.gate((model, kind) -> decided.add(model));
        Found around = runtime.models().find(local.toString(), Capability.CHAT, false);
        assertThrows(GateRefusedException.class, () -> runtime.load(around));
        assertThrows(GateRefusedException.class, () -> runtime.pin(around));
        assertThrows(GateRefusedException.class, () -> runtime.models().lease(around, 0, 1, f -> (AutoCloseable) () -> {}));
        assertEquals(List.of(), decided, "nothing to decide on: it wasn't found for a decision");
        assertEquals(List.of(), provider.loaded);
    }

    /** A gate's own failure is a refusal too, so no caller takes it for something else. */
    @Test void aGatesFailureIsARefusal() throws Exception {
        Path local = Files.write(dir.resolve("local.gguf"), InProcessDownloadTest.chatGguf(2048));
        runtime.gate((model, kind) -> { throw new IllegalArgumentException("no"); });
        var e = assertThrows(GateRefusedException.class, () -> chat(local.toString()));
        assertInstanceOf(IllegalArgumentException.class, e.getCause());
        assertEquals(Gate.Kind.RUN, e.kind());
        assertThrows(GateRefusedException.class, () -> runtime.sizes(local.toString(), Capability.CHAT), "not UNKNOWN");
    }
}
