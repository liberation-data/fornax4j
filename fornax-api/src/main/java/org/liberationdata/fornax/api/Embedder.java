package org.liberationdata.fornax.api;

import java.util.List;

/** A model that turns text into vectors ({@link Capability#EMBEDDING}). Thread-safe. */
public interface Embedder extends Model {

    /**
     * One normalised vector per text, in order.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for no texts, an empty one (it has no
     *         tokens) or one with a NUL in it
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server. The next call loads the model
     *         again, unless the device was lost ({@link ModelFailedException#deviceLost()})
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with something that isn't an embedding for
     *         each text
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    Embeddings embed(List<String> texts);
}
