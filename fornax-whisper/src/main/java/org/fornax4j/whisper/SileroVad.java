package org.fornax4j.whisper;

import org.fornax4j.ModelFailedException;
import org.fornax4j.NativeLibrary;
import org.fornax4j.Once;
import org.fornax4j.SpeechProbabilities;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.Arrays;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Silero VAD, frame by frame, through whisper.cpp's own detector (via libfornax_whisper): how likely each 32 ms frame of
 * 16 kHz audio is to be speech, for a live transcription ({@link WhisperProvider}'s). It runs on the CPU, and keeps its
 * state from one call to the next, so a stream has one of its own and feeds it every sample in order. Audio that
 * isn't a whole number of frames is kept until the rest of its frame comes: {@link #probs} gives a probability for each
 * frame completed. Not thread-safe.
 *
 * <pre>{@code
 * try (var vad = new SileroVad(WhisperModel.VadWeights.SILERO_V6_2_0.path())) {
 *     float[] p = vad.probs(pcm16k);   // one per 512 samples, carried over between calls
 * }
 * }</pre>
 */
public final class SileroVad implements SpeechProbabilities {
    /**
     * The detector's functions in libfornax_whisper, bound on first use rather than as this class initialises: a library
     * that can't be found or loaded fails that use, not the class, and the next use tries again ({@link Once}).
     */
    private static final class N {
        final NativeLibrary lib = WhisperModel.library();
        final MethodHandle create = lib.function("fornax_whisper_vad_create",
                FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT));
        final MethodHandle frameSamples = lib.function("fornax_whisper_vad_frame_samples",
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
        final MethodHandle probs = lib.function("fornax_whisper_vad_probs",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT));
        final MethodHandle reset = lib.function("fornax_whisper_vad_reset",
                FunctionDescriptor.ofVoid(ADDRESS));
        final MethodHandle destroy = lib.function("fornax_whisper_vad_destroy",
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
    }
    private static final Once<N> NATIVE = new Once<>(N::new);

    private static N n() { return NATIVE.get(); }

    /**
     * What one detector holds, held against the budget with the stream it serves: its weights (under 1 MB), its graph
     * and its state, rounded up.
     */
    public static final long BYTES = 4L << 20;

    /** The threads it runs on: a frame is a small graph, which more threads only slow down. */
    static final int THREADS = 1;

    private final MemorySegment handle;
    private final int frame;
    /** The samples fed after the last whole frame, waiting for the rest of it. */
    private final float[] rest;
    private int restLength;
    private boolean closed;

    /**
     * @param modelPath a Silero VAD ggml model file ({@link WhisperModel.VadWeights}): the catalogue's
     *                  {@code silero-vad}, {@code ggml-silero-v6.2.0.bin}
     * @throws IllegalStateException if it can't be loaded, or isn't a Silero model with 512-sample frames
     */
    public SileroVad(String modelPath) {
        try (Arena a = Arena.ofConfined()) {
            handle = (MemorySegment) n().create.invokeExact(NativeLibrary.cString(a, modelPath), THREADS);
            if (handle.equals(MemorySegment.NULL)) throw new IllegalStateException("fornax_whisper_vad_create: " + WhisperModel.error());
            frame = (int) n().frameSamples.invokeExact(handle);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        rest = new float[frame];
    }

    /** 512: Silero's 32 ms at 16 kHz. */
    @Override public int frameSamples() { return frame; }

    /**
     * The probability, from 0 to 1, that each frame completed by {@code pcm16k} is speech: the samples kept from the
     * last call first, then these; what is left over is kept for the next.
     *
     * @param pcm16k mono samples at 16 kHz, any number of them
     * @throws ModelFailedException  if its computation failed part-way: every later call throws it too
     * @throws IllegalStateException once closed, or if whisper.cpp couldn't run it
     * @throws IllegalArgumentException for more samples than one call takes (with those kept, past {@code int})
     */
    @Override public float[] probs(float[] pcm16k) {
        if (closed) throw new IllegalStateException("the voice detector is closed");
        if (pcm16k.length > Integer.MAX_VALUE - restLength)
            throw new IllegalArgumentException("too many samples at once: " + pcm16k.length + ", with " + restLength + " kept");
        int total = restLength + pcm16k.length, frames = total / frame, whole = frames * frame;
        if (frames == 0) {
            System.arraycopy(pcm16k, 0, rest, restLength, pcm16k.length);
            restLength = total;
            return new float[0];
        }
        try (Arena a = Arena.ofConfined()) {
            MemorySegment in = a.allocate(JAVA_FLOAT, whole), out = a.allocate(JAVA_FLOAT, frames);
            MemorySegment.copy(rest, 0, in, JAVA_FLOAT, 0, restLength);
            MemorySegment.copy(pcm16k, 0, in, JAVA_FLOAT, (long) restLength * Float.BYTES, whole - restLength);
            int n = (int) n().probs.invokeExact(handle, in, whole, out, frames);
            if (n == WhisperModel.DEAD) throw new ModelFailedException("the voice detector failed (rc=" + n + "): " + WhisperModel.error());
            if (n != frames) throw new IllegalStateException("voice detection failed (rc=" + n + "): " + WhisperModel.error());
            int left = total - whole;
            System.arraycopy(pcm16k, pcm16k.length - left, rest, 0, left);
            restLength = left;
            return out.toArray(JAVA_FLOAT);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
    }

    /** Back to where it started: the next sample is heard as a stream's first, and any part frame kept is dropped. */
    public void reset() {
        if (closed) throw new IllegalStateException("the voice detector is closed");
        try { n().reset.invokeExact(handle); } catch (Throwable t) { throw new RuntimeException(t); }
        Arrays.fill(rest, 0, restLength, 0f);
        restLength = 0;
    }

    /** Frees it; a second close does nothing. */
    @Override public void close() {
        if (closed) return;
        closed = true;
        int rc;
        try { rc = (int) n().destroy.invokeExact(handle); } catch (Throwable t) { throw new RuntimeException(t); }
        if (rc != 0) throw new IllegalStateException("fornax_whisper_vad_destroy (rc=" + rc + "): " + WhisperModel.error());
    }
}
