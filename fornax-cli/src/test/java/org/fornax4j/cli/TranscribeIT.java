package org.fornax4j.cli;

import org.fornax4j.Models;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Audio;
import org.fornax4j.llama.LlamaModel.Weights;
import org.fornax4j.llama.SpeechRecognition;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code fornax transcribe --model qwen3-asr-0.6b} on the tests' speech clips (testdata/speech, seven clips
 * of synthesized speech, 2.2 minutes, decoded with ffmpeg), scored against the scripts as scripts/AsrEval.java scores
 * them: one clip, and all seven twice over (4.3 minutes), which it hears in two pieces cut at a pause. Skipped unless
 * Qwen3-ASR 0.6B is in the Hugging Face cache, with ffmpeg on the PATH and the native library built.
 */
@Models("qwen3-asr-0.6b")
class TranscribeIT {
    static final Weights W = Weights.QWEN3_ASR_0_6B;
    static Path narration;

    @BeforeAll
    static void models() {
        assumeTrue(W.downloaded(), "model not downloaded: " + W.downloadCommand());
        findNarration();
    }

    /** Sets {@link #narration}, or skips the test when this checkout hasn't the speech clips (testdata/speech). */
    static void findNarration() {
        narration = Stream.of("testdata/speech", "../testdata/speech").map(Path::of)
                .filter(d -> Files.isRegularFile(d.resolve("1.mp3"))).findFirst().orElse(null);
        assumeTrue(narration != null, "the speech clips (testdata/speech) aren't in this checkout");
    }

    final ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();

    int run(String... argv) {
        out.reset();
        err.reset();
        // the cache the skip check reads, not the command's own, which in this JVM is the tests' stand-in account's
        // (org.fornax4j.hub.TestAccountHome): empty, so the model would be downloaded into it (#1281)
        int code = Main.run(argv, org.fornax4j.hub.FornaxHub::standard, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        System.out.print(err);
        return code;
    }

    @Test
    void oneClipIsOnePiece(@TempDir Path dir) throws Exception {
        Path wav = dir.resolve("1.wav");
        clip(1).writeWav(wav.toFile());
        assertEquals(0, run("transcribe", wav.toString(), "--model", "qwen3-asr-0.6b"), err.toString());
        // the clip's 28 words, all of them right (SpeechRecognitionIT)
        assertWer(script(1), out.toString(), 0.25);
        assertFalse(err.toString().contains("pieces"), err.toString());
    }

    /** Longer than a piece: cut at a pause, each piece heard on its own, the text joined; as accurate as the clips alone. */
    @Test
    void longAudioIsHeardInPiecesCutAtPauses(@TempDir Path dir) throws Exception {
        List<Audio> clips = new ArrayList<>();
        StringBuilder said = new StringBuilder();
        for (int round = 0; round < 2; round++) {
            for (int i = 1; i <= 7; i++) {
                clips.add(clip(i));
                said.append(script(i)).append(' ');
            }
        }
        Audio all = join(clips);
        assertTrue(all.seconds() > SpeechRecognition.PIECE_SECONDS, all.seconds() + " s");
        Path wav = dir.resolve("all.wav");
        all.writeWav(wav.toFile());
        assertEquals(0, run("transcribe", wav.toString(), "--model", "qwen3-asr-0.6b"), err.toString());
        assertTrue(err.toString().contains(", in 2 pieces"), err.toString());
        // 5.1% here on the Radeon 8060S, against AsrEval's 2.9% over the clips one at a time; mostly "Fornax"
        assertWer(said.toString(), out.toString(), 0.15);
    }

    static void assertWer(String reference, String text, double max) {
        double wer = wer(reference, text);
        System.out.printf("WER %.3f: %s%n", wer, text.strip());
        assertTrue(wer <= max, "WER " + wer + ": " + text);
    }

    /** Clip i, decoded by ffmpeg (a 24 kHz mono MP3), at its own rate. */
    static Audio clip(int i) throws Exception {
        Path wav = Files.createTempFile("narration-" + i, ".wav");
        try {
            Process p;
            try {
                p = new ProcessBuilder("ffmpeg", "-v", "error", "-i", narration.resolve(i + ".mp3").toString(), "-y", wav.toString())
                        .redirectErrorStream(true).start();
            } catch (java.io.IOException e) {
                assumeTrue(false, "no ffmpeg to decode the MP3s");
                throw e;
            }
            String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, p.waitFor(), log);
            return Audio.readWav(wav.toFile());
        } finally {
            Files.deleteIfExists(wav);
        }
    }

    static Audio join(List<Audio> clips) {
        int n = clips.stream().mapToInt(a -> a.left().length).sum(), at = 0;
        float[] l = new float[n], r = new float[n];
        for (Audio a : clips) {
            assertEquals(clips.getFirst().sampleRate(), a.sampleRate());
            System.arraycopy(a.left(), 0, l, at, a.left().length);
            System.arraycopy(a.right(), 0, r, at, a.right().length);
            at += a.left().length;
        }
        return new Audio(l, r, clips.getFirst().sampleRate());
    }

    /** What clip i says: its script, without its [pause] marks. */
    static String script(int i) throws Exception {
        List<String> lines = Files.readAllLines(narration.resolve(i + ".txt"));
        return String.join(" ", lines).replaceAll("\\[pause[^]]*]", " ");
    }

    /** Word error rate, in lower case with punctuation as spaces and apostrophes dropped, as AsrEval scores it. */
    static double wer(String reference, String hypothesis) {
        List<String> r = words(reference), h = words(hypothesis);
        int[] prev = new int[h.size() + 1], cur = new int[h.size() + 1];
        for (int j = 0; j <= h.size(); j++) prev[j] = j;
        for (int i = 1; i <= r.size(); i++) {
            cur[0] = i;
            for (int j = 1; j <= h.size(); j++)
                cur[j] = Math.min(Math.min(cur[j - 1], prev[j]) + 1, prev[j - 1] + (r.get(i - 1).equals(h.get(j - 1)) ? 0 : 1));
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        return prev[h.size()] / (double) r.size();
    }

    static List<String> words(String s) {
        String n = s.toLowerCase().replaceAll("['’]", "").replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
        return n.isEmpty() ? List.of() : List.of(n.split(" "));
    }
}
