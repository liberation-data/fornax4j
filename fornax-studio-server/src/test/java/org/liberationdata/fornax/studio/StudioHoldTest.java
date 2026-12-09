package org.liberationdata.fornax.studio;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.whisper.WhisperProvider;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a transcription on this computer holds of the studio's budget while it runs (#670), as a server holds it (#460):
 * Whisper's copies of its audio, and nothing for a stand-in (StudioContextTest has the hold itself).
 */
class StudioHoldTest {
    @Test void whispersStandInHoldsNothingAndWhisperHoldsItsCopies() {
        var audio = new Audio(new float[48_000], null, 48_000);
        assertEquals(0, Engines.stubScribe(true).workingBytes(audio), "a stub makes no copies");
        assertEquals(0, Engines.stubScribe(false).workingBytes(audio));
        assertEquals(4L * (48_000 + 2 * 16_000 + 128 * 101), WhisperProvider.workingBytes(audio), "Whisper's, as a server holds it");
        assertEquals("transcribing 1 s of audio", WhisperProvider.transcribing(audio), "named as a server names it");
    }
}
