package org.liberationdata.fornax.api;

/**
 * A model that is there but can't be used as asked: a name of another kind (a speech model named for chat), a file
 * that isn't a GGUF, a model the engine won't run (an architecture it doesn't know, or a reranker where nothing
 * reranks), an encoder for another model to use (a text encoder that image and video models use). Its message names
 * the model and what to use instead, or what it is. In-process, or a Fornax4j Server's 400 on
 * {@code model}. An {@link IllegalArgumentException}, so a caller that only wants "bad input" still catches it as one,
 * and one that maps failures to fields can tell it from a fault in the request's other fields, which is a plain
 * {@code IllegalArgumentException}. Not final: fornax-core's own
 * {@code org.liberationdata.fornax.ModelRefusedException}, which the in-process lookup throws, is one.
 */
public class ModelRefusedException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    public ModelRefusedException(String message) { super(message); }

    /** With the refusal that said so. */
    public ModelRefusedException(String message, Throwable cause) { super(message, cause); }
}
