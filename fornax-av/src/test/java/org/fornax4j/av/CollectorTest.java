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
}
