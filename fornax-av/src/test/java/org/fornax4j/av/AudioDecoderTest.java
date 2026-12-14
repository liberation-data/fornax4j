package org.fornax4j.av;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import org.fornax4j.Audio;
import org.fornax4j.Worker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Decoding each format the build reads, in a real worker, from fixtures of a 440 Hz sine (make-fixtures.sh): what
 * comes out, the formats refused, the limits, streams against one-shot decodes, resampling and channel mixing, probing.
 */
class AudioDecoderTest {
    static AudioDecoder decoder;

    @BeforeAll static void open() {
        Natives.assumeBundled();
        decoder = Confined.decoder(Worker.Options.DEFAULT);
    }

    @AfterAll static void close() {
        if (decoder != null) decoder.close();
    }

    /** The frequency of a sine, from its zero crossings. */
    static double frequency(float[] x, int rate) {
        int crossings = 0;
        for (int i = 1; i < x.length; i++) if ((x[i - 1] < 0) != (x[i] < 0)) crossings++;
        return crossings / 2.0 / (x.length / (double) rate);
    }

    static float peak(float[] x) {
        float p = 0;
        for (float f : x) p = Math.max(p, Math.abs(f));
        return p;
    }

    /** The middle of a decode: codecs' priming and padding at the ends aren't the sine. */
    static float[] middle(float[] x) { return Arrays.copyOfRange(x, x.length / 4, 3 * x.length / 4); }

    @ParameterizedTest
    @CsvSource({
        "tone.mp3, 44100, 1.0",
        "tone.opus, 48000, 1.0",
        "tone.ogg, 22050, 1.0",
        "tone.flac, 8000, 0.5",
        "tone.webm, 48000, 1.0",
        "tone-s16.wav, 8000, 0.25",
        "tone-mulaw.wav, 8000, 0.5",
    })
    void decodesEachFormatTheBuildReads(String file, int rate, double seconds) {
        Audio a = decoder.decode(Natives.fixture(file), Decode.DEFAULT);
        assertEquals(rate, a.sampleRate(), file);
        assertEquals(seconds, a.seconds(), 0.06, file);
        assertArrayEquals(a.left(), a.right(), file + ": mono, on both sides");
        assertEquals(440, frequency(middle(a.left()), rate), 8, file);
        assertEquals(0.125, peak(a.left()), 0.04, file + ": the sine at lavfi's level, 1/8");
    }

    @Test void refusesAacNamingWhatTheBuildReads() {
        AvException e = assertThrows(AvException.class, () -> decoder.decode(Natives.fixture("tone.m4a"), Decode.DEFAULT));
        assertEquals(AvException.Reason.UNSUPPORTED_FORMAT, e.reason());
        assertTrue(e.getMessage().contains("this build reads the containers ogg, matroska, mp3, flac, wav"), e.getMessage());
        assertTrue(e.getMessage().contains("opus, vorbis, flac, mp3"), e.getMessage());
    }

    @Test void theAllowlistNarrowsTheBuilds() {
        byte[] mp3 = Natives.fixture("tone.mp3");
        AvException e = assertThrows(AvException.class, () -> decoder.decode(mp3, Decode.DEFAULT.withContainers("ogg", "matroska")));
        assertEquals(AvException.Reason.UNSUPPORTED_FORMAT, e.reason());
        assertTrue(e.getMessage().startsWith("its container is mp3, which isn't one of those allowed"), e.getMessage());
        // Ogg allowed, but not Vorbis: the codec is refused
        e = assertThrows(AvException.class, () -> decoder.decode(Natives.fixture("tone.ogg"), Decode.DEFAULT.withCodecs("opus")));
        assertEquals(AvException.Reason.UNSUPPORTED_FORMAT, e.reason());
        assertTrue(e.getMessage().startsWith("its codec is vorbis, which isn't one of those allowed"), e.getMessage());
        assertEquals(48000, decoder.decode(Natives.fixture("tone.webm"), Decode.DEFAULT.withContainers("matroska").withCodecs("opus")).sampleRate());
        // and nothing beyond the build's own
        assertThrows(IllegalArgumentException.class, () -> Decode.DEFAULT.withCodecs("aac"));
    }

    @Test void refusesWhatIsntAudioItReads() {
        byte[] noise = new byte[4096];
        new java.util.Random(1).nextBytes(noise);
        assertEquals(AvException.Reason.UNSUPPORTED_FORMAT, assertThrows(AvException.class, () -> decoder.decode(noise, Decode.DEFAULT)).reason());
        assertEquals(AvException.Reason.CORRUPT, assertThrows(AvException.class, () -> decoder.decode(new byte[0], Decode.DEFAULT)).reason());
    }

    @ParameterizedTest
    @ValueSource(strings = {"tone.flac", "tone.opus", "tone.webm", "tone.ogg", "tone-s16.wav"})
    void aFileCutAfterItsHeadersIsCorrupt(String file) {
        byte[] whole = Natives.fixture(file);
        // its headers, and none of its audio: a demuxer that reads it, and nothing to decode
        int cut = switch (file) { case "tone-s16.wav" -> 44; case "tone.flac" -> 42; default -> Math.min(whole.length / 8, 200); };
        AvException e = assertThrows(AvException.class, () -> decoder.decode(Arrays.copyOf(whole, cut), Decode.DEFAULT));
        assertEquals(AvException.Reason.CORRUPT, e.reason(), file + ": " + e.getMessage());
    }

    /**
     * Garbage over the middle third, where the format can tell: Vorbis and MP3 refuse it (the decoders are strict,
     * AV_EF_EXPLODE). FLAC's parser drops frames whose checksum fails and finds the next, and Opus has no checksum: those
     * decode the garbage as sound, as any decoder of them would.
     */
    @ParameterizedTest
    @ValueSource(strings = {"tone.ogg", "tone.mp3"})
    void garbageInTheMiddleIsCorrupt(String file) {
        byte[] b = Natives.fixture(file);
        for (int i = b.length / 3; i < 2 * b.length / 3; i++) b[i] = (byte) (i * 31);
        AvException e = assertThrows(AvException.class, () -> decoder.decode(b, Decode.DEFAULT));
        assertEquals(AvException.Reason.CORRUPT, e.reason(), e.getMessage());
    }

    @Test void limits() {
        byte[] mp3 = Natives.fixture("tone.mp3");
        assertEquals(AvException.Reason.TOO_LONG, assertThrows(AvException.class,
                () -> decoder.decode(mp3, Decode.DEFAULT.withMaxDuration(Duration.ofMillis(300)))).reason());
        // a WAV whose header says nothing of its length: decoding finds it too long
        assertEquals(AvException.Reason.TOO_LONG, assertThrows(AvException.class,
                () -> decoder.decode(Natives.fixture("tone.opus"), Decode.DEFAULT.withMaxDuration(Duration.ofMillis(300)))).reason());
        assertEquals(AvException.Reason.TOO_LARGE, assertThrows(AvException.class,
                () -> decoder.decode(mp3, Decode.DEFAULT.withMaxInputBytes(1000))).reason());
        assertEquals(AvException.Reason.TOO_LARGE, assertThrows(AvException.class,
                () -> decoder.decode(mp3, Decode.DEFAULT.withMaxDecodedBytes(10_000))).reason());
        AvException timedOut = assertThrows(AvException.class, () -> decoder.decode(mp3, Decode.DEFAULT.withTimeLimit(Duration.ofNanos(1))));
        assertEquals(AvException.Reason.TIMED_OUT, timedOut.reason(), timedOut.getMessage());
        // and the worker decodes on as before
        assertEquals(44100, decoder.decode(mp3, Decode.DEFAULT).sampleRate());
    }

    /** An input of more than the AVIO buffer's 64 KiB, at its byte limit exactly, decodes; a byte under, it is TOO_LARGE. */
    @Test void anInputAtItsByteLimitDecodes() {
        byte[] wav = wav(48000, 48000 * 2);   // 2 s, 192 KB
        Audio a = decoder.decode(wav, Decode.DEFAULT.withMaxInputBytes(wav.length));
        assertEquals(2.0, a.seconds(), 0.01);
        assertEquals(AvException.Reason.TOO_LARGE, assertThrows(AvException.class,
                () -> decoder.decode(wav, Decode.DEFAULT.withMaxInputBytes(wav.length - 1))).reason());
    }

    /**
     * A container that claims thousands of years (a FLAC STREAMINFO of 2^36 samples at 1 Hz) is too long by its word,
     * not lost to overflow on the way to nanoseconds.
     */
    @Test void aContainerClaimingAgesIsTooLong() {
        byte[] flac = Natives.fixture("tone.flac");
        ByteBuffer info = ByteBuffer.wrap(flac);   // at 18, STREAMINFO's sample rate (20 bits), channels, bits, total samples (36)
        long bits = info.getLong(18);
        info.putLong(18, (1L << 44) | (bits & (0xFFL << 36)) | ((1L << 36) - 1));
        AvException e = assertThrows(AvException.class, () -> decoder.probe(flac));
        assertEquals(AvException.Reason.TOO_LONG, e.reason(), e.getMessage());
    }

    /** A mono 16-bit PCM WAV of {@code frames} frames of a quiet sine at {@code rate}. */
    static byte[] wav(int rate, int frames) {
        ByteBuffer b = ByteBuffer.allocate(44 + 2 * frames).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(36 + 2 * frames).put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .putInt(16).putShort((short) 1).putShort((short) 1).putInt(rate).putInt(2 * rate).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(2 * frames);
        for (int i = 0; i < frames; i++) b.putShort((short) (4000 * Math.sin(2 * Math.PI * 440 * i / rate)));
        return b.array();
    }

    @ParameterizedTest
    @ValueSource(strings = {"tone.webm", "tone.opus", "tone.ogg", "tone.flac", "tone-s16.wav", "tone-mulaw.wav", "tone.mp3"})
    void aStreamInOddChunksDecodesAsOneShotDoes(String file) {
        byte[] input = Natives.fixture(file);
        Decode d = Decode.DEFAULT.withSampleRate(16000);
        Audio whole = decoder.decode(input, d);
        float[] streamed = new float[0];
        int[] sizes = {1, 7, 333, 4096, 13, 1000};
        try (PushDecoder s = decoder.stream(d)) {
            int at = 0;
            for (int i = 0; at < input.length; i++) {
                int n = Math.min(sizes[i % sizes.length], input.length - at);
                s.feed(ByteBuffer.wrap(input, at, n));
                at += n;
                if (i % 5 == 0) streamed = concat(streamed, s.pull().left());
            }
            Audio rest = s.finish();
            streamed = concat(streamed, rest.left());
            assertEquals(16000, rest.sampleRate());
            assertTrue(s.info().isPresent(), "the stream's headers were read");
        }
        if (file.equals("tone.mp3")) {
            // a stream can't seek to MP3's end for its gapless trim: the same samples, give or take its padding
            assertEquals(whole.left().length, streamed.length, 1200, file);
            assertEquals(440, frequency(middle(streamed), 16000), 8);
        } else {
            assertArrayEquals(whole.left(), streamed, file);
        }
    }

    private static float[] concat(float[] a, float[] b) {
        float[] c = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, c, a.length, b.length);
        return c;
    }

    @Test void aStereoStreamStaysStereoFromPullToPull() {
        byte[] wav = Natives.fixture("left-only.wav");
        float[] left = new float[0], right = new float[0];
        try (PushDecoder s = decoder.stream(Decode.DEFAULT.withChannels(Channels.STEREO))) {
            for (int at = 0; at < wav.length; at += 500) {
                s.feed(ByteBuffer.wrap(wav, at, Math.min(500, wav.length - at)));
                Audio a = s.pull();
                left = concat(left, a.left());
                right = concat(right, a.right());
            }
            Audio rest = s.finish();
            left = concat(left, rest.left());
            right = concat(right, rest.right());
        }
        Audio whole = decoder.decode(wav, Decode.DEFAULT.withChannels(Channels.STEREO));
        assertArrayEquals(whole.left(), left);
        assertArrayEquals(whole.right(), right);
        assertEquals(0, peak(right), 1e-6);
    }

    @Test void aStreamRefusesWhatOneShotRefuses() {
        try (PushDecoder s = decoder.stream(Decode.DEFAULT)) {
            s.feed(ByteBuffer.wrap(Natives.fixture("tone.m4a")));
            AvException e = assertThrows(AvException.class, s::finish);
            assertEquals(AvException.Reason.UNSUPPORTED_FORMAT, e.reason());
        }
        try (PushDecoder s = decoder.stream(Decode.DEFAULT.withMaxInputBytes(100))) {
            assertEquals(AvException.Reason.TOO_LARGE, assertThrows(AvException.class, () -> s.feed(ByteBuffer.wrap(Natives.fixture("tone.webm")))).reason());
            assertEquals(AvException.Reason.TOO_LARGE, assertThrows(AvException.class, s::pull).reason(), "and stays failed");
        }
    }

    @Test void aStreamThatFailedIsForgottenInTheWorker() {
        int before = decoder.streamsInWorker();
        try (PushDecoder s = decoder.stream(Decode.DEFAULT.withMaxDecodedBytes(1000))) {
            s.feed(ByteBuffer.wrap(Natives.fixture("tone.webm")));
            long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            AvException e = null;
            while (e == null && System.nanoTime() < until) {   // its decoding fails on its own thread: a pull says so
                try { s.pull(); Thread.onSpinWait(); } catch (AvException failed) { e = failed; }
            }
            assertEquals(AvException.Reason.TOO_LARGE, e == null ? null : e.reason());
        }
        // the stream told its caller and was done: nothing of it (its input, its PCM) stays in the worker's small heap
        assertEquals(before, decoder.streamsInWorker());
    }

    @Test void resamples() {
        Audio a = decoder.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT.withSampleRate(16000));
        assertEquals(16000, a.sampleRate());
        assertEquals(4000, a.left().length, 40);
        assertEquals(440, frequency(middle(a.left()), 16000), 8);
        Audio down = decoder.decode(Natives.fixture("tone.opus"), Decode.DEFAULT.withSampleRate(8000));
        assertEquals(8000, down.sampleRate());
        assertEquals(440, frequency(middle(down.left()), 8000), 8);
    }

    @Test void mixesChannels() {
        byte[] stereo = Natives.fixture("left-only.wav");
        Audio original = decoder.decode(stereo, Decode.DEFAULT);
        float left = peak(original.left());
        assertEquals(0.125, left, 0.01, "the left side has the sine");
        assertEquals(0, peak(original.right()), 1e-6, "the right is silent");
        assertEquals(original.left().length, decoder.decode(stereo, Decode.DEFAULT.withChannels(Channels.STEREO)).left().length);
        Audio mono = decoder.decode(stereo, Decode.DEFAULT.withChannels(Channels.MONO));
        assertArrayEquals(mono.left(), mono.right());
        assertEquals(left / 2, peak(mono.left()), 0.01, "two sides averaged, as Audio.mono() does");
        // mono to stereo: the same samples on both sides, at full level
        Audio up = decoder.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT.withChannels(Channels.STEREO));
        Audio asIs = decoder.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT);
        assertArrayEquals(asIs.left(), up.left());
        assertArrayEquals(up.left(), up.right());
    }

    @ParameterizedTest
    @CsvSource({
        "tone.mp3, mp3, mp3, 44100, 1000",
        "tone.opus, ogg, opus, 48000, 1006",
        "tone.ogg, ogg, vorbis, 22050, 1000",
        "tone.flac, flac, flac, 8000, 500",
        "tone.webm, matroska, opus, 48000, 1008",
        "tone-s16.wav, wav, pcm_s16le, 8000, 250",
        "tone-mulaw.wav, wav, pcm_mulaw, 8000, 500",
    })
    void probesWithoutDecoding(String file, String container, String codec, int rate, long millis) {
        AudioInfo i = decoder.probe(Natives.fixture(file));
        assertEquals(container, i.container());
        assertEquals(codec, i.codec());
        assertEquals(1, i.channels());
        assertEquals(rate, i.sampleRate());
        assertEquals(millis, i.duration().orElseThrow().toMillis(), 30, file);
        assertEquals(AvException.Reason.UNSUPPORTED_FORMAT, assertThrows(AvException.class, () -> decoder.probe(Natives.fixture("tone.m4a"))).reason());
    }

    @Test void decodesFilesAndStreamsAsBytes(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("tone.flac");
        Files.write(f, Natives.fixture("tone.flac"));
        Audio fromFile = decoder.decode(f, Decode.DEFAULT);
        assertArrayEquals(decoder.decode(Natives.fixture("tone.flac"), Decode.DEFAULT).left(), fromFile.left());
        assertArrayEquals(fromFile.left(), decoder.decode(new ByteArrayInputStream(Natives.fixture("tone.flac")), Decode.DEFAULT).left());
        assertEquals("flac", decoder.probe(f).container());
        assertEquals(AvException.Reason.TOO_LARGE, assertThrows(AvException.class, () -> decoder.decode(f, Decode.DEFAULT.withMaxInputBytes(10))).reason());
        assertEquals(AvException.Reason.TOO_LARGE, assertThrows(AvException.class,
                () -> decoder.decode(new ByteArrayInputStream(Natives.fixture("tone.flac")), Decode.DEFAULT.withMaxInputBytes(10))).reason());
    }

    @Test void oneWarmWorkerForEveryCall() {
        decoder.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT);
        long pid = decoder.worker().pid();
        decoder.decode(Natives.fixture("tone.mp3"), Decode.DEFAULT);
        decoder.probe(Natives.fixture("tone.webm"));
        assertEquals(pid, decoder.worker().pid());
        assertFalse(pid == ProcessHandle.current().pid(), "never this process");
    }
}
