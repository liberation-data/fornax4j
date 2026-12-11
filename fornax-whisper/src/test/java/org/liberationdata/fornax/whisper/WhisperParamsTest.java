package org.liberationdata.fornax.whisper;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.whisper.WhisperModel.Options;
import org.liberationdata.fornax.whisper.WhisperModel.Vad;
import org.liberationdata.fornax.whisper.WhisperModel.VadWeights;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.List;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Options as fornax_whisper_params: the Java layout against the C struct (through the native library, skipped without
 * it, and against the LP64 offsets without it), and every option landing in its field.
 */
class WhisperParamsTest {
    static final List<String> FIELDS = List.of("language", "initial_prompt", "vad_model_path", "translate", "n_threads",
            "beam_size", "temperature", "temperature_inc", "entropy_thold", "logprob_thold", "no_speech_thold",
            "max_text_ctx", "suppress_nst", "vad_threshold", "vad_min_speech_ms", "vad_min_silence_ms",
            "vad_max_speech_s", "vad_speech_pad_ms", "vad_samples_overlap");

    static long[] javaLayout() {
        long[] out = new long[FIELDS.size() + 1];
        out[0] = WhisperParams.LAYOUT.byteSize();
        for (int i = 0; i < FIELDS.size(); i++) out[i + 1] = WhisperParams.offset(FIELDS.get(i));
        return out;
    }

    @Test
    void layoutListsTheFieldsInOrder() {
        assertEquals(FIELDS, WhisperParams.LAYOUT.memberLayouts().stream().map(l -> l.name().orElseThrow()).toList());
    }

    @Test
    void layoutIsTheLp64One() {
        // three pointers, then sixteen 4-byte fields, no padding
        long[] expected = {88, 0, 8, 16, 24, 28, 32, 36, 40, 44, 48, 52, 56, 60, 64, 68, 72, 76, 80, 84};
        assertArrayEquals(expected, javaLayout());
    }

    @Test
    void layoutMatchesTheNativeStruct() {
        String allowCpu = System.setProperty("fornax.allowCpu", "true");  // no model runs; CI runners have no GPU
        long[] nativeLayout;
        try { nativeLayout = WhisperModel.nativeParamsLayout(); }
        catch (Throwable t) { assumeTrue(false, "libfornax_whisper not found: " + t); return; }
        finally {
            if (allowCpu == null) System.clearProperty("fornax.allowCpu");
            else System.setProperty("fornax.allowCpu", allowCpu);
        }
        assertArrayEquals(javaLayout(), nativeLayout);
    }

    /**
     * The language check a live transcription makes before anything loads (#679), through the native library (skipped
     * without it): whisper's codes are known, others not, and "auto" isn't a code, so listen() takes it as null first.
     */
    @Test
    void knowsWhispersLanguagesWithoutAModel() {
        String allowCpu = System.setProperty("fornax.allowCpu", "true");  // no model runs; CI runners have no GPU
        try {
            try { WhisperModel.knowsLanguage("en"); }
            catch (Throwable t) { assumeTrue(false, "libfornax_whisper not found: " + t); return; }
            assertTrue(WhisperModel.knowsLanguage("en"));
            assertTrue(WhisperModel.knowsLanguage("de"));
            assertFalse(WhisperModel.knowsLanguage("xx"));
            assertFalse(WhisperModel.knowsLanguage("auto"));
            assertFalse(WhisperModel.knowsLanguage(""));
        } finally {
            if (allowCpu == null) System.clearProperty("fornax.allowCpu");
            else System.setProperty("fornax.allowCpu", allowCpu);
        }
    }

    @Test
    void defaultsAreWhisperCpps() {
        Options o = Options.DEFAULT;
        assertTrue(o.conditionOnPreviousText());
        assertFalse(o.suppressNonSpeech());
        assertEquals(0.2f, o.temperatureIncrement());
        assertEquals(2.4f, o.entropyThreshold());
        assertEquals(-1f, o.logProbThreshold());
        assertEquals(0.6f, o.noSpeechThreshold());
        assertNull(o.vad());
        assertEquals(5, o.beamSize());
        try (Arena a = Arena.ofConfined()) {
            MemorySegment p = WhisperParams.of(a, o);
            assertEquals(MemorySegment.NULL, p.get(ADDRESS, WhisperParams.offset("language")));
            assertEquals(MemorySegment.NULL, p.get(ADDRESS, WhisperParams.offset("vad_model_path")));
            assertEquals(-1, p.get(JAVA_INT, WhisperParams.offset("max_text_ctx")));  // whisper.cpp's default
            assertEquals(-1f, p.get(JAVA_FLOAT, WhisperParams.offset("temperature")));
        }
    }

    @Test
    void everyOptionLandsInItsField() {
        Vad vad = Vad.of("/models/vad.bin").withThreshold(0.4f).withMinSpeechMs(200).withMinSilenceMs(300)
                .withMaxSpeechSeconds(20f).withSpeechPadMs(50).withOverlapSeconds(0.2f);
        Options o = Options.DEFAULT.withLanguage("de").withTranslate(true).withInitialPrompt("Fornax").withThreads(6)
                .withBeamSize(1).withTemperature(0.1f).withTemperatureIncrement(0.3f).withEntropyThreshold(2.8f)
                .withLogProbThreshold(-0.8f).withNoSpeechThreshold(0.5f).withConditionOnPreviousText(false)
                .withSuppressNonSpeech(true).withVad(vad);
        try (Arena a = Arena.ofConfined()) {
            MemorySegment p = WhisperParams.of(a, o);
            assertEquals("de", string(p, "language"));
            assertEquals("Fornax", string(p, "initial_prompt"));
            assertEquals("/models/vad.bin", string(p, "vad_model_path"));
            assertEquals(1, i(p, "translate"));
            assertEquals(6, i(p, "n_threads"));
            assertEquals(1, i(p, "beam_size"));
            assertEquals(0.1f, f(p, "temperature"));
            assertEquals(0.3f, f(p, "temperature_inc"));
            assertEquals(2.8f, f(p, "entropy_thold"));
            assertEquals(-0.8f, f(p, "logprob_thold"));
            assertEquals(0.5f, f(p, "no_speech_thold"));
            assertEquals(0, i(p, "max_text_ctx"));
            assertEquals(1, i(p, "suppress_nst"));
            assertEquals(0.4f, f(p, "vad_threshold"));
            assertEquals(200, i(p, "vad_min_speech_ms"));
            assertEquals(300, i(p, "vad_min_silence_ms"));
            assertEquals(20f, f(p, "vad_max_speech_s"));
            assertEquals(50, i(p, "vad_speech_pad_ms"));
            assertEquals(0.2f, f(p, "vad_samples_overlap"));
        }
    }

    @Test
    void eachWitherChangesOnlyItsOwnOption() {
        Options o = Options.DEFAULT.withEntropyThreshold(2.8f);
        assertEquals(Options.DEFAULT, o.withEntropyThreshold(2.4f));
        assertEquals(new Options(null, false, null, 0, 5, -1, false, false, 0.2f, 2.4f, -1f, 0.6f, null),
                Options.DEFAULT.withConditionOnPreviousText(false));
        assertEquals(Options.DEFAULT, new Options(null, false, null, 0, 5, -1));
    }

    @Test
    void vadDefaultsAreWhisperCpps() {
        Vad v = Vad.of("vad.bin");
        assertEquals(new Vad("vad.bin", 0.5f, 250, 100, Float.MAX_VALUE, 30, 0.1f), v);
        assertThrows(IllegalArgumentException.class, () -> Vad.of((String) null));
        assertThrows(IllegalArgumentException.class, () -> Vad.of(""));
    }

    @Test
    void vadWeightsByName() {
        assertEquals(VadWeights.SILERO_V6_2_0, VadWeights.named("silero-v6.2.0"));
        assertEquals(VadWeights.SILERO_V5_1_2, VadWeights.named("silero_v5_1_2"));
        assertEquals("ggml-org/whisper-vad", VadWeights.SILERO_V6_2_0.repo);
        assertEquals("ggml-silero-v6.2.0.bin", VadWeights.SILERO_V6_2_0.file);
    }

    /** The catalogue's silero-vad is v6.2.0's file, pinned, so fornax pull silero-vad fetches what VadWeights loads. */
    @Test
    void theCataloguesVadIsSileroV620() {
        var set = ModelCatalog.require("silero-vad");
        assertEquals(ModelSet.Kind.VAD, set.kind());
        var source = set.part("model").orElseThrow().primary();
        assertEquals(List.of(VadWeights.REPO, VadWeights.SILERO_V6_2_0.file), List.of(source.repo(), source.file()));
        assertTrue(source.pinned());
        assertFalse(ModelCatalog.hasServerEndpoint(ModelSet.Kind.VAD));
        assertEquals("a voice activity detector", ModelSet.Kind.VAD.aNoun());
    }

    @Test
    void withoutSpeechTheLanguageIsTheOneAskedFor() {
        // whisper.cpp returns before setting its language when VAD finds no speech, leaving the previous call's
        assertEquals("de", WhisperParams.languageWithoutSpeech("de", true));
        assertNull(WhisperParams.languageWithoutSpeech(null, true));
        assertNull(WhisperParams.languageWithoutSpeech("auto", true));
        assertNull(WhisperParams.languageWithoutSpeech("", true));
        assertEquals("en", WhisperParams.languageWithoutSpeech("de", false));  // an English-only model
        // the language asked for, as whisper.cpp takes it: null, "" and "auto" detect it (a live transcription's too)
        assertNull(WhisperParams.requested("auto"));
        assertNull(WhisperParams.requested(""));
        assertNull(WhisperParams.requested(null));
        assertEquals("de", WhisperParams.requested("de"));
    }

    static String string(MemorySegment p, String field) {
        return p.get(ADDRESS, WhisperParams.offset(field)).reinterpret(Long.MAX_VALUE).getString(0);
    }
    static int i(MemorySegment p, String field) { return p.get(JAVA_INT, WhisperParams.offset(field)); }
    static float f(MemorySegment p, String field) { return p.get(JAVA_FLOAT, WhisperParams.offset(field)); }
}
