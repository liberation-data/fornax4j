package org.liberationdata.fornax.api;

import java.util.List;

/**
 * A model that scores documents against a query ({@link Capability#RERANK}): a reranker GGUF (Qwen3-Reranker, BGE's),
 * which reads the query with each document and says how well it answers it. Thread-safe.
 */
public interface Reranker extends Model {

    /**
     * Each document's score against the query, best first ({@link Ranking#scores}). An empty document is scored: its
     * pair with the query has tokens to read.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for a blank query, one of more than 32768
     *         characters or with a NUL in it, no documents, more than 1000 (split them), or one with a NUL in it; and,
     *         once the model is loaded, for a query or a pair longer than the model's context
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server. The next call loads the model
     *         again, unless the device was lost ({@link ModelFailedException#deviceLost()})
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with other than one score for each document
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    Ranking rerank(String query, List<String> documents);
}
