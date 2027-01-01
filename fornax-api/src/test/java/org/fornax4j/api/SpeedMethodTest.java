package org.fornax4j.api;

import org.fornax4j.api.internal.Resampling;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** How speech was made at its speed (#993): the enum's wire names, and the records that carry it. */
class SpeedMethodTest {
    @Test
    void wireNamesGoBothWays() {
        for (SpeedMethod m : SpeedMethod.values()) assertEquals(Optional.of(m), SpeedMethod.fromWire(m.wire()));
        assertEquals("own", SpeedMethod.OWN.wire());
        assertEquals("native", SpeedMethod.NATIVE.wire());
        assertEquals("stretch", SpeedMethod.STRETCH.wire());
        for (String other : new String[] {null, "", "STRETCH", "Native", " own", "stretched", "Kown"})
            assertEquals(Optional.empty(), SpeedMethod.fromWire(other), String.valueOf(other));
    }

    /** The constructors from before it are kept, saying no method; the method is kept as the speech is changed. */
    @Test
    void speechKeepsItsMethod() {
        float[] s = new float[2400];
        assertNull(new Speech(s, 24000).speedMethod());
        assertNull(new Speech(s, 24000, null).speedMethod());
        var stretched = new Speech(s, 24000).withSpeedMethod(SpeedMethod.STRETCH);
        assertEquals(SpeedMethod.STRETCH, stretched.speedMethod());
        CallTiming timing = new CallTiming(java.time.Duration.ZERO, java.time.Duration.ZERO, java.time.Duration.ofSeconds(1));
        var timed = stretched.withTiming(timing);
        assertEquals(SpeedMethod.STRETCH, timed.speedMethod());
        var resampled = Resampling.speech(timed, 16000);
        assertEquals(16000, resampled.sampleRate());
        assertEquals(SpeedMethod.STRETCH, resampled.speedMethod(), "kept through resampling");
        assertSame(timing, resampled.timing(), "and so is its timing");
    }

    @Test
    void aChunkFromBeforeSaysNoMethod() {
        float[] s = new float[10];
        assertNull(new SpeechChunk(s, 24000, "Hi.").speedMethod());
        assertNull(new SpeechChunk(s, 24000, "Hi.", 1, 2).speedMethod());
        assertEquals(SpeedMethod.NATIVE, new SpeechChunk(s, 24000, "Hi.", 1, 2, SpeedMethod.NATIVE).speedMethod());
    }
}
