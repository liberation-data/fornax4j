package org.liberationdata.fornax.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ListenOptionsTest {

    @Test
    void theDefaultsDetectTheLanguageEndAfterHalfASecondAndSendPartials() {
        var o = ListenOptions.of(48000);
        assertEquals(new ListenOptions(48000, null, List.of(), 500, true), o);
        assertEquals(ListenOptions.DEFAULT_ENDPOINTING_MS, o.endpointingMs());
    }

    @Test
    void eachWithChangesItsOwnAlone() {
        var o = ListenOptions.of(16000);
        assertEquals(new ListenOptions(8000, null, List.of(), 500, true), o.withSampleRate(8000));
        assertEquals(new ListenOptions(16000, "en", List.of(), 500, true), o.withLanguage(" en "));
        assertEquals(new ListenOptions(16000, null, List.of("Fornax4j"), 500, true), o.withVocabulary(List.of("Fornax4j")));
        assertEquals(new ListenOptions(16000, null, List.of(), null, true), o.withEndpointingMs(null));
        assertEquals(new ListenOptions(16000, null, List.of(), 500, false), o.withInterim(false));
    }

    /** The rate is held to what a transcription takes, with the same words. */
    @Test
    void aRateOutsideEightToThreeHundredEightyFourKilohertzIsRefused() {
        for (int rate : new int[] {0, 7999, 384_001}) {
            var e = assertThrows(IllegalArgumentException.class, () -> ListenOptions.of(rate), "" + rate);
            assertEquals("sampleRate must be from 8000 to 384000 Hz, not " + rate, e.getMessage());
        }
        assertEquals(384_000, ListenOptions.of(384_000).sampleRate());
    }

    /** A language is as a transcription's: blank is none, and stripped. */
    @Test
    void aBlankLanguageIsNoneAndANulIsRefused() {
        assertNull(ListenOptions.of(16000).withLanguage("  ").language());
        assertThrows(IllegalArgumentException.class, () -> ListenOptions.of(16000).withLanguage("e\0n"));
    }

    @Test
    void theVocabularyIsCopiedAndItsTermsChecked() {
        var terms = new ArrayList<>(List.of("Fornax4j"));
        var o = ListenOptions.of(16000).withVocabulary(terms);
        terms.add("Kokoro");
        assertEquals(List.of("Fornax4j"), o.vocabulary(), "a copy, not the list given");
        assertThrows(NullPointerException.class, () -> o.withVocabulary(null));
        assertThrows(NullPointerException.class, () -> o.withVocabulary(Collections.singletonList(null)));
        assertThrows(IllegalArgumentException.class, () -> o.withVocabulary(List.of(" ")));
        assertThrows(IllegalArgumentException.class, () -> o.withVocabulary(List.of("a\0b")));
        assertEquals(500, o.withVocabulary(List.of("x".repeat(250), "y".repeat(250))).vocabulary().stream()
                .mapToInt(String::length).sum(), "500 characters in all is the most");
        var e = assertThrows(IllegalArgumentException.class, () -> o.withVocabulary(List.of("x".repeat(250), "y".repeat(251))));
        assertTrue(e.getMessage().contains("at most 500 characters"), e.getMessage());
    }

    @Test
    void endpointingIsFromATenthOfASecondToTenSecondsOrNone() {
        var o = ListenOptions.of(16000);
        assertEquals(100, o.withEndpointingMs(100).endpointingMs());
        assertEquals(10_000, o.withEndpointingMs(10_000).endpointingMs());
        for (int ms : new int[] {0, 99, 10_001}) {
            var e = assertThrows(IllegalArgumentException.class, () -> o.withEndpointingMs(ms), "" + ms);
            assertEquals("endpointingMs must be from 100 to 10000 ms, or null for none, not " + ms, e.getMessage());
        }
    }

    /** An event's times are checked as a word's are. */
    @Test
    void anEventsTimesAreFiniteFromZeroAndInOrder() {
        assertThrows(IllegalArgumentException.class, () -> new ListenEvent.SpeechStarted(-1));
        assertThrows(IllegalArgumentException.class, () -> new ListenEvent.SpeechEnded(Double.NaN));
        var e = assertThrows(IllegalArgumentException.class, () -> new ListenEvent.Partial("hi", 2, 1));
        assertEquals("end must be a finite time from the start, 2.0, not 1.0", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> new ListenEvent.Final(new Transcription("", null), 0,
                Double.POSITIVE_INFINITY, true));
        assertThrows(NullPointerException.class, () -> new ListenEvent.Partial(null, 0, 1));
        assertThrows(NullPointerException.class, () -> new ListenEvent.Final(null, 0, 1, true));
        assertThrows(NullPointerException.class, () -> new ListenEvent.Failed(null));
        assertEquals(1.5, new ListenEvent.SpeechStarted(1.5).at());
        assertEquals(0.0, new ListenEvent.Partial("", 0, 0).end(), "a Partial may cover no time yet");
    }

    /** A transcriber that says nothing of listening doesn't: refused as a capability it lacks, in its own words. */
    @Test
    void aTranscriberListensOnlyIfItSaysItDoes() {
        Transcriber t = new Transcriber() {
            @Override public String id() { return "clip-only"; }
            @Override public Set<Capability> capabilities() { return Set.of(Capability.TRANSCRIPTION); }
            @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
                return new Transcription("", null);
            }
        };
        var e = assertThrows(UnsupportedCapabilityException.class, () -> t.listen(ListenOptions.of(16000), ev -> {}));
        assertEquals("clip-only", e.model());
        assertEquals(Capability.TRANSCRIPTION, e.asked());
        assertTrue(e.getMessage().startsWith("clip-only doesn't transcribe live audio"), e.getMessage());
    }
}
