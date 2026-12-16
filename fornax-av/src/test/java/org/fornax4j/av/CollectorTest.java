package org.fornax4j.av;

import org.fornax4j.Audio;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a whole-input decode gathers in the caller: never a buffer past maxDecodedBytes (#937). */
class CollectorTest {
    /** A PCM frame of {@code count} floats from {@code from} on, as the worker sends them. */
    private static byte[] pcm(int from, int count) {
        ByteBuffer b = ByteBuffer.allocate(1 + count * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        b.put(AvService.PCM);
        for (int i = 0; i < count; i++) b.putFloat(from + i);
        return b.array();
    }

    @Test void theBufferNeverGrowsPastTheLimit() {
        int limit = 100_000;   // floats: past the first buffer's 65,536, short of its doubling
        var c = new AudioDecoder.Collector(Decode.DEFAULT.withMaxDecodedBytes((long) limit * Float.BYTES));
        int n = 0;
        for (int chunk = 7_000; n + chunk <= limit; n += chunk) {
            c.accept(pcm(n, chunk));
            assertTrue(c.capacity() <= limit, "capacity " + c.capacity() + " past the limit of " + limit + " floats");
        }
        c.accept(pcm(n, limit - n));   // up to the limit exactly
        assertEquals(limit, c.capacity());
        Audio a = c.audio();
        assertEquals(limit, a.left().length);
        for (int i = 0; i < limit; i += 9_973) assertEquals(i, a.left()[i]);
        assertEquals(0, c.capacity(), "the buffer is let go once the audio is taken");
    }

    @Test void oneFloatPastTheLimitIsTooLarge() {
        var c = new AudioDecoder.Collector(Decode.DEFAULT.withMaxDecodedBytes(10 * Float.BYTES));
        c.accept(pcm(0, 10));
        var e = assertThrows(AvException.class, () -> c.accept(pcm(10, 1)));
        assertEquals(AvException.Reason.TOO_LARGE, e.reason());
    }

    @Test void aLimitUnderTheFirstBufferStartsAtTheLimit() {
        var c = new AudioDecoder.Collector(Decode.DEFAULT.withMaxDecodedBytes(16 * Float.BYTES));
        assertEquals(16, c.capacity());
        c.accept(pcm(0, 16));
        assertArrayEquals(new float[] {0, 1, 2, 3}, java.util.Arrays.copyOf(c.audio().left(), 4));
    }

    @Test void aLimitPastWhatAnArrayHoldsIsTooLargeNotAnIndexError() throws Exception {
        var c = new AudioDecoder.Collector(Decode.DEFAULT.withMaxDecodedBytes(Long.MAX_VALUE));
        var n = AudioDecoder.Collector.class.getDeclaredField("n");
        n.setAccessible(true);
        n.setInt(c, Integer.MAX_VALUE - 10);   // as if that much had come: n + floats would overflow an int
        var e = assertThrows(AvException.class, () -> c.accept(pcm(0, 16)));
        assertEquals(AvException.Reason.TOO_LARGE, e.reason());
        assertTrue(e.getMessage().contains((Integer.MAX_VALUE - 8L) * Float.BYTES + " bytes, what one array holds"), e.getMessage());
    }

    @Test void tinyLimitsAndEmptyFrames() {
        var one = new AudioDecoder.Collector(Decode.DEFAULT.withMaxDecodedBytes(1));
        assertEquals(0, one.capacity());
        one.accept(pcm(0, 0));   // a frame of no floats is no sample
        assertEquals(AvException.Reason.TOO_LARGE, assertThrows(AvException.class, () -> one.accept(pcm(0, 1))).reason());
        var odd = new AudioDecoder.Collector(Decode.DEFAULT.withMaxDecodedBytes(3 * Float.BYTES + 3));   // 3 floats and a bit
        assertEquals(3, odd.capacity());
        odd.accept(pcm(0, 3));
        assertEquals(AvException.Reason.TOO_LARGE, assertThrows(AvException.class, () -> odd.accept(pcm(3, 1))).reason());
    }

    @Test void stereoSplitsAndTheCollectorStartsOverAfterAudio() {
        var c = new AudioDecoder.Collector(Decode.DEFAULT.withMaxDecodedBytes(8 * Float.BYTES));
        c.channels = 2;
        c.accept(pcm(0, 8));
        Audio a = c.audio();
        assertArrayEquals(new float[] {0, 2, 4, 6}, a.left());
        assertArrayEquals(new float[] {1, 3, 5, 7}, a.right());
        c.accept(pcm(10, 2));   // used again: it grows from nothing, within the limit
        Audio b = c.audio();
        assertArrayEquals(new float[] {10}, b.left());
        assertArrayEquals(new float[] {11}, b.right());
    }
}
