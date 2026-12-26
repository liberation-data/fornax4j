package org.fornax4j;

import org.fornax4j.api.ListenEvent;
import org.fornax4j.api.ListenOptions;
import org.fornax4j.whisper.SileroVad;
import org.fornax4j.whisper.WhisperModel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A live transcription left open with nobody speaking, through whisper.cpp's Silero VAD as {@code WhisperProvider}'s
 * streams have it, and a decoder that only counts: each decode is a live GPU call, which parks batch work, so audio
 * without speech must make none (#1045). In the package of {@link Listening}, which is fornax-core's own. Runs when the
 * catalogue's silero-vad is in the Hugging Face cache and the native library is built; skipped otherwise. No GPU: the
 * detector runs on the CPU, and no model is loaded.
 *
 * <p>{@code hum.wav} is 3.5 s of a synthetic steady hum (16 kHz mono, peak about -24 dBFS), made for #1045, under the
 * project's Apache-2.0 licence.
 */
@Models("silero-vad")
class IdleListeningIT {
    static final int RATE = 16_000;

    @BeforeAll
    static void needsTheDetector() {
        assumeTrue(WhisperModel.VadWeights.SILERO_V6_2_0.downloaded(),
                "silero-vad not downloaded: " + WhisperModel.VadWeights.SILERO_V6_2_0.downloadCommand());
    }

    /** What a stream did with the audio: its decodes, and its events by kind. */
    record Heard(int decodes, List<String> events) {}

    /**
     * The audio fed in 20 ms pieces, as a browser sends it, at {@code rate}: 20 s at a time, each settled with a
     * finish() before the next, so the stream never falls behind by more than its backlog.
     */
    static Heard listen(float[] audio, int rate) throws Exception {
        AtomicInteger decodes = new AtomicInteger();
        List<String> events = new CopyOnWriteArrayList<>();
        Listening.Decoder counting = new Listening.Decoder() {
            @Override public WindowDecoder.Decoded decode(float[] pcm16k, String prompt, String language) {
                decodes.incrementAndGet();
                return new WindowDecoder.Decoded(List.of(), "en");
            }

            @Override public void stop() {}
        };
        var vad = new SileroVad(WhisperModel.VadWeights.SILERO_V6_2_0.path());
        Listening s = new Listening("idle-listening", counting, vad, ListenOptions.of(rate),
                (ListenEvent e) -> events.add(e.getClass().getSimpleName()), () -> {}).start();
        try {
            int piece = rate / 50, block = 20 * rate;
            for (int at = 0; at < audio.length; at += piece) {
                s.feed(Arrays.copyOfRange(audio, at, Math.min(audio.length, at + piece)));
                if ((at + piece) % block == 0) s.finish().get(60, TimeUnit.SECONDS);
            }
            s.finish().get(60, TimeUnit.SECONDS);
        } finally { s.close(); }
        return new Heard(decodes.get(), events);
    }

    static float[] seconds(int rate, double seconds, java.util.function.IntToDoubleFunction sample) {
        float[] a = new float[(int) Math.round(seconds * rate)];
        for (int i = 0; i < a.length; i++) a[i] = (float) sample.applyAsDouble(i);
        return a;
    }

    /** Two minutes of digital silence, as a muted microphone sends, at 16 kHz and at 48 kHz: no decode. */
    @Test
    void silenceMakesNoDecode() throws Exception {
        for (int rate : new int[] {16_000, 48_000}) {
            Heard h = listen(new float[120 * rate], rate);
            assertEquals(0, h.decodes(), rate + " Hz: " + h.events());
            assertEquals(List.of(), h.events(), rate + " Hz");
        }
    }

    /**
     * A minute each of steady low noise, from far below a quiet room's (1e-5) to a loud fan's (0.03 RMS), and of a
     * one-bit dither, the near-silence of a 16-bit microphone: no decode.
     */
    @Test
    void steadyLowNoiseMakesNoDecode() throws Exception {
        for (double level : new double[] {1e-5, 1e-4, 1e-3, 3e-3, 1e-2, 3e-2}) {
            Random r = new Random(1045);
            Heard h = listen(seconds(RATE, 60, i -> level * r.nextGaussian()), RATE);
            assertEquals(0, h.decodes(), "noise at " + level + " RMS: " + h.events());
        }
        Random r = new Random(1045);
        Heard h = listen(seconds(RATE, 60, i -> (r.nextInt(3) - 1) / 32768.0), RATE);
        assertEquals(0, h.decodes(), "a one-bit dither: " + h.events());
    }

    /**
     * A steady hum, a minute and more of it: the detector may take a moment of it for a sound worth reading, as a
     * click or a cough is, so it may decode, but seldom, never as steady live work: under one decode in 20 s.
     */
    @Test
    void aSteadyHumDecodesSeldomIfAtAll() throws Exception {
        float[] clip;
        try (InputStream in = IdleListeningIT.class.getResourceAsStream("/hum.wav")) {
            byte[] wav = in.readAllBytes();
            ByteBuffer pcm = ByteBuffer.wrap(wav, 44, wav.length - 44).order(ByteOrder.LITTLE_ENDIAN);
            clip = new float[(wav.length - 44) / 2];
            for (int i = 0; i < clip.length; i++) clip[i] = pcm.getShort() / 32768f;
        }
        int times = 20;   // 70 s
        float[] hum = seconds(RATE, times * clip.length / (double) RATE, i -> clip[i % clip.length]);
        Heard h = listen(hum, RATE);
        System.out.println("IdleListeningIT: hum.wav x" + times + " (" + hum.length / RATE + " s): " + h.decodes()
                + " decodes, events " + h.events());
        assertTrue(h.decodes() <= hum.length / RATE / 20, h.decodes() + " decodes: " + h.events());
    }
}
