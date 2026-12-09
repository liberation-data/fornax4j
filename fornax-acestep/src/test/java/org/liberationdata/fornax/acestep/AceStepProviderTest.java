package org.liberationdata.fornax.acestep;

import java.util.EnumSet;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.InProcessProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.ModelRefusedException;
import org.liberationdata.fornax.UnknownModelException;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.SongMaker;
import org.liberationdata.fornax.api.SongRequest;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.internal.Songs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** acestep.cpp's request as fornax song and Fornax4j Server send it, and the provider, without a model or the engine. */
class AceStepProviderTest {
    @TempDir Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    AceStepProvider provider() {
        // the runtime a Fornax's first provider makes, but over an offline hub of the test's own
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        return new AceStepProvider(shared);
    }

    /**
     * A stand-in for fornax-yue2's provider, as Fornax makes it from its factory over the same shared state: for
     * yue2.cpp's sets. Made after this module's, as ServiceLoader may.
     */
    InProcessProvider yue2() {
        return new InProcessProvider(shared, EnumSet.of(Capability.SONG), Set.of("yue2.cpp")) {
            @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits) {}; }

            @Override protected AutoCloseable load(Found f) { throw new AssertionError("nothing loads"); }

            @Override protected void stop(AutoCloseable model) {}
        };
    }

    @Test
    void isFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream().anyMatch(p -> p.type() == AceStepProvider.Factory.class));
    }

    /** Every catalogue song set of acestep.cpp's, by the engine name the catalogue gives it, and no other model: YuE2's is fornax-yue2's. */
    @Test
    void opensAceStepsSongSetsOnly() {
        try (var p = provider(); var other = yue2()) {
            assertEquals(Set.of(Capability.SONG), p.capabilities());
            assertEquals(Set.of("acestep.cpp"), p.engines());
            assertEquals(Set.of(Capability.SONG), p.open("ace-step-turbo").capabilities());
            for (var set : ModelCatalog.all())
                if (set.kind() == Kind.SONG) assertEquals(set.engine().equals("acestep.cpp"), p.open(set.id()) != null, set.id());
            assertNull(p.open("yue2"));
            assertNull(p.open("qwen3-4b"));
            assertNull(p.open("no such model"));
        }
    }

    /**
     * Without fornax-yue2, its song set isn't "no model here" but the module to add, as Fornax says for a use no
     * engine here has; nothing is downloaded or loaded (#580).
     */
    @Test
    void withoutYue2SaysToAddIt() {
        try (var p = provider()) {
            var set = assertThrows(IllegalStateException.class, () -> p.open("yue2"));
            assertEquals("No local provider for SONG on yue2.cpp (yue2): add org.fornax4j:fornax-yue2 "
                    + "(or org.fornax4j:fornax, every engine), or set fornax.server to use a Fornax4j Server", set.getMessage());
            assertThrows(IllegalStateException.class, () -> p.download("yue2", d -> {}));
            assertEquals(Set.of(Capability.SONG), p.open("ace-step-turbo").capabilities(), "its own sets still open");
            assertNull(p.open("qwen3-4b"), "and a model of a use it hasn't is still another provider's");
        }
    }

    /**
     * A song is found for song generation: YuE2's set, a model of another kind and a path (a song is a set of files) are
     * refused by the lookup before anything is downloaded, a name naming nothing too, and a closed provider refuses the call.
     */
    @Test
    void songsRefuseWhatIsntAnAceStepSet() throws Exception {
        var r = new Songs.Request("folk", null, 1, 7, null);
        var p = provider();
        assertEquals("yue2 runs on yue2.cpp, not on acestep.cpp", assertThrows(ModelRefusedException.class, () -> p.song("yue2", r)).getMessage());
        assertThrows(ModelRefusedException.class, () -> p.song("qwen3-4b", r));
        var path = assertThrows(ModelRefusedException.class, () -> p.song(Files.write(dir.resolve("song.gguf"), new byte[] {1}).toString(), r));
        assertTrue(path.getMessage().contains("needs several files"), path.getMessage());
        assertThrows(UnknownModelException.class, () -> p.song("no such model", r));
        p.close();
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class, () -> p.song("ace-step-turbo", r)).getMessage());
    }

    /**
     * A prompt, lyrics or length past Songs' bounds (which AceStepModel's caption and lyrics bounds are) is refused
     * with the server's message before a model is looked for, let alone loaded, as Yue2Provider refuses it.
     */
    @Test
    void songsRefuseARequestPastSongsBoundsBeforeTheLookup() {
        try (var p = provider()) {
            String prompt = "a".repeat(AceStepModel.MAX_CAPTION), lyrics = "a".repeat(AceStepModel.MAX_LYRICS);
            Map<String, Songs.Request> past = Map.of(
                    "prompt can be at most 2048 characters", new Songs.Request(prompt + "a", null, 1, 7, null),
                    "lyrics can be at most 8192 characters", new Songs.Request("folk", lyrics + "a", 1, 7, null),
                    "duration can be at most 600", new Songs.Request("folk", null, Songs.MAX_SECONDS + 1, 7, null));
            past.forEach((message, r) -> {
                var e = assertThrows(IllegalArgumentException.class, () -> p.song("no such model", r));
                assertFalse(e instanceof UnknownModelException, message);
                assertEquals(message, e.getMessage());
            });
            var most = new Songs.Request(prompt, lyrics, Songs.MAX_SECONDS, 7, null);
            assertThrows(UnknownModelException.class, () -> p.song("no such model", most), "taken at the bound");
        }
    }

    /**
     * A request AceStepModel.checked refuses, as the provider builds it, is refused with checked's own message before
     * the model is looked up or loaded, whichever refusal it is: the provider runs that one check first rather than
     * knowing its rules. Neither a name naming nothing (no UnknownModelException) nor a catalogue set over an empty
     * offline hub (no download or load) gets further. Half a surrogate pair is what a Songs.Request can carry past
     * Songs.check: a caption or lyrics past their bounds is refused by Songs.check first, naming the field, and the
     * provider writes the other keys itself.
     */
    @Test
    void aRequestAceStepModelRefusesIsRefusedBeforeTheLookupOrLoad() {
        try (var p = provider()) {
            for (var r : new Songs.Request[] {new Songs.Request("folk\ud800", null, 1, 7, null), new Songs.Request("folk \udd1e", null, 1, 7, null),
                    new Songs.Request("folk \udd1e\ud834", null, 1, 7, null), new Songs.Request("folk", "la\udd1e", 1, 7, null),
                    new Songs.Request("folk", "[Verse]\n\ud800", 60, 7, 16)}) {
                String message = assertThrows(IllegalArgumentException.class, () -> AceStepModel.checked(AceStepProvider.request(
                        ModelCatalog.require("ace-step-turbo"), r.prompt(), r.lyrics(), r.seconds(), r.seed(), r.steps()))).getMessage();
                assertEquals(message, assertThrows(IllegalArgumentException.class, () -> p.checkRequest(r)).getMessage(), "checkRequest, for the server");
                for (String model : new String[] {"no such model", "ace-step-turbo", "ace-step"}) {
                    var e = assertThrows(IllegalArgumentException.class, () -> p.song(model, r));
                    assertFalse(e instanceof UnknownModelException, model);
                    assertEquals(message, e.getMessage(), model);
                }
            }
            // one it takes gets to the lookup, and a catalogue set to the offline hub's download
            var taken = new Songs.Request("folk", "la", 1, 7, null);
            p.checkRequest(taken);
            p.checkRequest(new Songs.Request("folk", null, 1, 7, null));
            assertThrows(UnknownModelException.class, () -> p.song("no such model", taken));
            assertThrows(RuntimeException.class, () -> p.song("ace-step-turbo", taken));
        }
    }

    /**
     * A set opened here is fornax-api's SongMaker (SongProvider's handle), and its calls, sync and async, check the
     * request first as a server does (fornax-api's bounds, a seed past 32 bits among them, then AceStepModel.checked),
     * before the model is looked up or loaded; one it takes gets to the offline hub, a failed future for the async call.
     */
    @Test
    void aSetIsASongMakerThatChecksTheRequestFirst() {
        try (var p = provider()) {
            SongMaker maker = p.open("ace-step-turbo").as(SongMaker.class);
            Map<String, SongRequest> refused = Map.of(
                    "duration can be at most 600", SongRequest.of("folk").withSeconds(601),
                    "seed can be at most 4294967295", SongRequest.of("folk").withSeed(1L << 32),
                    "prompt can be at most 2048 characters", SongRequest.of("a".repeat(2049)));
            refused.forEach((message, r) -> {
                assertEquals(message, assertThrows(IllegalArgumentException.class, () -> maker.song(r)).getMessage());
                assertEquals(message, assertThrows(IllegalArgumentException.class, () -> maker.songAsync(r)).getMessage());
            });
            var half = SongRequest.of("folk\ud800").withSeconds(1);
            String checked = assertThrows(IllegalArgumentException.class, () -> p.checkRequest(new Songs.Request(
                    half.prompt(), null, 1, 7, null))).getMessage();
            assertEquals(checked, assertThrows(IllegalArgumentException.class, () -> maker.song(half)).getMessage());
            assertEquals(checked, assertThrows(IllegalArgumentException.class, () -> maker.songAsync(half)).getMessage());
            var taken = SongRequest.of("folk").withSeconds(1).withSeed(7);
            assertThrows(RuntimeException.class, () -> maker.song(taken), "the offline hub has no set to load");
            var e = assertThrows(ExecutionException.class, () -> maker.songAsync(taken).get(10, TimeUnit.SECONDS));
            assertFalse(e.getCause() instanceof IllegalArgumentException && !(e.getCause() instanceof UnknownModelException),
                    "the request was taken: " + e.getCause());
        }
    }

    private static Map<?, ?> request(String set, String lyrics, Integer steps) {
        return (Map<?, ?>) Json.parse(AceStepProvider.request(ModelCatalog.require(set), "folk, \"warm\" voice", lyrics, 30, 42, steps));
    }

    /** The request's caption, length and seed (both the DiT's and the LM's), with the turbo DiT's 8 steps unless asked. */
    @Test void carriesTheRequestWithTheTurboStepsByDefault() {
        var r = request("ace-step", "[Verse] la", null);
        assertEquals("folk, \"warm\" voice", r.get("caption"));
        assertEquals("[Verse] la", r.get("lyrics"));
        assertEquals(30L, r.get("duration"));
        assertEquals(42L, r.get("seed"));
        assertEquals(42L, r.get("lm_seed"));
        assertEquals((long) AceStepProvider.STEPS, r.get("inference_steps"));
        assertEquals(20L, request("ace-step", null, 20).get("inference_steps"));
    }

    /** No lyrics: a set with the lyric LM writes its own (an empty string asks it to); one without makes an instrumental. */
    @Test void noLyricsAreTheLmsOrAnInstrumental() {
        assertEquals("", request("ace-step", null, null).get("lyrics"));
        assertEquals("", request("ace-step-xl", null, null).get("lyrics"));
        assertEquals("[Instrumental]", request("ace-step-turbo", null, null).get("lyrics"));
        assertEquals("[Instrumental]", request("ace-step-xl-turbo", null, null).get("lyrics"));
        assertEquals("[Chorus] oh", request("ace-step-turbo", "[Chorus] oh", null).get("lyrics"), "given lyrics are sung");
    }

    /**
     * A refusal for a request the lyric LM can't hold names its context in tokens and what shares it, the song's audio
     * codes counted for the request's length (#557), as the provider's song adds it to the engine's reason.
     */
    @Test void theContextLimitNamesTheLmsContextAndTheSongsCodes() {
        assertEquals("ACE-Step's lyric LM has a context of 8192 tokens, shared by the prompt and lyrics, the plan it writes "
                + "and the song's audio codes, up to 5 a second and 100 more (3100 for 600 seconds): shorten the lyrics or the "
                + "prompt, or ask for a shorter song", AceStepProvider.contextLimit(600));
        assertTrue(AceStepProvider.contextLimit(30).contains("(250 for 30 seconds)"), AceStepProvider.contextLimit(30));
    }
}
