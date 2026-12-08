package org.liberationdata.fornax;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Two providers for one use, each for its own engine's catalogue sets, as fornax-acestep's and fornax-yue2's are for
 * songs: each opens, lists, loads and calls its own sets alone, and the runtime's warm, load and pin go to the one for
 * a set's engine.
 */
class EngineProvidersTest {
    @TempDir Path dir;
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    /** A song provider for these engines' sets: it says which sets it loaded, and calls give back the set's name. */
    static final class Singer extends InProcessProvider {
        final List<String> loaded = new CopyOnWriteArrayList<>();
        /** What loading a set takes besides its files ({@link #extraBytes}). */
        volatile long extra;

        Singer(Shared shared, Set<String> engines) { super(shared, EnumSet.of(Capability.SONG), engines); }

        @Override protected Model model(String id, Set<Capability> traits) {
            return new Handle(id, traits) {};
        }

        @Override protected AutoCloseable load(Found f) {
            loaded.add(f.key());
            return () -> {};
        }

        @Override protected void stop(AutoCloseable model) {}

        @Override protected long extraBytes(Found f) { return extra; }

        String sing(String model) { return call(model, Capability.SONG, m -> model); }
    }

    /**
     * A song set on disk as a provider lists it, not loaded: sized by its files, one byte a part here, as a load would
     * claim them (this provider adds nothing besides), of its catalogue kind.
     */
    static ModelInfo listed(String id) {
        long n = ModelCatalog.require(id).parts().size();
        return new ModelInfo(id, Set.of(Capability.SONG), ModelInfo.State.NOT_LOADED, 0, n, n, false, null, -1, -1, "song");
    }

    /** The runtime in the shared state, over model folders where the ACE-Step turbo set and YuE2 are on disk. */
    LocalRuntime runtime(String... models) throws Exception {
        for (String id : List.of("ace-step-turbo", "yue2"))
            for (var p : ModelCatalog.require(id).parts()) {
                Path f = dir.resolve("models").resolve(p.primary().file());
                Files.createDirectories(f.getParent());
                Files.write(f, new byte[] {1});
            }
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(true).token(null).build();
        var d = LocalRuntime.Settings.defaults(hub);
        var settings = new LocalRuntime.Settings(hub, d.budgetBytes(), d.idleTimeout(), d.contextSize(), d.parallel(), List.of(models),
                false, d.embeddings(), d.embeddingSha256(), d.wording(), d.pulls(), d.log());
        return shared.get(LocalRuntime.class, () -> new LocalRuntime(settings));
    }

    @Test
    void eachProviderOpensListsAndCallsItsOwnEnginesSetsAlone() throws Exception {
        runtime();
        try (var ace = new Singer(shared, Set.of("acestep.cpp")); var yue = new Singer(shared, Set.of("yue2.cpp"))) {
            assertNotNull(ace.open("ace-step-turbo"));
            assertNull(ace.open("yue2"), "YuE2's set: the other provider's");
            assertNull(yue.open("ace-step-turbo"));
            assertEquals(Set.of(Capability.SONG), yue.open("song:yue2-3b").capabilities(), "by its alias too");
            assertEquals(List.of(listed("ace-step-turbo")), ace.models());
            assertEquals(List.of(listed("yue2")), yue.models());

            assertEquals("yue2", yue.sing("yue2"));
            assertEquals(List.of("SONG:yue2"), yue.loaded);
            var refused = assertThrows(ModelRefusedException.class, () -> ace.sing("yue2"), "never loaded by another engine's loader");
            assertEquals("yue2 runs on yue2.cpp, not on acestep.cpp", refused.getMessage());
            assertEquals(List.of(), ace.loaded);
        }
    }

    /**
     * A call for another engine's set is refused before its files are looked for: a set that isn't downloaded isn't
     * downloaded (gigabytes) only to be refused.
     */
    @Test
    void aCallForAnotherEnginesSetIsRefusedBeforeItIsDownloaded() throws Exception {
        runtime();
        for (var p : ModelCatalog.require("yue2").parts()) Files.delete(dir.resolve("models").resolve(p.primary().file()));
        try (var ace = new Singer(shared, Set.of("acestep.cpp"))) {
            var refused = assertThrows(ModelRefusedException.class, () -> ace.sing("song:yue2-3b"));
            assertEquals("yue2 runs on yue2.cpp, not on acestep.cpp", refused.getMessage());
            var image = assertThrows(ModelRefusedException.class, () -> ace.sing("flux2-klein"), "another kind: refused for it");
            assertTrue(image.getMessage().contains("song generation takes"), image.getMessage());
            assertEquals(List.of(), ace.loaded);
        }
    }

    /** The runtime's own loads go to the provider for the set's engine, whichever was made first. */
    @Test
    void warmLoadAndPinGoToTheProviderForTheSetsEngine() throws Exception {
        LocalRuntime runtime = runtime("yue2", "ace-step-turbo");
        try (var ace = new Singer(shared, Set.of("acestep.cpp")); var yue = new Singer(shared, Set.of("yue2.cpp"))) {
            runtime.warm();
            assertEquals(List.of("SONG:ace-step-turbo"), ace.loaded);
            assertEquals(List.of("SONG:yue2"), yue.loaded);
            runtime.pool().unloadAll();
            runtime.load(runtime.models().findDownloaded("yue2", Capability.SONG));
            runtime.pin(runtime.models().findDownloaded("ace-step-turbo", Capability.SONG));
            assertEquals(List.of("SONG:yue2", "SONG:yue2"), yue.loaded);
            assertEquals(List.of("SONG:ace-step-turbo", "SONG:ace-step-turbo"), ace.loaded);
        }
    }

    /**
     * A set is sized by the provider for its engine, whichever was made first, as its load is: the size listed is what
     * the load claims of the pool. With no provider here for its engine, its size is unknown, never a failed listing.
     */
    @Test
    void aSetIsSizedByTheProviderForItsEngineAsItsLoadIs() throws Exception {
        LocalRuntime runtime = runtime();
        try (var yue = new Singer(shared, Set.of("yue2.cpp"))) {
            yue.extra = 20;
            assertEquals(LocalRuntime.Sizes.UNKNOWN, runtime.sizes("ace-step-turbo", Capability.SONG), "no provider for its engine");
            try (var ace = new Singer(shared, Set.of("acestep.cpp"))) {
                ace.extra = 10;
                for (var p : List.of(ace, yue)) {
                    String id = p == ace ? "ace-step-turbo" : "yue2";
                    long n = ModelCatalog.require(id).parts().size();
                    var listed = p.models().getFirst();
                    assertEquals(new LocalRuntime.Sizes(n + p.extra, n), runtime.sizes(id, Capability.SONG), id);
                    assertEquals(n + p.extra, listed.sizeBytes(), id);
                    assertEquals(n, listed.diskBytes(), id);
                    p.sing(id);
                    long claimed = runtime.pool().entries().stream().filter(e -> e.key().equals("SONG:" + id))
                            .findFirst().orElseThrow().sizeBytes();
                    assertEquals(listed.sizeBytes(), claimed, id + ": what its load claimed");
                }
            }
        }
    }

    /**
     * fornax-api's load, unload and pin ({@link InProcessProvider#manage}) leave another engine's set to the provider
     * that runs it, as open does: null, so that {@code Fornax.load} asks the next provider, never an answer from this one.
     */
    @Test
    void manageLeavesAnotherEnginesSetToItsProvider() throws Exception {
        runtime();
        try (var ace = new Singer(shared, Set.of("acestep.cpp")); var yue = new Singer(shared, Set.of("yue2.cpp"))) {
            for (var action : org.liberationdata.fornax.api.spi.LocalProvider.Action.values()) {
                assertNull(ace.manage("yue2", action), action + ": YuE2's set, the other provider's");
                assertNull(ace.manage("song:yue2-3b", action), action + ": by its alias too");
                assertNull(yue.manage("ace-step-turbo", action), action.toString());
            }
            assertEquals(List.of(), yue.loaded);
            var pinned = yue.manage("yue2", org.liberationdata.fornax.api.spi.LocalProvider.Action.PIN);
            assertEquals(ModelInfo.State.LOADED, pinned.state());
            assertTrue(pinned.pinned());
            assertEquals(List.of("SONG:yue2"), yue.loaded);
            assertEquals(List.of(pinned), yue.models());
            assertEquals(List.of(listed("ace-step-turbo")), ace.models(), "not listing YuE2's");
            assertEquals(ModelInfo.State.LOADED,
                    ace.manage("ace-step-turbo", org.liberationdata.fornax.api.spi.LocalProvider.Action.LOAD).state());
            assertEquals(List.of("SONG:ace-step-turbo"), ace.loaded);
        }
    }

    /**
     * fornax-api's download ({@link InProcessProvider#download}) leaves another engine's set to the provider that runs
     * it, as open and manage do: null, so that {@code Fornax.download} asks the next provider, never an answer from this one.
     */
    @Test
    void downloadLeavesAnotherEnginesSetToItsProvider() throws Exception {
        runtime();
        try (var ace = new Singer(shared, Set.of("acestep.cpp")); var yue = new Singer(shared, Set.of("yue2.cpp"))) {
            assertNull(ace.download("yue2", p -> {}), "YuE2's set, the other provider's");
            assertNull(ace.download("song:yue2-3b", p -> {}), "by its alias too");
            assertNull(yue.download("ace-step-turbo", p -> {}));
            var d = yue.download("song:yue2-3b", p -> {});
            assertEquals("yue2", d.id());
            assertEquals(listed("yue2"), d.result().get(), "on disk already: done at once");
            assertEquals(List.of(), yue.loaded);
        }
    }

    /** A song set is for songs, by its catalogue kind, and found as a set of several files, never one file. */
    @Test
    void aSongSetIsForSongs() throws Exception {
        LocalRuntime runtime = runtime();
        for (String id : List.of("ace-step", "ace-step-turbo", "yue2", "song:yue2-3b"))
            assertEquals(Capability.SONG, runtime.models().use(id), id);
        var f = runtime.models().findDownloaded("ace-step-turbo", Capability.SONG);
        assertEquals(Set.of("text_encoder", "dit", "vae"), f.files().keySet());
        var x = assertThrows(IllegalArgumentException.class, () -> runtime.models().find("qwen3-4b", Capability.SONG, false));
        assertTrue(x.getMessage().contains("song generation takes"), x.getMessage());
        assertThrows(IllegalArgumentException.class, () -> runtime.models().find("ace-step", Capability.CHAT, false));
    }

    /** A set whose engine no provider here runs is refused by name and engine, before anything is downloaded or loaded. */
    @Test
    void aSetOfAnEngineNoProviderRunsIsRefused() throws Exception {
        LocalRuntime runtime = runtime("yue2");
        try (var ace = new Singer(shared, Set.of("acestep.cpp"))) {
            var x = assertThrows(IllegalStateException.class, runtime::warm);
            assertEquals("yue2 runs on yue2.cpp, which no engine module here has", x.getMessage());
            assertEquals(List.of(), ace.loaded);
        }
    }
}
