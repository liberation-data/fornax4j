package org.liberationdata.fornax.tts;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.Speaker;
import org.liberationdata.fornax.api.Voice;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.GgufHeaderTest;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** fornax-tts's provider without a model or the native library: what it opens and refuses. */
class TtsProviderTest {
    @TempDir Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();
    /** The runtime {@link #provider} made. */
    LocalRuntime runtime;

    @AfterEach
    void closeShared() { shared.close(); }

    TtsProvider provider() {
        // the runtime a Fornax's first provider makes, but over a hub of the test's own, and its model folder
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(true).token(null).build();
        runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        return new TtsProvider(shared);
    }

    @Test
    void isFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream().anyMatch(p -> p.type() == TtsProvider.Factory.class));
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertEquals(Set.of(Capability.SPEECH), fornax.speaker("kokoro").capabilities());
        }
    }

    @Test
    void opensSpeechSetsOnly() throws Exception {
        try (var p = provider()) {
            assertEquals(Set.of(Capability.SPEECH), p.capabilities());
            assertEquals(Set.of(Capability.SPEECH), p.open("Kokoro").capabilities());
            assertNull(p.open("flux2-klein"));
            assertNull(p.open("whisper-base.en"));
            assertNull(p.open("ggml-org/Kokoro-82M-GGUF:F32"));   // a reference is one file: speech needs its mmproj too
            assertNull(p.open(Files.writeString(dir.resolve("kokoro.gguf"), "not loaded").toString()));
        }
    }

    @Test
    void refusesARequestBeforeLoadingAnything() {
        try (var p = provider()) {
            // no native library here: a call that got as far as loading would fail with UnsatisfiedLinkError
            Speaker s = p.open("kokoro").as(Speaker.class);
            assertEquals("text is required", assertThrows(IllegalArgumentException.class, () -> s.speak(" ")).getMessage());
            assertThrows(IllegalArgumentException.class, () -> s.speak("a".repeat(4097)));
            assertEquals("voice must be the name of a voice, not a file",
                    assertThrows(IllegalArgumentException.class, () -> s.speak("Hi", "@/some/clip.wav")).getMessage());
            assertEquals("speed must be from 0.25 to 4", assertThrows(IllegalArgumentException.class, () -> s.speak("Hi", null, 8)).getMessage());
        }
    }

    @Test
    void aClosedProviderRefusesCalls() {
        var p = provider();
        Speaker s = p.open("kokoro").as(Speaker.class);
        p.close();
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class, () -> s.speak("Hi")).getMessage());
    }

    /** A catalogue speech set "downloaded": each of its files a header in the test's model folder, its mmproj this one. */
    void onDisk(String id, byte[] mmproj) throws Exception {
        for (var p : ModelCatalog.require(id).parts()) {
            Path f = dir.resolve("models").resolve(p.primary().file());
            Files.createDirectories(f.getParent());
            Files.write(f, p.role().equals("mmproj") ? mmproj : GgufHeaderTest.gguf("general.architecture", "kokoro"));
        }
    }

    /**
     * The listing gives a speech set's voices without loading it, read from its mmproj's header (no native library here:
     * a load would fail): Kokoro's each with its language and gender, its default first; none for a set whose voices
     * aren't known without loading it (LFM3-Audio's are the engine's own). A model route's answer says them as the
     * listing does.
     */
    @Test
    void theListingGivesASpeechSetsVoicesWithoutLoadingIt() throws Exception {
        onDisk("kokoro", VoicesTest.mmproj("kokoro", "af_heart", VoicesTest.KOKORO));
        onDisk("lfm3-audio", VoicesTest.mmproj("lfm3a_gen", null, List.of()));
        try (var p = provider()) {
            Map<String, ModelInfo> listed = p.models().stream().collect(Collectors.toMap(ModelInfo::id, m -> m));
            ModelInfo kokoro = listed.get("kokoro");
            assertEquals(ModelInfo.State.NOT_LOADED, kokoro.state());
            assertEquals(VoicesTest.KOKORO.size(), kokoro.voices().size());
            assertEquals(new Voice("af_heart", "en-US", "female"), kokoro.voices().getFirst());
            assertTrue(kokoro.voices().contains(new Voice("bm_george", "en-GB", "male")), kokoro.voices().toString());
            assertEquals(List.of(), listed.get("lfm3-audio").voices());
            assertEquals(kokoro.voices(), runtime.info("kokoro", Capability.SPEECH, kokoro.capabilities()).voices(),
                    "the answer a load or pin gives, as the listing");
        }
    }

    /**
     * An mmproj whose header can't be read lists no voices and isn't remembered so: once the file is replaced, its voices
     * are read; and once it changes again, read anew, not taken from the cache.
     */
    @Test
    void aDamagedOrChangedMmprojIsReadAgain() throws Exception {
        byte[] whole = VoicesTest.mmproj("kokoro", "af_heart", VoicesTest.KOKORO);
        onDisk("kokoro", java.util.Arrays.copyOf(whole, whole.length - 20));
        try (var p = provider()) {
            assertEquals(List.of(), p.models().stream().filter(m -> m.id().equals("kokoro")).findFirst().orElseThrow()
                    .voices(), "a damaged header: none known");
            onDisk("kokoro", whole);
            assertEquals(VoicesTest.KOKORO.size(), runtime.voices("kokoro", Capability.SPEECH).size());
            onDisk("kokoro", VoicesTest.mmproj("kokoro", "bm_george", List.of("bm_george")));
            assertEquals(List.of(new Voice("bm_george", "en-GB", "male")), runtime.voices("kokoro", Capability.SPEECH));
        }
    }
}
