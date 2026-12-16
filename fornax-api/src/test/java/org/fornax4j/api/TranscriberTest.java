package org.fornax4j.api;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** {@link Transcriber#transcribeAsync}'s default, for a transcriber of a third party's that has only transcribe. */
class TranscriberTest {

    /** Answers with the thread it ran on; refuses empty audio, as a transcriber would. */
    static final class StandIn implements Transcriber {
        @Override public String id() { return "stand-in"; }

        @Override public Set<Capability> capabilities() { return Set.of(Capability.TRANSCRIPTION); }

        @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
            if (samples.length == 0) throw new IllegalArgumentException("samples can't be empty");
            return new Transcription(Thread.currentThread().isVirtual() ? "virtual" : "caller's", language);
        }
    }

    @Test
    void theDefaultTranscribesOnAVirtualThreadTellingNothing() throws Exception {
        List<Progress> told = new CopyOnWriteArrayList<>();
        var t = new StandIn().transcribeAsync(new float[16000], 16000, "en", told::add).get(10, TimeUnit.SECONDS);
        assertEquals(new Transcription("virtual", "en"), t);
        assertEquals(List.of(), told);
    }

    /** It checks nothing first: a refusal fails the future, with the exception itself. */
    @Test
    void theDefaultFailsTheFutureWithARefusal() {
        var f = new StandIn().transcribeAsync(new float[0], 16000, null, p -> {});
        var e = assertThrows(ExecutionException.class, () -> f.get(10, TimeUnit.SECONDS));
        assertInstanceOf(IllegalArgumentException.class, e.getCause());
        assertEquals("samples can't be empty", e.getCause().getMessage());
        assertThrows(NullPointerException.class, () -> new StandIn().transcribeAsync(new float[1], 16000, null, null));
    }
}
