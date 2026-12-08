package org.liberationdata.fornax.api;

/**
 * A model that splits a song into its stems ({@link Capability#STEMS}): a stems.cpp GGUF (HTDemucs, by reference or
 * path). Thread-safe; one song at a time per model, so calls wait their turn.
 */
public interface StemSeparator extends Model {

    /**
     * The song's stems, each at its rate and length.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for a song at a rate outside 8 to 384 kHz, with
     *         no samples or one no sound has (NaN, infinite), or one longer than 15 minutes, or with more samples a side
     *         than 15 minutes at 48 kHz has (split it first)
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server. The next call loads the model
     *         again, unless the device was lost ({@link ModelFailedException#deviceLost()})
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with something that isn't stems (a WAV for
     *         each, at the song's rate and length)
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    Stems separate(Track song);
}
