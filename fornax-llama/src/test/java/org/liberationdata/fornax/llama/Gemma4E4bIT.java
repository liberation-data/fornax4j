package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.llama.LlamaModel.Message;
import org.liberationdata.fornax.llama.LlamaModel.Options;
import org.liberationdata.fornax.llama.LlamaModel.Weights;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Gemma 4 E4B (#346), the catalogue's first model that hears audio in a chat: it takes images and audio, transcribes
 * the first of the tests' speech clips (testdata/speech, as {@link SpeechRecognitionIT} has Qwen3-ASR do), and answers
 * a question about it. Skipped unless the model is in the Hugging Face cache, ffmpeg is on the PATH and the native
 * library is built.
 */
class Gemma4E4bIT {
    static final Weights W = Weights.GEMMA4_E4B;
    static final Options GREEDY = Options.DEFAULT.withTemperature(0).withMaxTokens(256).withThinking(false);
    /**
     * The worst word error rate accepted, looser than Qwen3-ASR's: Gemma 4 E4B, greedy, makes 8 edits to the clip's 28
     * words (0.29). It drops "your" and "a", and hears "For those who" for "Fornax" and "errs it's key" for "earns its
     * keep".
     */
    static final double MAX_WER = 0.35;
    static LlamaModel model;

    @BeforeAll
    static void load() {
        assumeTrue(W.downloaded(), "model not downloaded: " + W.downloadCommand());
        model = new LlamaModel(W, -1, 4096);
    }

    @AfterAll
    static void close() { if (model != null) model.close(); }

    @Test
    void takesImagesAndAudio() {
        assertTrue(model.supportsVision());
        assertTrue(model.supportsAudio());
    }

    @Test
    void transcribesAnAudio(@TempDir Path dir) throws Exception {
        Audio audio = SpeechRecognitionIT.clip(dir);
        var r = model.chat(List.of(Message.user("Transcribe this audio, word for word.", audio)), GREEDY);
        double wer = SpeechRecognitionIT.wer(SpeechRecognitionIT.script(1), r.text());
        System.out.printf("WER %.3f: %s%n", wer, r.text());
        assertTrue(wer <= MAX_WER, "WER " + wer + ": " + r.text());
    }

    @Test
    void answersAQuestionAboutAnAudio(@TempDir Path dir) throws Exception {
        Audio audio = SpeechRecognitionIT.clip(dir);
        var r = model.chat(List.of(Message.user("In one short sentence: which programming platform does the speaker say "
                + "the models run in?", audio)), GREEDY);
        System.out.println(r.text());
        String a = r.text().toLowerCase(Locale.ROOT);
        assertTrue(a.contains("jvm") || a.contains("java"), r.text());
    }
}
