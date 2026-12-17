package org.fornax4j.contract;

import org.junit.jupiter.api.Test;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.ImageMaker;
import org.fornax4j.api.Model;
import org.fornax4j.api.Speaker;
import org.fornax4j.api.Speech;
import org.fornax4j.api.Transcriber;

import static org.junit.jupiter.api.Assertions.*;

/** What a {@link Speaker} does wherever its model runs: {@link InProcessSpeakerIT} and {@link RemoteSpeakerIT}. */
abstract class SpeakerContract {

    /** The Fornax the model runs through, opened once for the class. */
    abstract Fornax fornax();

    /** Which side this is, for {@link Sides#GIVEN}. */
    abstract String side();

    Speaker speaker() { return fornax().speaker(Sides.SPEECH); }

    static final String TEXT = "Speech from text, in or out of process.";

    @Test
    void speaksTextAtTheModelsRateAs16BitSamples() {
        Speech s = speaker().speak(TEXT);
        assertEquals(24000, s.sampleRate());
        assertTrue(s.seconds() > 1 && s.seconds() < 10, s.seconds() + " s");
        float peak = 0;
        for (float x : s.samples()) {
            peak = Math.max(peak, Math.abs(x));
            assertEquals(Math.rint(x * 32768), x * 32768, "a 16-bit sample's value: " + x);
        }
        assertTrue(peak > 0.05, "silence: peak " + peak);
    }

    /**
     * The same speech as far as a run can say: Kokoro's waveform differs from run to run, on one side as across them (its
     * default seed is random, and a server's request can't name one), but its length, which the text and voice decide,
     * doesn't, and its loudness barely does. So two speeches are compared by those, not sample by sample.
     */
    static void assertAlike(float[] want, float[] got, String what) {
        assertEquals(want.length, got.length, what + ": lengths");
        double a = rms(want), b = rms(got);
        assertTrue(Math.abs(a - b) <= 0.1 * Math.max(a, b), what + ": loudness " + a + " and " + b);
    }

    static double rms(float[] x) {
        double sum = 0;
        for (float v : x) sum += v * v;
        return Math.sqrt(sum / x.length);
    }

    /** An OpenAI voice name is the model's default, as OpenAI's clients send one; the model's own voices are its own. */
    @Test
    void takesItsOwnVoicesAndOpenAIsNames() {
        float[] byDefault = speaker().speak(TEXT).samples();
        assertAlike(byDefault, speaker().speak(TEXT, "alloy").samples(), "alloy and the default");
        assertNotEquals(byDefault.length, speaker().speak(TEXT, "am_adam").samples().length, "another voice, the same speech");
    }

    @Test
    void takesASpeed() {
        assertTrue(speaker().speak(TEXT, null, 2).seconds() < speaker().speak(TEXT).seconds() * 0.8, "not faster");
    }

    /**
     * In-process and on a server, the same text gives the same speech, as far as Kokoro's own runs agree
     * ({@link #assertAlike}): the second side to run checks.
     */
    @Test
    void speaksAsTheOtherSideSpeaks() {
        float[] mine = speaker().speak(TEXT, "bf_emma").samples();
        Object other = Sides.GIVEN.putIfAbsent("speech " + TEXT, new Object[] {side(), mine});
        if (other instanceof Object[] o && !o[0].equals(side())) assertAlike((float[]) o[1], mine, "spoken " + o[0] + " and " + side());
    }

    @Test
    void refusesARequestItCantTake() {
        Speaker s = speaker();
        assertEquals("text is required", assertThrows(IllegalArgumentException.class, () -> s.speak(" ")).getMessage());
        assertEquals("voice must be the name of a voice, not a file",
                assertThrows(IllegalArgumentException.class, () -> s.speak("Hi", "@/etc/hosts")).getMessage());
        assertEquals("speed must be from 0.25 to 4", assertThrows(IllegalArgumentException.class, () -> s.speak("Hi", null, 5)).getMessage());
        var voice = assertThrows(IllegalArgumentException.class, () -> s.speak("Hi", "nobody"));
        assertTrue(voice.getMessage().startsWith("kokoro has no voice nobody; its voices: af_heart, "), voice.getMessage());
    }

    @Test
    void isASpeakerAndNoMore() {
        Model m = fornax().open(Sides.SPEECH);
        assertTrue(m.is(Speaker.class));
        assertFalse(m.is(Transcriber.class));
        assertFalse(m.is(ImageMaker.class));
    }
}
