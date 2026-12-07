package org.liberationdata.fornax;

/**
 * A model name that names nothing here: not a catalogue alias, reference or path, one this process doesn't serve, or
 * a reference the Hub doesn't have. {@link LocalModels} throws it, so the server (a 404) and the engine providers of
 * #324 (no such model) can tell it from a bad request about a model that is there, which is a plain
 * {@link IllegalArgumentException}; a caller that only wants "bad input" still catches it as one. A fornax-api
 * {@link org.liberationdata.fornax.api.UnknownModelException}, so that fornax-api's callers get the same type
 * in-process as from a server's 404.
 */
public class UnknownModelException extends org.liberationdata.fornax.api.UnknownModelException {
    private static final long serialVersionUID = 1L;

    public UnknownModelException(String message) { super(message); }

    /** With the failure that said so: the Hub's, for a reference it doesn't have. */
    public UnknownModelException(String message, Throwable cause) { super(message, cause); }
}
