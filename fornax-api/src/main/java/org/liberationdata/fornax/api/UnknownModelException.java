package org.liberationdata.fornax.api;

/**
 * A model name that names nothing here, or a model that isn't on disk where only one on disk will do: in-process, or a
 * Fornax4j Server's 404 ({@code model_not_found}). {@link Fornax#open(String)} throws it for a name no engine here or
 * server has, and {@link Fornax#load} and {@link Fornax#pin} for a model not downloaded, as they download nothing. An
 * {@link IllegalArgumentException}, as a model name that names nothing always was, so code catching that still does.
 * Not final: fornax-core's own {@code org.liberationdata.fornax.UnknownModelException}, which the in-process lookup
 * throws, is one.
 */
public class UnknownModelException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    public UnknownModelException(String message) { super(message); }

    /** With the failure that said so. */
    public UnknownModelException(String message, Throwable cause) { super(message, cause); }
}
