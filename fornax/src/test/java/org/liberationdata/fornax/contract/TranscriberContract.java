package org.liberationdata.fornax.contract;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.ListenEvent;
import org.liberationdata.fornax.api.ListenOptions;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.api.TranscriptionStream;
import org.liberationdata.fornax.api.UnsupportedByServerException;
import org.liberationdata.fornax.whisper.WhisperModel;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What a {@link Transcriber} does wherever its model runs: {@link InProcessTranscriberIT} and
 * {@link RemoteTranscriberIT}. The audio is Kokoro's, made in-process for both.
 */
abstract class TranscriberContract {

    /** The Fornax the model runs through, opened once for the class. */
    abstract Fornax fornax();

    /**
     * Whether this side transcribes live audio ({@link Transcriber#listen}): in-process, yes; a Fornax4j Server has no
     * live transcription yet, so its client refuses it with nothing sent.
     */
    abstract boolean transcribesLive();

    Transcriber transcriber() { return fornax().transcriber(Sides.TRANSCRIPTION); }

    /** Its words in lower case without punctuation, which whisper may place differently from run to run. */
    static String words(Transcription t) { return t.text().toLowerCase(Locale.ROOT).replaceAll("[.,!?]", ""); }

    @Test
    void writesDownWhatIsSaidAndItsLanguageAsACode() {
        Audio a = Sides.speech();
        Transcription t = transcriber().transcribe(a.left(), a.sampleRate());
        assertTrue(words(t).contains(Sides.SPOKEN), t.text());
        assertEquals(t.text().strip(), t.text());
        assertEquals("en", t.language());
    }

    @Test
    void takesTheLanguageItIsTold() {
        Audio a = Sides.speech();
        Transcription t = transcriber().transcribe(a.left(), a.sampleRate(), "en");
        assertTrue(words(t).contains("speech becomes text"), t.text());
        assertEquals("en", t.language());
    }

    @Test
    void refusesAudioItCantTake() {
        assertThrows(IllegalArgumentException.class, () -> transcriber().transcribe(new float[0], 16000));
        assertThrows(IllegalArgumentException.class, () -> transcriber().transcribe(new float[16000], 1));
        assertThrows(IllegalArgumentException.class, () -> transcriber().transcribe(new float[] {Float.NaN}, 16000));
        var unknown = assertThrows(IllegalArgumentException.class, () -> transcriber().transcribe(new float[16000], 16000, "xx"));
        assertEquals("unknown language: xx", unknown.getMessage());
    }

    /**
     * Live (#679): in-process, the speech fed in pieces and then finished is settled as a Final with what was said,
     * timed from the stream's start, after the Partials; from a server, refused before anything is sent.
     */
    @Test
    void listens() throws Exception {
        Audio a = Sides.speech();
        var options = ListenOptions.of(a.sampleRate()).withLanguage("en").withEndpointingMs(null);
        if (!transcribesLive()) {
            assertThrows(UnsupportedByServerException.class, () -> transcriber().listen(options, e -> {}));
            return;
        }
        assumeTrue(WhisperModel.VadWeights.SILERO_V6_2_0.downloaded(),
                "silero-vad not downloaded: " + WhisperModel.VadWeights.SILERO_V6_2_0.downloadCommand());
        List<ListenEvent> events = new CopyOnWriteArrayList<>();
        float[] samples = Arrays.copyOf(a.left(), a.left().length + a.sampleRate() / 2);   // half a second of silence after
        try (TranscriptionStream s = transcriber().listen(options, events::add)) {
            int piece = a.sampleRate() / 50;
            for (int at = 0; at < samples.length; at += piece)
                s.feed(Arrays.copyOfRange(samples, at, Math.min(at + piece, samples.length)));
            s.finish().get(60, TimeUnit.SECONDS);
        }
        var f = events.stream().filter(e -> e instanceof ListenEvent.Final).map(e -> (ListenEvent.Final) e).findFirst().orElseThrow(
                () -> new AssertionError("no Final: " + events));
        assertTrue(words(f.transcription()).contains(Sides.SPOKEN), f.toString());
        assertFalse(f.endOfSpeech(), "settled by finish(), without endpointing");
        assertTrue(f.transcription().words().stream().allMatch(w -> w.probability() != null), f.toString());
        assertTrue(events.stream().noneMatch(e -> e instanceof ListenEvent.Failed), events.toString());
        assertTrue(events.getFirst() instanceof ListenEvent.SpeechStarted, events.toString());
    }

    @Test
    void isATranscriberAndNoMore() {
        Model m = fornax().open(Sides.TRANSCRIPTION);
        assertTrue(m.is(Transcriber.class));
        assertFalse(m.is(Chat.class));
    }
}
