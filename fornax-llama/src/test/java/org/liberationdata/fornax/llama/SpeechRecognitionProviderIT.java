package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.Transcription;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Qwen3-ASR 0.6B through fornax-api's {@code Transcriber}, on fornax-llama's provider, as Fornax4j Server's
 * {@code /v1/audio/transcriptions} runs it (#553): the tests' first speech clip (testdata/speech/1.mp3) within
 * {@link SpeechRecognitionIT#MAX_WER} of its script, with no language, and the model listed loaded at its files and its
 * KV cache. Skipped unless the model is in the Hugging Face cache, ffmpeg is on the PATH and the native library is
 * built.
 */
class SpeechRecognitionProviderIT {
    @TempDir Path dir;

    @Test
    void transcribesTheClipThroughTheProvider() throws Exception {
        var w = LlamaModel.Weights.QWEN3_ASR_0_6B;
        assumeTrue(w.downloaded(), "model not downloaded: " + w.downloadCommand());
        Audio clip = SpeechRecognitionIT.clip(dir);
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            Transcription t = fornax.transcriber("qwen3-asr-0.6b").transcribe(clip.mono(), clip.sampleRate());
            double wer = SpeechRecognitionIT.wer(SpeechRecognitionIT.script(1), t.text());
            assertTrue(wer <= SpeechRecognitionIT.MAX_WER, "WER " + wer + ": " + t.text());
            assertNull(t.language(), "Qwen3-ASR doesn't say the language");
            assertTrue(t.words().isEmpty(), "nor times its words");
            assertTrue(t.timing().loaded().isPositive(), "its first call loads the model: " + t.timing());
            ModelInfo m = fornax.models().stream().filter(i -> i.id().equals("qwen3-asr-0.6b")).findFirst().orElseThrow();
            assertEquals(ModelInfo.State.LOADED, m.state());
            assertTrue(m.sizeBytes() > m.diskBytes(), "its KV cache counted besides its GGUF and mmproj: " + m);
        }
    }
}
