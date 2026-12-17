package org.fornax4j.api.internal;

import org.junit.jupiter.api.Test;
import org.fornax4j.api.Speech;
import org.fornax4j.api.Track;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class WavTest {

    @Test
    void writesAMono16BitWav() {
        byte[] wav = Wav.write(22050, new float[] {0, 1, -1, 2});
        var b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(44 + 8, wav.length);
        assertEquals(1, b.getShort(22));
        assertEquals(22050, b.getInt(24));
        assertEquals(16, b.getShort(34));
        assertEquals(32767, b.getShort(46));
        assertEquals(-32767, b.getShort(48));
        assertEquals(32767, b.getShort(50));   // clipped
        assertEquals(0, Wav.pcm16(Float.NaN), "a NaN sample is silence, not full scale");
    }

    @Test
    void writesChannelsInterleaved() {
        byte[] wav = Wav.write(8000, new float[] {0.5f, 0}, new float[] {-0.5f, 1});
        var b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(2, b.getShort(22));
        assertEquals(8000 * 4, b.getInt(28));
        assertEquals(4, b.getShort(32));
        assertEquals(Wav.pcm16(0.5f), b.getShort(44));
        assertEquals(Wav.pcm16(-0.5f), b.getShort(46));
        assertEquals(32767, b.getShort(50));
        assertThrows(IllegalArgumentException.class, () -> Wav.write(8000, new float[1], new float[2]));
    }

    /** What a server sends, read back: stereo, the same on both sides, is each side's samples; others are the mean. */
    @Test
    void readsSpeechMixedToOneChannel() {
        float[] side = {0, 0.25f, -1, 1};
        Speech s = Wav.speech(Wav.write(24000, side, side));
        assertEquals(24000, s.sampleRate());
        float[] want = new float[side.length];
        for (int i = 0; i < want.length; i++) want[i] = Wav.sample16(Wav.pcm16(side[i]));
        assertArrayEquals(want, s.samples());
        assertArrayEquals(new float[] {0.5f * (Wav.sample16(Wav.pcm16(1)) + Wav.sample16(Wav.pcm16(0)))},
                Wav.speech(Wav.write(16000, new float[] {1}, new float[] {0})).samples());
        assertArrayEquals(want, Wav.speech(Wav.write(24000, side)).samples(), "mono as it is");
    }

    /** As Speech.wav() says: read by 32768 and written by 32767, a sample past half scale moves a step nearer zero. */
    @Test
    void speechWrittenBackMovesPastHalfScaleByAStep() {
        Speech s = new Speech(new float[] {Wav.sample16((short) 16384), Wav.sample16((short) 32767)}, 24000);
        var b = ByteBuffer.wrap(s.wav()).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(16384, b.getShort(44));
        assertEquals(32766, b.getShort(46));
    }

    /**
     * A server's speech WAV, read as Speech and written back by stereo16, is the same bytes: every 16-bit value a
     * sample can be written as, the clipped and the NaN ones included. So the server, which now speaks through a
     * Speaker, sends what it sent when it wrote the engine's audio itself.
     */
    @Test
    void stereo16WritesBackTheBytesSpeechWasReadFrom() {
        float[] side = new float[2 * 32767 + 1 + 5];
        for (int i = 0; i <= 2 * 32767; i++) side[i] = (i - 32767) / 32767f;
        float[] odd = {2, -2, Float.NaN, 1e-9f, -0.99999f};
        System.arraycopy(odd, 0, side, 2 * 32767 + 1, odd.length);
        byte[] sent = Wav.write(24000, side, side);
        assertArrayEquals(sent, Wav.stereo16(Wav.speech(sent)));
        assertArrayEquals(Wav.write(16000, new float[] {0.5f}, new float[] {0.5f}),
                Wav.stereo16(Wav.speech(Wav.write(16000, new float[] {0.5f}))), "mono speech is written on both sides");
    }

    @Test
    void exact16IsTheInverseOfTheRead() {
        for (int v = Short.MIN_VALUE; v <= Short.MAX_VALUE; v++) assertEquals((short) v, Wav.exact16(Wav.sample16((short) v)));
        assertEquals(Short.MAX_VALUE, Wav.exact16(1f), "1 is past the last 16-bit step: clipped");
        assertEquals(Short.MIN_VALUE, Wav.exact16(-2f));
        assertEquals(0, Wav.exact16(Float.NaN));
        byte[] wav = Wav.stereo16(new Speech(new float[] {Wav.sample16((short) 32767)}, 8000));
        var b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(2, b.getShort(22));
        assertEquals(8000 * 4, b.getInt(28));
        assertEquals(32767, b.getShort(44));
        assertEquals(32767, b.getShort(46));
    }

    @Test
    void readsPastChunksItDoesntKnow() {
        byte[] plain = Wav.write(16000, new float[] {0.5f});
        // a LIST chunk of odd size (padded to even) between fmt and data, as some writers put one
        ByteBuffer b = ByteBuffer.allocate(plain.length + 8 + 4).order(ByteOrder.LITTLE_ENDIAN);
        b.put(plain, 0, 36).put("LIST".getBytes()).putInt(3).put(new byte[] {1, 2, 3, 0}).put(plain, 36, plain.length - 36);
        assertArrayEquals(Wav.speech(plain).samples(), Wav.speech(b.array()).samples());
    }

    @Test
    void refusesWhatIsntA16BitWav() {
        assertEquals("not a WAV file", assertThrows(IllegalArgumentException.class, () -> Wav.speech(new byte[10])).getMessage());
        byte[] wav = Wav.write(16000, new float[] {0});
        byte[] eight = Arrays.copyOf(wav, wav.length);
        ByteBuffer.wrap(eight).order(ByteOrder.LITTLE_ENDIAN).putShort(34, (short) 8);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Wav.speech(eight)).getMessage().startsWith("not a 16-bit PCM WAV"));
        byte[] noData = Arrays.copyOf(wav, 36);
        assertEquals("a WAV file with no data", assertThrows(IllegalArgumentException.class, () -> Wav.speech(noData)).getMessage());
        byte[] cut = Arrays.copyOf(wav, wav.length - 1);   // a data chunk cut short: the whole samples there are
        assertEquals(0, Wav.speech(cut).samples().length);
    }

    /** A stereo WAV is its two sides, a mono one's samples on both, each on the 16-bit grid; more channels are refused. */
    @Test
    void readsATrackOfOneOrTwoChannels() {
        Track t = Wav.track(Wav.write(48000, new float[] {0.5f, 0.9f}, new float[] {-0.25f, 1}));
        assertEquals(48000, t.sampleRate());
        assertArrayEquals(new float[] {Wav.sample16(Wav.pcm16(0.5f)), Wav.sample16(Wav.pcm16(0.9f))}, t.left());
        assertArrayEquals(new float[] {Wav.sample16(Wav.pcm16(-0.25f)), Wav.sample16(Wav.pcm16(1))}, t.right());
        Track mono = Wav.track(Wav.write(16000, new float[] {0.5f}));
        assertArrayEquals(mono.left(), mono.right());
        assertNotSame(mono.left(), mono.right());
        assertEquals("a WAV of 3 channels, not mono or stereo",
                assertThrows(IllegalArgumentException.class, () -> Wav.track(Wav.write(8000, new float[1], new float[1], new float[1])))
                        .getMessage());
        assertEquals("not a WAV file", assertThrows(IllegalArgumentException.class, () -> Track.of(new byte[10])).getMessage());
    }

    /** In-process audio goes through the WAV a server writes and its client reads: the same samples either way. */
    @Test
    void anInProcessTrackIsTheSamplesAServersClientReads() {
        float[] l = {0.9f, -0.33f, 1.5f, Float.NaN}, r = {0.1f, 0, -2, 0.70001f};
        Track client = Wav.track(Wav.write(44100, l, r));
        Track inProcess = Wav.track(44100, l, r);
        assertArrayEquals(client.left(), inProcess.left());
        assertArrayEquals(client.right(), inProcess.right());
        assertEquals(client.sampleRate(), inProcess.sampleRate());
    }

    /**
     * A broken or hostile WAV allocates by the bytes there, never by what its header says: a data chunk that says it is
     * longer than the file is read as far as the file goes, an odd byte left over is no sample, and a data chunk before
     * its format is refused.
     */
    @Test
    void aTrackIsReadByTheBytesThereNotTheHeader() {
        byte[] wav = Wav.write(8000, new float[] {0.5f, 0.25f}, new float[] {-0.5f, -0.25f});
        ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).putInt(40, Integer.MAX_VALUE);
        assertEquals(2, Wav.track(wav).left().length, "a data length past the file's end");
        ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).putInt(40, -1);
        assertEquals(2, Wav.track(wav).left().length, "a data length of 4 GB");
        assertEquals(1, Wav.track(Arrays.copyOf(wav, wav.length - 1)).left().length, "a frame cut short isn't read");
        byte[] dataFirst = new byte[12 + 8 + 4 + 8 + 16];
        ByteBuffer b = ByteBuffer.wrap(dataFirst).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(0).put("WAVE".getBytes()).put("data".getBytes()).putInt(4).putInt(0)
                .put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 2).putInt(8000).putInt(32000)
                .putShort((short) 4).putShort((short) 16);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Wav.track(dataFirst)).getMessage()
                .startsWith("not a 16-bit PCM WAV"));
        byte[] zeroRate = Wav.write(8000, new float[1], new float[1]);
        ByteBuffer.wrap(zeroRate).order(ByteOrder.LITTLE_ENDIAN).putInt(24, 0);
        assertThrows(IllegalArgumentException.class, () -> Wav.track(zeroRate));
    }

    /** What a server streams of speech: one side of the WAV it would have sent, the same 16-bit samples, read back exactly. */
    @Test
    void speechAsRawPcmIsOneSideOfItsWav() {
        Speech speech = Wav.speech(Wav.write(24000, new float[] {0, 0.5f, -1, 1, 0.25f}));
        byte[] pcm = Wav.pcm16le(speech.samples());
        byte[] wav = Wav.stereo16(speech);
        var b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        var p = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(speech.samples().length * 2, pcm.length);
        for (int i = 0; i < speech.samples().length; i++) assertEquals(b.getShort(44 + 4 * i), p.getShort(2 * i), "sample " + i);
        assertArrayEquals(speech.samples(), Wav.pcm16le(pcm));
        assertThrows(IllegalArgumentException.class, () -> Wav.pcm16le(new byte[3]));
    }

    /** A streamed WAV's header: the whole WAV's, but for its two sizes, which say "to the end". */
    @Test
    void aStreamedWavsHeaderHasNoLength() {
        byte[] streamed = Wav.streamedHeader(16000, 2);
        byte[] whole = Wav.stereo16(new Speech(new float[0], 16000));
        assertEquals(44, streamed.length);
        var s = ByteBuffer.wrap(streamed).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(-1, s.getInt(4));
        assertEquals(-1, s.getInt(40));
        assertArrayEquals(Arrays.copyOfRange(whole, 8, 40), Arrays.copyOfRange(streamed, 8, 40));
    }

    /**
     * A WAV's data size past an int's is refused, saying so, not wrapped: 2^30 stereo frames' 2^32 bytes were 0 in an
     * int (a buffer that overflowed as the samples went in), and 2^29's 2^31 were negative (a negative capacity). Checked
     * before anything is allocated, so a header for that many frames is tested without the samples.
     */
    @Test
    void aDataSizePastAnArraysIsRefusedNotWrapped() {
        assertThrows(IllegalArgumentException.class, () -> Wav.header(48000, 2, 1 << 30));
        assertThrows(IllegalArgumentException.class, () -> Wav.header(48000, 2, 1 << 29));
        assertThrows(IllegalArgumentException.class, () -> Wav.header(48000, 1, Integer.MAX_VALUE / 2));
        assertEquals(44 + 400, Wav.header(48000, 2, 100).capacity());
    }
}
