package org.fornax4j.api;

import org.fornax4j.api.internal.Metering;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link UsageMeter}: a meter set on a thread for some work, the innermost one told, put back however the work ends,
 * carried by the async defaults to their threads, and a meter that throws costing only its count (#940).
 */
class UsageMeterTest {
    /** A meter that writes down what it is told. */
    static final class Recorded implements UsageMeter {
        final List<String> told = new CopyOnWriteArrayList<>();
        @Override public void gpu(Duration held) { told.add("gpu " + held.toMillis()); }
        @Override public void loaded(String model, long bytes) { told.add("loaded " + model + " " + bytes); }
    }

    @Test
    void aMeterHoldsForItsWorkOnItsThreadAndIsGoneAfter() {
        var m = new Recorded();
        assertEquals(Optional.empty(), UsageMeter.current());
        assertSame(m, UsageMeter.where(m, () -> UsageMeter.current().orElseThrow()));
        assertEquals(Optional.empty(), UsageMeter.current(), "gone after");
        UsageMeter.where(m, () -> {   // the Runnable form
            Metering.gpuHeld(Duration.ofMillis(12));
            Metering.modelLoaded("CHAT:qwen3-4b", 42);
        });
        assertEquals(List.of("gpu 12", "loaded CHAT:qwen3-4b 42"), m.told);
        Metering.gpuHeld(Duration.ofMillis(1));   // no meter: told to nobody, and no failure
        Metering.modelLoaded("x", 1);
        assertEquals(2, m.told.size());
    }

    /**
     * Every load is numbered, metered or not, and a meter told of one reads its number: a later load of the model, by a
     * caller with no meter too, is told apart from it.
     */
    @Test
    void everyLoadIsNumberedMeteredOrNot() {
        String model = "CHAT:usage-meter-numbered";
        assertEquals(0, Metering.loads(model));
        long[] seen = {-1};
        UsageMeter reads = new UsageMeter() {
            @Override public void loaded(String m, long bytes) { seen[0] = Metering.loads(m); }
        };
        UsageMeter.where(reads, () -> {   // as a pool does: numbered, then the meter told
            assertEquals(1, Metering.loadNumbered(model));
            Metering.modelLoaded(model, 1);
        });
        assertEquals(1, seen[0], "the meter reads the number of the load it is told of");
        assertEquals(2, Metering.loadNumbered(model));   // no meter
        Metering.modelLoaded(model, 1);
        assertEquals(2, Metering.loads(model));
        assertEquals(1, seen[0], "nobody told");
    }

    /** A meter inside another replaces it, and a null one runs the work with none; the outer one is back after. */
    @Test
    void theInnermostMeterIsToldAndNullRunsWithNone() {
        var outer = new Recorded();
        var inner = new Recorded();
        UsageMeter.where(outer, () -> {
            UsageMeter.where(inner, () -> Metering.gpuHeld(Duration.ofMillis(5)));
            assertEquals(Optional.<UsageMeter>of(outer), UsageMeter.current(), "the outer one's again");
            UsageMeter.where((UsageMeter) null, () -> {
                assertEquals(Optional.empty(), UsageMeter.current());
                Metering.gpuHeld(Duration.ofMillis(6));
            });
            Metering.gpuHeld(Duration.ofMillis(7));
        });
        assertEquals(List.of("gpu 5"), inner.told);
        assertEquals(List.of("gpu 7"), outer.told);
        assertEquals(Optional.empty(), UsageMeter.current());
    }

    @Test
    void aThrowOutOfTheWorkStillPutsTheMeterBack() {
        var m = new Recorded();
        var e = assertThrows(IOException.class, () -> UsageMeter.where(m, () -> {
            throw new IOException("checked, and passed through as it is");
        }));
        assertEquals("checked, and passed through as it is", e.getMessage());
        assertEquals(Optional.empty(), UsageMeter.current());
        UsageMeter.where(m, () -> {
            assertThrows(IllegalStateException.class, () -> UsageMeter.where(new Recorded(), () -> {
                throw new IllegalStateException();
            }));
            assertEquals(Optional.<UsageMeter>of(m), UsageMeter.current());
        });
        assertThrows(NullPointerException.class, () -> UsageMeter.where(m, (Runnable) null));
    }

    /** A meter's failure costs its count, never the call it counts. */
    @Test
    void aMeterThatThrowsIsDropped() {
        UsageMeter broken = new UsageMeter() {
            @Override public void gpu(Duration held) { throw new IllegalStateException("broken"); }
            @Override public void loaded(String model, long bytes) { throw new IllegalStateException("broken"); }
        };
        assertEquals("done", UsageMeter.where(broken, () -> {
            Metering.gpuHeld(Duration.ofMillis(1));
            Metering.modelLoaded("x", 1);
            return "done";
        }));
        UsageMeter quiet = new UsageMeter() {};   // its defaults tell nothing anywhere
        UsageMeter.where(quiet, () -> Metering.gpuHeld(Duration.ofMillis(1)));
    }

    /** The async defaults that run their calls on a thread of their own carry the meter set as they are made, as the class. */
    @Test
    void theAsyncDefaultsCarryTheMeterSetAsTheyAreMade() throws Exception {
        var seen = new CopyOnWriteArrayList<Optional<UsageMeter>>();
        Speaker speaker = new Speaker() {
            @Override public String id() { return "a speaker"; }
            @Override public Set<Capability> capabilities() { return Set.of(Capability.SPEECH); }
            @Override public Speech speak(String text, String voice, float speed) {
                seen.add(UsageMeter.current());
                return new Speech(new float[1], 24000);
            }
        };
        Transcriber transcriber = new Transcriber() {
            @Override public String id() { return "a transcriber"; }
            @Override public Set<Capability> capabilities() { return Set.of(Capability.TRANSCRIPTION); }
            @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
                seen.add(UsageMeter.current());
                return new Transcription("", null);
            }
        };
        var a = new Recorded();
        var b = new Recorded();
        UsageMeter.where(a, () -> speaker.speakAsync("One. Two.", null, 0, 0, c -> {})).get(5, TimeUnit.SECONDS);
        UsageMeter.where(b, () -> transcriber.transcribeAsync(new float[16], 16000, null, p -> {})).get(5, TimeUnit.SECONDS);
        speaker.speakAsync("Three.", null, 0, 0, c -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(Optional.<UsageMeter>of(a), Optional.<UsageMeter>of(a), Optional.<UsageMeter>of(b),
                Optional.<UsageMeter>empty()), seen);
    }
}
