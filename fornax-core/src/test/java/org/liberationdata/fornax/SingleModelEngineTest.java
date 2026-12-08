package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;

import java.lang.foreign.MemoryLayout.PathElement;

import static org.junit.jupiter.api.Assertions.*;

/** SingleModelEngine's side of native/fornax_engine.h, which needs no engine: the structs' layout and the output. */
class SingleModelEngineTest {
    @Test void theStructsAreLaidOutAsTheContractsCHeaderHasThem() {
        // fornax_engine_input {const float * samples; int64_t frames; int32_t channels; int32_t sample_rate;}
        assertEquals(24, SingleModelEngine.INPUT.byteSize());
        assertEquals(8, SingleModelEngine.INPUT.byteOffset(PathElement.groupElement("frames")));
        assertEquals(16, SingleModelEngine.INPUT.byteOffset(PathElement.groupElement("channels")));
        assertEquals(20, SingleModelEngine.INPUT.byteOffset(PathElement.groupElement("sample_rate")));
        // fornax_engine_output {char * json; float * samples; int64_t frames; int32_t channels; int32_t sample_rate;}
        assertEquals(32, SingleModelEngine.OUTPUT.byteSize());
        assertEquals(8, SingleModelEngine.OUTPUT.byteOffset(PathElement.groupElement("samples")));
        assertEquals(16, SingleModelEngine.OUTPUT.byteOffset(PathElement.groupElement("frames")));
        assertEquals(24, SingleModelEngine.OUTPUT.byteOffset(PathElement.groupElement("channels")));
        assertEquals(28, SingleModelEngine.OUTPUT.byteOffset(PathElement.groupElement("sample_rate")));
    }

    @Test void theCodesAreTheHeadersOwn() {
        assertEquals(1000, SingleModelEngine.CANCELLED);   // FORNAX_ENGINE_CANCELLED
        assertEquals(1001, SingleModelEngine.INVALID);     // FORNAX_ENGINE_INVALID
        assertEquals(1002, SingleModelEngine.DEAD);        // FORNAX_ENGINE_DEAD
    }

    @Test void aModelThatFailedSaysSo() {
        String dead = SingleModelEngine.failure("fornax_demucs", 1002, "a computation in this model failed part-way").getMessage();
        assertTrue(dead.startsWith("the model failed (rc=1002): "), dead);
        assertInstanceOf(ModelFailedException.class, SingleModelEngine.failure("fornax_demucs", 1002, "x"), "which a pool knows");
        String other = SingleModelEngine.failure("fornax_demucs", 7, "internal").getMessage();
        assertEquals("fornax_demucs_run failed (rc=7): internal", other);
        // the engines' own codes below 1000 aren't taken for it: 8 was demucs' own GPU code once
        assertEquals("fornax_x_run failed (rc=8): e", SingleModelEngine.failure("fornax_x", 8, "e").getMessage());
    }

    /**
     * An engine opened with a code for a prompt longer than its LM's context (the song engines' 6, lm_context_full)
     * throws a ContextFullException for it, the request's fault, with the engine's reason, and fornax-api's type of it,
     * as a server's context_length_exceeded is to fornax-api's client; its other codes, and every code of an engine
     * without one, are as before.
     */
    @Test void anEnginesContextFullCodeIsTheRequestsFault() {
        var full = SingleModelEngine.failure("fornax_acestep", 6, "the prompt is longer than the language model's context", 6);
        assertInstanceOf(ContextFullException.class, full);
        assertInstanceOf(org.liberationdata.fornax.api.ContextFullException.class, full, "fornax-api's, as a server's 400 is");
        assertInstanceOf(IllegalArgumentException.class, full, "a request refused, as FORNAX_ENGINE_INVALID's");
        assertEquals("the prompt is longer than the language model's context", full.getMessage());
        assertEquals("fornax_acestep_run failed (rc=2): ace_lm_generate failed",
                SingleModelEngine.failure("fornax_acestep", 2, "ace_lm_generate failed", 6).getMessage());
        assertInstanceOf(ModelFailedException.class, SingleModelEngine.failure("fornax_yue2", 1002, "x", 6));
        var none = SingleModelEngine.failure("fornax_demucs", 6, "internal", 0);
        assertEquals(IllegalStateException.class, none.getClass(), "an engine without the code");
    }

    @Test void anOutputsPlanesBecomeStereoAudio() {
        float[] a = {1, 2}, b = {3, 4}, c = {5, 6};
        var out = new SingleModelEngine.Output("{}", new float[][] {a, b, c}, 44100);
        Audio first = out.audio();
        assertArrayEquals(a, first.left());
        assertArrayEquals(b, first.right());
        assertEquals(44100, first.sampleRate());
        Audio last = out.audio(2);   // a plane with none after it is mono: both sides
        assertArrayEquals(c, last.left());
        assertArrayEquals(c, last.right());
        assertNotSame(last.left(), last.right());
        assertThrows(IndexOutOfBoundsException.class, () -> out.audio(3));
        var none = new SingleModelEngine.Output(null, null, 0);
        assertEquals(0, none.planes().length);
        assertThrows(IndexOutOfBoundsException.class, none::audio);
    }

    @Test void aLibraryThatIsntThereIsAnUnsatisfiedLinkError() {
        assertThrows(UnsatisfiedLinkError.class, () -> SingleModelEngine.bind("fornax_no_such_engine", "fornax_no_such_engine"));
    }
}
