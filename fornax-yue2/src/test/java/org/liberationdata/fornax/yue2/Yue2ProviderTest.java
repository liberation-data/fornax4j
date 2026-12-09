package org.liberationdata.fornax.yue2;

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

import static org.junit.jupiter.api.Assertions.*;

/** yue2.cpp's request as fornax song and Fornax4j Server send it, and the provider, without a model or the engine. */
class Yue2ProviderTest {
    @TempDir Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    Yue2Provider provider() {
        // the runtime a Fornax's first provider makes, but over an offline hub of the test's own
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        return new Yue2Provider(shared);
    }

    /**
     * A stand-in for fornax-acestep's provider, as Fornax makes it from its factory over the same shared state: for
     * acestep.cpp's sets. Made after this module's, as ServiceLoader may.
     */
    InProcessProvider aceStep() {
        return new InProcessProvider(shared, EnumSet.of(Capability.SONG), Set.of("acestep.cpp")) {
            @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits) {}; }

            @Override protected AutoCloseable load(Found f) { throw new AssertionError("nothing loads"); }

            @Override protected void stop(AutoCloseable model) {}
        };
    }

    @Test
    void isFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream().anyMatch(p -> p.type() == Yue2Provider.Factory.class));
    }

    /** Every catalogue song set of yue2.cpp's, by the engine name the catalogue gives it, and no other model: ACE-Step's are fornax-acestep's. */
    @Test
    void opensYue2sSongSetsOnly() {
        try (var p = provider(); var other = aceStep()) {
            assertEquals(Set.of(Capability.SONG), p.capabilities());
            assertEquals(Set.of("yue2.cpp"), p.engines());
            assertEquals(Set.of(Capability.SONG), p.open("yue2").capabilities());
            for (var set : ModelCatalog.all())
                if (set.kind() == Kind.SONG) assertEquals(set.engine().equals("yue2.cpp"), p.open(set.id()) != null, set.id());
            assertNull(p.open("ace-step-turbo"));
            assertNull(p.open("qwen3-4b"));
            assertNull(p.open("no such model"));
        }
    }

    /**
     * Without fornax-acestep, its song set isn't "no model here" but the module to add, as Fornax says for a use no
     * engine here has; nothing is downloaded or loaded (#580).
     */
    @Test
    void withoutAceStepSaysToAddIt() {
        try (var p = provider()) {
            var set = assertThrows(IllegalStateException.class, () -> p.open("ace-step-turbo"));
            assertEquals("No local provider for SONG on acestep.cpp (ace-step-turbo): add org.fornax4j:fornax-acestep "
                    + "(or org.fornax4j:fornax, every engine), or set fornax.server to use a Fornax4j Server", set.getMessage());
            assertThrows(IllegalStateException.class, () -> p.download("ace-step-turbo", d -> {}));
            assertEquals(Set.of(Capability.SONG), p.open("yue2").capabilities(), "its own sets still open");
            assertNull(p.open("qwen3-4b"), "and a model of a use it hasn't is still another provider's");
        }
    }

    /**
     * A song is found for song generation: an ACE-Step set, a model of another kind and a path (a song is a set of
     * files) are refused by the lookup before anything is downloaded, a name naming nothing too, and a closed provider
     * refuses the call.
     */
    @Test
    void songsRefuseWhatIsntAYue2Set() throws Exception {
        var r = new Songs.Request("rock", null, 1, 7, null);
        var p = provider();
        assertEquals("ace-step-turbo runs on acestep.cpp, not on yue2.cpp",
                assertThrows(ModelRefusedException.class, () -> p.song("ace-step-turbo", r)).getMessage());
        assertThrows(ModelRefusedException.class, () -> p.song("qwen3-4b", r));
        var path = assertThrows(ModelRefusedException.class, () -> p.song(Files.write(dir.resolve("song.gguf"), new byte[] {1}).toString(), r));
        assertTrue(path.getMessage().contains("needs several files"), path.getMessage());
        assertThrows(UnknownModelException.class, () -> p.song("no such model", r));
        p.close();
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class, () -> p.song("yue2", r)).getMessage());
    }

    /**
     * A prompt, lyrics or length past {@link Songs}'s bounds is refused before the model is looked up, so with the
     * server's own message; at each bound the request passes the check and reaches the lookup, which knows no such model.
     */
    @Test
    void songsRefuseARequestPastItsBoundsBeforeTheLookup() {
        try (var p = provider()) {
            String prompt = "p".repeat(Songs.MAX_PROMPT), lyrics = "l".repeat(Songs.MAX_LYRICS);
            Map<String, Songs.Request> past = Map.of(
                    "prompt can be at most 2048 characters", new Songs.Request(prompt + "p", null, 1, 7, null),
                    "prompt is required", new Songs.Request(" ", null, 1, 7, null),
                    "lyrics can be at most 8192 characters", new Songs.Request("rock", lyrics + "l", 1, 7, null),
                    "lyrics has a NUL character in it", new Songs.Request("rock", "a\0b", 1, 7, null),
                    "duration must be a whole number (1 or more)", new Songs.Request("rock", null, 0, 7, null),
                    "duration can be at most 600", new Songs.Request("rock", null, Songs.MAX_SECONDS + 1, 7, null));
            past.forEach((message, r) -> {
                var e = assertThrows(IllegalArgumentException.class, () -> p.song("no such model", r));
                assertFalse(e instanceof UnknownModelException, message);
                assertEquals(message, e.getMessage());
            });
            for (var r : new Songs.Request[] {new Songs.Request(prompt, lyrics, Songs.MAX_SECONDS, 7, null),
                    new Songs.Request("p", null, 1, 7, null)})
                assertThrows(UnknownModelException.class, () -> p.song("no such model", r), "taken at the bound");
        }
    }

    /**
     * A request Yue2Model.checked refuses, as the provider builds it, is refused with checked's own message before the
     * model is looked up or loaded, whichever refusal it is: the provider runs that one check first rather than knowing
     * its rules. Neither a name naming nothing (no UnknownModelException) nor the catalogue's set over an empty offline
     * hub (no download or load) gets further.
     */
    @Test
    void aRequestYue2ModelRefusesIsRefusedBeforeTheLookupOrLoad() {
        try (var p = provider()) {
            for (var r : new Songs.Request[] {new Songs.Request("rock\ud800", null, 1, 7, null), new Songs.Request("rock \udd1e", null, 1, 7, null),
                    new Songs.Request("rock \udd1e\ud834", null, 1, 7, null), new Songs.Request("rock", "la\udd1e", 1, 7, null),
                    new Songs.Request("rock", "[verse]\n\ud800", 60, 7, 16)}) {
                String message = assertThrows(IllegalArgumentException.class,
                        () -> Yue2Model.checked(Yue2Provider.request(r.prompt(), r.lyrics(), r.seconds(), r.seed(), r.steps()))).getMessage();
                assertEquals(message, assertThrows(IllegalArgumentException.class, () -> p.checkRequest(r)).getMessage(), "checkRequest, for the server");
                for (String model : new String[] {"no such model", "yue2"}) {
                    var e = assertThrows(IllegalArgumentException.class, () -> p.song(model, r));
                    assertFalse(e instanceof UnknownModelException, model);
                    assertEquals(message, e.getMessage(), model);
                }
            }
            // one it takes gets to the lookup, and the catalogue's set to the offline hub's download
            var taken = new Songs.Request("rock", "la", 1, 7, null);
            p.checkRequest(taken);
            assertThrows(UnknownModelException.class, () -> p.song("no such model", taken));
            assertThrows(RuntimeException.class, () -> p.song("yue2", taken));
        }
    }

    /** The style, lyrics, length and both seeds; steps only where asked, else the engine's own. */
    @Test void carriesTheRequestWithTheEnginesStepsByDefault() {
        var r = (Map<?, ?>) Json.parse(Yue2Provider.request("rock\n\"loud\"", "[verse] yeah", 60, 9, null));
        assertEquals("rock\n\"loud\"", r.get("style"));
        assertEquals("[verse] yeah", r.get("lyrics"));
        assertEquals(60L, r.get("duration"));
        assertEquals(9L, r.get("seed"));
        assertEquals(9L, r.get("lm_seed"));
        assertFalse(r.containsKey("steps"), "the engine's own");
        assertEquals(16L, ((Map<?, ?>) Json.parse(Yue2Provider.request("rock", null, 60, 9, 16))).get("steps"));
    }

    /** No lyrics: YuE2 writes its own, asked by an empty string. */
    @Test void noLyricsAreYuE2sOwn() {
        assertEquals("", ((Map<?, ?>) Json.parse(Yue2Provider.request("rock", null, 60, 9, null))).get("lyrics"));
    }

    /**
     * A refusal for a request the LM can't hold names its context in tokens and what shares it, the song's semantic
     * frames counted for the request's length (#557), up to 600 seconds' 15000 (#587).
     */
    @Test void theContextLimitNamesTheLmsContextAndTheSongsFrames() {
        assertEquals("YuE2's LM has a context of 24576 tokens, shared by the prompt and lyrics, the score it writes (up to "
                + "4096 tokens) and the song's semantic frames, 25 a second (750 for 30 seconds): shorten the lyrics or the "
                + "prompt, or ask for a shorter song", Yue2Provider.contextLimit(30));
        assertTrue(Yue2Provider.contextLimit(360).contains("(9000 for 360 seconds)"), Yue2Provider.contextLimit(360));
        assertTrue(Yue2Provider.contextLimit(600).contains("(15000 for 600 seconds)"), Yue2Provider.contextLimit(600));
    }

    /**
     * A song past yue2.cpp's default 9000 frames (360 seconds), which a duration lowers but never raises, raises the
     * budget to its length, so it is as long as asked; up to 360 seconds the request leaves the engine's own (#587).
     */
    @Test void aSongOver360SecondsRaisesTheFrameBudgetToItsLength() {
        for (int seconds : new int[] {1, 60, 360})
            assertFalse(((Map<?, ?>) Json.parse(Yue2Provider.request("rock", null, seconds, 9, null))).containsKey("semantic_sampling"),
                    seconds + " seconds: the engine's own budget");
        String at600 = Yue2Provider.request("rock", null, Songs.MAX_SECONDS, 9, null);
        assertEquals(15000L, Json.get(Json.parse(at600), "semantic_sampling", "max_tokens"));
        assertEquals(9025L, Json.get(Json.parse(Yue2Provider.request("rock", null, 361, 9, 16)), "semantic_sampling", "max_tokens"));
        // fornax song's --seconds has no bound of its own: past 600 the budget stays 600 seconds', within what the
        // memory and the LM's context are sized for, and a length yue2.cpp refuses is refused by its duration
        for (int seconds : new int[] {601, 1000, 2_000_000})
            assertEquals(15000L, Json.get(Json.parse(Yue2Provider.request("rock", null, seconds, 9, null)), "semantic_sampling", "max_tokens"),
                    seconds + " seconds");
        assertEquals("duration must be at most 1000000 seconds", assertThrows(IllegalArgumentException.class,
                () -> Yue2Model.checked(Yue2Provider.request("rock", null, 2_000_000, 9, null))).getMessage());
        assertEquals(Json.parse(at600), Json.parse(Yue2Model.checked(at600)), "within what yue2.cpp takes (the LM's context)");
        assertTrue(Yue2Provider.frames(Songs.MAX_SECONDS) + Yue2Model.SCORE_TOKENS < Yue2Model.LM_CONTEXT,
                "the longest song and its score fit the LM's context, with room for the prompt");
    }
}
