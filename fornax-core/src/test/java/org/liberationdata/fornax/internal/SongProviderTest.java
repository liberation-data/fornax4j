package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.ContextFullException;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.api.SongMaker;
import org.liberationdata.fornax.api.SongRequest;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.GgufHeaderTest;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** A song engine's provider, with an engine that refuses every song as its LM's context full: no native library. */
class SongProviderTest {
    static final String SET = "ace-step";
    static final String ENGINE_SAID = "the song fills the language model's context";

    @TempDir Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    /** A provider of acestep.cpp's sets whose engine throws {@link #failure} for every song. */
    static final class Refusing extends SongProvider<AutoCloseable> {
        volatile RuntimeException failure = new ContextFullException(ENGINE_SAID);

        Refusing(Shared shared) { super(shared, Set.of("acestep.cpp")); }

        @Override protected AutoCloseable load(Found f) { return () -> {}; }
        @Override protected void stop(AutoCloseable model) {}
        @Override protected String checked(String model, Songs.Request r) { Songs.check(r); return "{}"; }
        @Override protected Audio generate(AutoCloseable model, String json) { throw failure; }
        @Override protected String contextLimit(Songs.Request r) { return "the limit for " + r.seconds() + " seconds"; }
    }

    /** The provider over an offline hub with the set "downloaded": a file of a header for each of its parts. */
    Refusing provider() throws Exception {
        Path models = dir.resolve("models");
        for (var part : ModelCatalog.require(SET).parts()) {
            Path f = models.resolve(part.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, GgufHeaderTest.gguf("general.architecture", "acestep"));
        }
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(models)))
                .offline(true).token(null).build();
        shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        return new Refusing(shared);
    }

    /**
     * A request the engine's LM can't hold is a ContextFullException (fornax-api's too) with the engine's reason and
     * the limit the provider names for the request's length, the engine's own as its cause, by every way to a song:
     * the server's call, and fornax-api's SongMaker, its async call too (#557).
     */
    @Test
    void aSongTheLmCantHoldNamesTheLimit() throws Exception {
        try (var p = provider()) {
            String said = ENGINE_SAID + ": the limit for 120 seconds";
            var full = assertThrows(ContextFullException.class, () -> p.song(SET, new Songs.Request("folk", "la", 120, 7, null)));
            assertEquals(said, full.getMessage());
            assertSame(p.failure, full.getCause());
            SongMaker maker = p.open(SET).as(SongMaker.class);
            var request = SongRequest.of("folk").withLyrics("la").withSeconds(120).withSeed(7);
            assertEquals(said, assertThrows(org.liberationdata.fornax.api.ContextFullException.class, () -> maker.song(request)).getMessage());
            var e = assertThrows(ExecutionException.class, () -> maker.songAsync(request).get(10, TimeUnit.SECONDS));
            assertInstanceOf(ContextFullException.class, e.getCause());
            assertEquals(said, e.getCause().getMessage());
        }
    }

    /** Any other failure of the engine is as it threw it, its message not added to. */
    @Test
    void anotherFailureIsAsTheEngineThrewIt() throws Exception {
        try (var p = provider()) {
            var other = new IllegalStateException("fornax_acestep_run failed (rc=2): ace_lm_generate failed");
            p.failure = other;
            assertSame(other, assertThrows(IllegalStateException.class, () -> p.song(SET, new Songs.Request("folk", null, 30, 7, null))));
        }
    }
}
