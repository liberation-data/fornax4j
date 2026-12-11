package org.liberationdata.fornax;

/**
 * A voice detector for a live transcription ({@link InProcessProvider#listening}): how likely each frame of 16 kHz
 * audio is to be speech, as Silero VAD says it. It keeps state from frame to frame, so a stream has one of its own,
 * fed every frame in order. It is cheap, run on the CPU on every frame, so that silence is never given to the model.
 */
public interface SpeechProbabilities extends AutoCloseable {

    /** The samples, at 16 kHz, in one frame: 512 for Silero (32 ms). */
    int frameSamples();

    /**
     * The probability that each frame is speech, from 0 to 1.
     *
     * @param frames whole frames, one after another: a multiple of {@link #frameSamples()} samples
     */
    float[] probs(float[] frames);

    /** Frees it; called once, when its stream is done with it. */
    @Override void close();
}
