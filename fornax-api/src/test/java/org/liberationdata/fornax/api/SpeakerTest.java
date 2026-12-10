package org.liberationdata.fornax.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.internal.Resampling;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

class SpeakerTest {

    /** An in-process speaker as a provider writes one: only the three-argument speak, at 24 kHz. */
    private static final class Fixed implements Speaker {
        final AtomicInteger calls = new AtomicInteger();
        final Speech speech = new Speech(new float[] {0.25f, -0.5f, 0.75f, 0f, 0.125f}, 24000);

        @Override public String id() { return "fixed"; }
        @Override public Set<Capability> capabilities() { return Set.of(Capability.SPEECH); }
        @Override public Speech speak(String text, String voice, float speed) {
            calls.incrementAndGet();
            return speech;
        }
    }

    @Test
    void speechAtARateIsTheModelsResampled() {
        Fixed s = new Fixed();
        Speech r = s.speak("Hi", null, 0, 16000);
        assertEquals(16000, r.sampleRate());
        assertArrayEquals(Resampling.speech(s.speech, 16000).samples(), r.samples(), "as a server resamples it");
        assertSame(s.speech, s.speak("Hi", null, 0, 0), "0: the model's own rate");
    }

    @Test
    void aRateOutsideEightToFortyEightKilohertzIsRefusedBeforeTheModelSpeaks() {
        Fixed s = new Fixed();
        for (int rate : new int[] {-1, 7999, 48001})
            assertThrows(IllegalArgumentException.class, () -> s.speak("Hi", null, 0, rate), rate + " Hz");
        assertEquals(0, s.calls.get());
    }
}
