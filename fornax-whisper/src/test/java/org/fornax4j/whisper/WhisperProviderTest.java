package org.fornax4j.whisper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Audio;
import org.fornax4j.LocalRuntime;
import org.fornax4j.ModelRefusedException;
import org.fornax4j.UnknownModelException;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.ListenOptions;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.Transcription;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.whisper.internal.Transcripts;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** fornax-whisper's provider without a model or the native library: what it opens, refuses and gives back. */
class WhisperProviderTest {
    /** What transcribing takes beside the model, held against the budget (#460): the mono mix, two 16 kHz copies, the spectrogram. */
    @Test void transcribingHoldsItsCopiesAndSpectrogram() {
        assertEquals(4L * (16_000 + 2 * 16_000 + 128 * 101), Transcripts.workingBytes(16_000, 16_000));
        assertEquals(4L * (48_000 + 2 * 16_000 + 128 * 101), Transcripts.workingBytes(48_000, 48_000), "a second at 48 kHz");
        long hour = Transcripts.workingBytes(48_000L * 3600, 48_000);
        assertTrue(hour > 1L << 30 && hour < 3L << 29, "an hour is about 1.2 GB: " + hour);
    }

    @TempDir Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    WhisperProvider provider() {
        // the runtime a Fornax's first provider makes, but over a hub of the test's own
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        return new WhisperProvider(shared);
    }

    @Test
    void isFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream().anyMatch(p -> p.type() == WhisperProvider.Factory.class));
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertEquals(Set.of(Capability.TRANSCRIPTION, Capability.WORD_TIMES, Capability.LANGUAGE),
                    fornax.transcriber("whisper-base.en").capabilities(),
                    "a Whisper set times its words (#582) and takes a language (#691)");
        }
    }

    @Test
    void opensWhisperModelsOnly() throws Exception {
        try (var p = provider()) {
            assertEquals(Set.of(Capability.TRANSCRIPTION), p.capabilities());
            // a whisper.cpp file's too (#582, #691)
            var timed = Set.of(Capability.TRANSCRIPTION, Capability.WORD_TIMES, Capability.LANGUAGE);
            assertEquals(timed, p.open("ggerganov/whisper.cpp:ggml-base.en.bin").capabilities());
            Path file = Files.writeString(dir.resolve("my-whisper.bin"), "not loaded");
            assertEquals(timed, p.open(file.toString()).capabilities());
            assertNull(p.open("qwen3-4b"));
            assertNull(p.open("no such model"));
            // Qwen3-ASR's sets are fornax-llama's provider's (#553), which isn't here: the module to add, not "no model"
            var asr = assertThrows(IllegalStateException.class, () -> p.open("qwen3-asr-0.6b"));
            assertTrue(asr.getMessage().startsWith("No local provider for TRANSCRIPTION on llama.cpp (qwen3-asr-0.6b): "
                    + "add org.fornax4j:fornax-llama"), asr.getMessage());
            assertThrows(IllegalStateException.class, () -> p.download("qwen3-asr-0.6b", d -> {}));
        }
    }

    /** {@link #provider()}'s, but downloading nothing it wasn't started with: an application's that turned them off. */
    WhisperProvider providerWithoutDownloads(String... models) {
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        var d = LocalRuntime.Settings.defaults(hub);
        shared.get(LocalRuntime.class, () -> new LocalRuntime(new LocalRuntime.Settings(hub, d.budgetBytes(), d.idleTimeout(),
                d.contextSize(), d.parallel(), List.of(models), false, d.embeddings(), d.embeddingSha256(), d.wording(), d.pulls(), d.log())));
        return new WhisperProvider(shared);
    }

    /**
     * A live transcription needs the catalogue's voice detector (#679): where it isn't downloaded and may not be, listen()
     * says so as a model not served is refused, with the pull that fetches it, before the model is loaded (there is no
     * native library here: a load would fail with UnsatisfiedLinkError) or anything is held.
     */
    @Test
    void listenRefusesWithoutTheVoiceDetectorWhereNothingIsDownloaded() throws Exception {
        Path model = Files.writeString(dir.resolve("my-whisper.bin"), "not loaded");
        try (var p = providerWithoutDownloads(model.toString())) {
            Transcriber t = p.open(model.toString()).as(Transcriber.class);
            var e = assertThrows(UnknownModelException.class, () -> t.listen(ListenOptions.of(48_000), ev -> {}));
            assertTrue(e.getMessage().startsWith("no model silero-vad here: it isn't downloaded")
                    && e.getMessage().contains("fornax pull silero-vad"), e.getMessage());
            assertThrows(NullPointerException.class, () -> t.listen(null, ev -> {}));
            assertThrows(NullPointerException.class, () -> t.listen(ListenOptions.of(16_000), null));
        }
    }

    /**
     * "auto" detects the language on Whisper, live as in a whole transcription: listen() takes it as no language, so
     * it isn't checked (that would load the native library, which isn't here) and goes on to the detector's refusal.
     */
    @Test
    void listenTakesAutoAsDetect() throws Exception {
        Path model = Files.writeString(dir.resolve("my-whisper.bin"), "not loaded");
        try (var p = providerWithoutDownloads(model.toString())) {
            Transcriber t = p.open(model.toString()).as(Transcriber.class);
            var e = assertThrows(UnknownModelException.class, () -> t.listen(ListenOptions.of(16_000).withLanguage("auto"), ev -> {}));
            assertTrue(e.getMessage().startsWith("no model silero-vad here"), e.getMessage());
        }
    }

    /**
     * Every window of a live transcription is read greedily, Partial or Final (the stream doesn't say which), with the
     * stream's language and its prompt; the rest are whisper's defaults, as a whole transcription has them.
     */
    @Test
    void listeningReadsEachWindowGreedilyWithTheLanguageAndPrompt() {
        var o = WhisperProvider.windowOptions("en", "Earlier text. Fornax4j, kiln");
        assertEquals(1, o.beamSize(), "greedy");
        assertEquals(WhisperModel.Options.DEFAULT.withBeamSize(1).withLanguage("en").withInitialPrompt("Earlier text. Fornax4j, kiln"), o);
        assertEquals(WhisperModel.Options.DEFAULT.withBeamSize(1), WhisperProvider.windowOptions(null, null), "detected, no prompt");
    }

    /** A window's reading gives its words as a whole transcription does: stripped, timed, each with its probability. */
    @Test
    void aWindowsReadingGivesItsWordsWithTheirProbabilitiesAndLanguage() {
        var heard = new Transcript(" Hello there.", "en", List.of(
                new Transcript.Segment(0.1, 0.92, " Hello there.", List.of(new Transcript.Word(0.1, 0.5, " Hello", 0.9f),
                        new Transcript.Word(0.5, 0.92, " there.", 0.25f)))));
        var d = WhisperProvider.decoded(heard);
        assertEquals(List.of(new Transcription.Word("Hello", 0.1, 0.5, (double) 0.9f), new Transcription.Word("there.", 0.5, 0.92, (double) 0.25f)),
                d.words());
        assertEquals("en", d.language());
        assertEquals("jw", WhisperProvider.decoded(new Transcript("", "jw", List.of())).language(), "whisper's own code, as transcribe gives it");
        assertNull(WhisperProvider.decoded(new Transcript("", null, List.of())).language());
        assertEquals(List.of(), WhisperProvider.decoded(new Transcript("", "en", List.of())).words());
    }

    /**
     * A stream holds whisper's working memory over its window and backlog (60 s at the stream's rate), as a
     * transcription of that much would, and its detector's few MB.
     */
    @Test
    void listeningHoldsTheWorkingMemoryOfItsWindowAndBacklog() {
        assertEquals(Transcripts.workingBytes(60L * 48_000, 48_000) + SileroVad.BYTES, WhisperProvider.listeningBytes(48_000));
        long bytes = WhisperProvider.listeningBytes(16_000);
        assertTrue(bytes > 10L << 20 && bytes < 40L << 20, "tens of MB, not hundreds: " + bytes);
    }

    @Test
    void refusesAudioBeforeLoadingAnything() {
        try (var p = provider()) {
            // no native library here: a call that got as far as loading would fail with UnsatisfiedLinkError
            Transcriber t = p.open("whisper-base.en").as(Transcriber.class);
            assertThrows(IllegalArgumentException.class, () -> t.transcribe(new float[0], 16000));
            assertThrows(IllegalArgumentException.class, () -> t.transcribe(new float[] {0}, 4000));
            assertThrows(IllegalArgumentException.class, () -> t.transcribe(new float[] {0}, 16000, "en\0"));
            // async alike: thrown before a future is made
            assertThrows(IllegalArgumentException.class, () -> t.transcribeAsync(new float[0], 16000, null, x -> {}));
            assertThrows(IllegalArgumentException.class, () -> t.transcribeAsync(new float[] {0}, 16000, "en\0", x -> {}));
            assertThrows(NullPointerException.class, () -> t.transcribeAsync(new float[] {0}, 16000, null, null));
        }
    }

    /**
     * The server's whole transcripts (Transcripts) find the model for transcription by name, whatever the name says: a
     * whisper file whose name doesn't say whisper, which open() takes for a chat model, still gets as far as loading,
     * told as the load's progress; the lookup's refusals are the provider's, each failing the future; a closed provider
     * refuses the call, and a null listener is refused before a future is made.
     */
    @Test
    void transcriptFindsTheModelForTranscriptionWhateverItsName() throws Exception {
        Audio audio = Audio.ofMono(new float[1600], 16000);
        Path file = Files.writeString(dir.resolve("ggml-base.en.bin"), "not a model");
        var p = provider();
        assertNull(p.open(file.toString()), "its name says chat");
        List<org.fornax4j.api.Progress> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        Throwable loading = failure(p.transcriptAsync(file.toString(), audio, null, null, told::add));
        assertFalse(loading instanceof IllegalArgumentException, "found, and refused only by whisper as it loads: " + loading);
        assertTrue(told.contains(new org.fornax4j.api.Progress(0, 0.1, "Loading the model")), told.toString());
        assertInstanceOf(ModelRefusedException.class, failure(p.transcriptAsync("kokoro", audio, null, null, x -> {})));
        assertInstanceOf(UnknownModelException.class, failure(p.transcriptAsync("no such model", audio, null, null, x -> {})));
        assertThrows(NullPointerException.class, () -> p.transcriptAsync("whisper-base.en", audio, null, null, null));
        p.close();
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class,
                () -> p.transcriptAsync("whisper-base.en", audio, "en", "a prompt", x -> {})).getMessage());
    }

    /** What {@code call} failed with, waited for at most 10 seconds. */
    private static Throwable failure(java.util.concurrent.CompletableFuture<?> call) {
        return assertThrows(java.util.concurrent.ExecutionException.class,
                () -> call.get(10, java.util.concurrent.TimeUnit.SECONDS)).getCause();
    }

    /** The route's language and prompt reach whisper's options; left out, they are whisper's defaults. */
    @Test
    void transcriptPassesTheLanguageAndPrompt() {
        var o = WhisperProvider.options("en", "Fornax4j, kiln");
        assertEquals("en", o.language());
        assertEquals("Fornax4j, kiln", o.initialPrompt());
        assertEquals(WhisperModel.Options.DEFAULT.withLanguage("en").withInitialPrompt("Fornax4j, kiln"), o);
        assertEquals(WhisperModel.Options.DEFAULT, WhisperProvider.options(null, null));
    }

    @Test
    void givesTheTextLanguageAndWordsAsAServersClientDoes() {
        assertEquals(new Transcription("Hello there.", "en"), Transcripts.transcription(new Transcript(" Hello there. ", "en", List.of())));
        assertEquals("jw", Transcripts.transcription(new Transcript("", "jw", List.of())).language());   // whisper's own code
        assertNull(Transcripts.transcription(new Transcript("", null, List.of())).language());   // no speech, none asked for
        var heard = new Transcript(" Hello there.", "en", List.of(
                new Transcript.Segment(0.1, 0.5, " Hello", List.of(new Transcript.Word(0.1, 0.5, " Hello", 0.9f))),
                new Transcript.Segment(0.5, 0.92, " there.", List.of(new Transcript.Word(0.5, 0.92, "there.", 0.8f)))));
        assertEquals(List.of(new Transcription.Word("Hello", 0.1, 0.5, (double) 0.9f),
                        new Transcription.Word("there.", 0.5, 0.92, (double) 0.8f)),
                Transcripts.transcription(heard).words(), "every segment's, in order, without the space before, with its probability");
    }
}
