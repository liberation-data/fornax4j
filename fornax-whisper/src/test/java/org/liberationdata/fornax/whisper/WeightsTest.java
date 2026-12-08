package org.liberationdata.fornax.whisper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.whisper.WhisperModel.Alignment;
import org.liberationdata.fornax.whisper.WhisperModel.Weights;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Which alignment a model loaded by reference gets: no native library needed. */
class WeightsTest {
    @TempDir Path dir;

    @Test void anAliasOrReferenceToAWeightsFileGetsItsAlignment() {
        assertEquals(Alignment.LARGE_V3_TURBO, Weights.alignmentOf("whisper-large-v3-turbo"));
        assertEquals(Alignment.BASE_EN, Weights.alignmentOf("whisper-base.en"));
        assertEquals(Alignment.BASE_EN, Weights.alignmentOf("ggerganov/whisper.cpp:ggml-base.en.bin"));
        assertEquals(Alignment.LARGE_V3_TURBO, Weights.alignmentOf("ggerganov/whisper.cpp@main:ggml-large-v3-turbo-q8_0.bin"));
        assertEquals(Alignment.BASE_EN, Weights.alignmentOf(" ggerganov/whisper.cpp:ggml-base.en.bin "));   // loads, stripped, as the hub reads it
    }

    @Test void anythingElseGetsNone() throws Exception {
        assertEquals(Alignment.NONE, Weights.alignmentOf("ggerganov/whisper.cpp:ggml-tiny.bin"));   // not an entry
        assertEquals(Alignment.NONE, Weights.alignmentOf("someone/whisper-copy:ggml-base.en.bin"));   // another repo
        Path file = Files.writeString(dir.resolve("ggml-base.en.bin"), "x");
        assertEquals(Alignment.NONE, Weights.alignmentOf(file.toString()));   // a path keeps "without DTW"
    }

    /** The catalogue's weights are fetched by its name; the others with hf. */
    @Test void theDownloadCommandNamesTheCataloguesNameWhereThereIsOne() {
        assertEquals("fornax pull whisper-base.en", Weights.BASE_EN.downloadCommand());
        assertEquals("fornax pull whisper-large-v3-turbo", Weights.LARGE_V3_TURBO.downloadCommand());
        assertEquals("hf download ggerganov/whisper.cpp ggml-large-v3-turbo-q8_0.bin", Weights.LARGE_V3_TURBO_Q8_0.downloadCommand());
        assertEquals("fornax pull silero-vad", WhisperModel.VadWeights.SILERO_V6_2_0.downloadCommand());
        assertEquals("hf download ggml-org/whisper-vad ggml-silero-v5.1.2.bin", WhisperModel.VadWeights.SILERO_V5_1_2.downloadCommand());
    }

    /** A file found for the server or Fornax.open() is told by its name: the cache keeps whisper.cpp's file names. */
    @Test void aFileIsToldByItsName() {
        assertEquals(Alignment.BASE_EN, Alignment.ofFile(dir.resolve("snapshots/abc/ggml-base.en.bin")));
        assertEquals(Alignment.LARGE_V3_TURBO, Alignment.ofFile(Path.of("ggml-large-v3-turbo-q5_0.bin")));
        assertEquals(Alignment.NONE, Alignment.ofFile(dir.resolve("my-whisper.bin")));
    }
}
