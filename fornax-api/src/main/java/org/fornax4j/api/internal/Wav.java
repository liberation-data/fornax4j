package org.fornax4j.api.internal;

import org.fornax4j.api.Speech;
import org.fornax4j.api.Track;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * 16-bit PCM WAV files, written and read the one way everywhere: the audio a client sends a Fornax4j Server to
 * transcribe or to split into stems, the speech, songs and stems a server sends back ({@code Audio.wav} in fornax-core
 * writes its WAVs here), and the speech, songs and stems an in-process {@link org.fornax4j.api.Speaker},
 * {@link org.fornax4j.api.SongMaker} or {@link org.fornax4j.api.StemSeparator} gives, which go
 * through the same WAV so that they are the same samples as a server's.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class Wav {
    private Wav() {}

    /** A sample as 16-bit PCM: clipped to full scale, then scaled by 32767, so that 1 and -1 are the same distance out. */
    public static short pcm16(float sample) { return (short) Math.round(Math.max(-1f, Math.min(1f, sample)) * 32767f); }

    /** A 16-bit PCM sample as a float, by 32768, as WAV readers take one: -32768 is -1. */
    public static float sample16(short pcm) { return pcm / 32768f; }

    /**
     * The channels, interleaved, as a WAV file's bytes: 16-bit PCM at this rate. Each channel has the same number of
     * samples.
     */
    public static byte[] write(int sampleRate, float[]... channels) {
        int n = channels[0].length, c = channels.length;
        for (float[] ch : channels)
            if (ch.length != n) throw new IllegalArgumentException("channels of " + n + " and " + ch.length + " samples");
        ByteBuffer b = header(sampleRate, c, n);
        for (int i = 0; i < n; i++) for (float[] ch : channels) b.putShort(pcm16(ch[i]));
        return b.array();
    }

    /**
     * Speech as the stereo WAV a Fornax4j Server sends from {@code /v1/audio/speech}, both sides the same, each sample
     * the 16-bit one it was read from ({@link #exact16}): so a server that speaks through an in-process
     * {@link org.fornax4j.api.Speaker} sends the bytes it sent when it wrote the engine's audio itself
     * ({@code Audio.wav()}). Written by {@link #write} instead, by 32767, each sample past half scale would come out a
     * step nearer zero.
     */
    public static byte[] stereo16(Speech speech) {
        float[] s = speech.samples();
        ByteBuffer b = header(speech.sampleRate(), 2, s.length);
        for (float x : s) {
            short pcm = exact16(x);
            b.putShort(pcm).putShort(pcm);
        }
        return b.array();
    }

    /**
     * Speech as raw 16-bit little-endian PCM, mono, each sample the 16-bit one it was read from ({@link #exact16}): what
     * a Fornax4j Server streams of speech ({@code stream_format}), the samples its WAV would have carried, one side's.
     */
    public static byte[] pcm16le(float[] samples) {
        ByteBuffer b = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (float x : samples) b.putShort(exact16(x));
        return b.array();
    }

    /**
     * Raw 16-bit little-endian mono PCM's samples, as {@link #speech(byte[])} reads a WAV's ({@link #sample16}).
     *
     * @throws IllegalArgumentException for an odd number of bytes, which isn't 16-bit samples
     */
    public static float[] pcm16le(byte[] pcm) {
        if (pcm.length % 2 != 0) throw new IllegalArgumentException("16-bit PCM of an odd number of bytes: " + pcm.length);
        ByteBuffer b = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        float[] out = new float[pcm.length / 2];
        for (int i = 0; i < out.length; i++) out[i] = sample16(b.getShort());
        return out;
    }

    /**
     * The 44-byte header of a 16-bit PCM WAV of {@code channels} whose length isn't known when it starts: one that is
     * streamed. Its two sizes are 0xFFFFFFFF, as streamed WAVs have them, which players and ffmpeg read as "to the end".
     */
    public static byte[] streamedHeader(int sampleRate, int channels) {
        ByteBuffer b = header(sampleRate, channels, 0);
        b.putInt(4, -1).putInt(40, -1);
        return b.array();
    }

    /**
     * The 16-bit sample a sample read from a 16-bit WAV ({@link #sample16}) was: by 32768, the inverse of the read, so
     * the round trip is exact. Clipped to the 16-bit range, for a sample that wasn't read so.
     */
    static short exact16(float sample) {
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(sample * 32768f)));
    }

    /**
     * A 16-bit PCM WAV's 44-byte header for {@code frames} frames of {@code channels}, ready for the samples. The data's
     * size is worked out in a long: in an int, 2^29 stereo frames (3.1 hours at 48 kHz) and more wrap.
     *
     * @throws IllegalArgumentException for more samples than one array of a WAV's bytes holds
     */
    static ByteBuffer header(int sampleRate, int channels, int frames) {
        long bytes = (long) frames * channels * 2;
        if (44 + bytes > Integer.MAX_VALUE - 8)
            throw new IllegalArgumentException(frames + " frames of " + channels + " channels are more than one WAV's bytes"
                    + " hold");
        int data = (int) bytes;
        ByteBuffer b = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + data).put("WAVE".getBytes(StandardCharsets.US_ASCII));
        b.put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) channels)
                .putInt(sampleRate).putInt(sampleRate * channels * 2).putShort((short) (channels * 2)).putShort((short) 16);
        b.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(data);
        return b;
    }

    /**
     * A 16-bit PCM WAV's samples as {@link Speech}, its channels mixed down to one (their mean): what a Fornax4j Server
     * sends from {@code /v1/audio/speech}, which is stereo with the same samples on both sides, so the mix is each side
     * as it is.
     *
     * @throws IllegalArgumentException for bytes that aren't a WAV, or one that isn't 16-bit PCM
     */
    public static Speech speech(byte[] wav) {
        Pcm pcm = read(wav);
        float[] mono = new float[pcm.frames()];
        for (int i = 0; i < mono.length; i++) {
            float sum = 0;
            for (int c = 0; c < pcm.channels(); c++) sum += pcm.sample(i, c);
            mono[i] = sum / pcm.channels();
        }
        return new Speech(mono, pcm.rate());
    }

    /**
     * A 16-bit PCM WAV's samples as a {@link Track}, a mono file's on both sides: a song a Fornax4j Server sends from
     * {@code /v1/audio/songs}, or a stem from {@code /v1/audio/stems}, each stereo.
     *
     * @throws IllegalArgumentException for bytes that aren't a WAV, one that isn't 16-bit PCM, or one of more than two
     *         channels
     */
    public static Track track(byte[] wav) {
        Pcm pcm = read(wav);
        if (pcm.channels() > 2)
            throw new IllegalArgumentException("a WAV of " + pcm.channels() + " channels, not mono or stereo");
        float[] left = new float[pcm.frames()], right = new float[pcm.frames()];
        for (int i = 0; i < left.length; i++) {
            left[i] = pcm.sample(i, 0);
            right[i] = pcm.sample(i, pcm.channels() - 1);
        }
        return new Track(left, right, pcm.rate());
    }

    /**
     * Stereo audio as fornax-api hands it back, in-process as from a Fornax4j Server: each sample on the 16-bit grid of
     * the WAV a server writes ({@link #write}) and its client reads ({@link #track(byte[])}), so the two sides give the
     * same samples.
     */
    public static Track track(int sampleRate, float[] left, float[] right) { return track(write(sampleRate, left, right)); }

    /** A 16-bit PCM WAV's data chunk, read in place: {@code frames} frames of {@code channels} at {@code rate}. */
    private record Pcm(ByteBuffer b, int data, int frames, int channels, int rate) {
        float sample(int frame, int channel) { return sample16(b.getShort(data + (frame * channels + channel) * 2)); }
    }

    /**
     * A 16-bit PCM WAV's format and data, its chunks walked to {@code data}: a data chunk that says it is longer than
     * the file is read as far as the file goes.
     *
     * @throws IllegalArgumentException for bytes that aren't a WAV, or one that isn't 16-bit PCM
     */
    private static Pcm read(byte[] wav) {
        ByteBuffer b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        if (wav.length < 12 || b.getInt(0) != 0x46464952 || b.getInt(8) != 0x45564157)   // "RIFF", "WAVE"
            throw new IllegalArgumentException("not a WAV file");
        int format = 0, channels = 0, rate = 0, bits = 0;
        for (long pos = 12; pos + 8 <= wav.length; ) {
            int id = b.getInt((int) pos), size = b.getInt((int) pos + 4), body = (int) pos + 8;
            if (id == 0x20746d66 && size >= 16 && body + 16 <= wav.length) {   // "fmt "
                format = b.getShort(body) & 0xffff;
                channels = b.getShort(body + 2) & 0xffff;
                rate = b.getInt(body + 4);
                bits = b.getShort(body + 14) & 0xffff;
            } else if (id == 0x61746164) {   // "data"
                if (format != 1 || bits != 16 || channels == 0 || rate <= 0)
                    throw new IllegalArgumentException("not a 16-bit PCM WAV (format " + format + ", " + bits + " bits, "
                            + channels + " channels, " + rate + " Hz)");
                int frames = (int) (Math.min(Integer.toUnsignedLong(size), wav.length - body) / (2L * channels));
                return new Pcm(b, body, frames, channels, rate);
            }
            pos = body + Integer.toUnsignedLong(size) + (size & 1);
        }
        throw new IllegalArgumentException("a WAV file with no data");
    }
}
