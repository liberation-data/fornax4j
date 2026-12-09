package org.liberationdata.fornax.api;

/**
 * A model that writes down speech ({@link Capability#TRANSCRIPTION}). Thread-safe. Audio is mono samples from -1 to 1
 * at their own rate; the model resamples it.
 */
public interface Transcriber extends Model {

    /** What is said in the audio, its language detected. */
    default Transcription transcribe(float[] samples, int sampleRate) { return transcribe(samples, sampleRate, null); }

    /**
     * What is said in the audio; {@code language} (such as {@code en}) null to detect it. A model takes a language if
     * it lists {@link Capability#LANGUAGE}, in-process and from a server alike, so a caller can leave it out before the
     * call for one that doesn't.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for no samples, a sample that is NaN or
     *         infinite, or a rate below 8 kHz or above 384 kHz (resampling sizes the work by it); and for a language
     *         the model doesn't know, or any language for one that detects it itself and takes none, which doesn't list
     *         {@link Capability#LANGUAGE}
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server. The next call loads the model
     *         again, unless the device was lost ({@link ModelFailedException#deviceLost()})
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with something that isn't a transcription
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    Transcription transcribe(float[] samples, int sampleRate, String language);
}
