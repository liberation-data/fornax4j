package org.liberationdata.fornax.api;

/**
 * A load or pin asked for a context size ({@link Fornax#load(String, int)}, {@link Fornax#pin(String, int)}) for a
 * model loaded, or being loaded, with another. Nothing was changed: the model keeps the context it has, and the calls
 * running on it go on. A model's context is fixed while it is loaded (its KV cache is made for it), and reloading it
 * at another size would hold up, or cut off, the calls of every other client using it; so the caller who wants the
 * other size unloads it first ({@link Fornax#unload}), knowing that, and loads it again. In-process, or a Fornax4j
 * Server's 409 ({@code context_mismatch}). An {@link IllegalStateException}: the model's state, not the size, is why.
 */
public class ContextMismatchException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private final String model;
    private final int contextLength;

    /**
     * @param model         the model, by name
     * @param contextLength the context it is loaded with, in tokens
     */
    public ContextMismatchException(String message, String model, int contextLength) {
        super(message);
        this.model = model;
        this.contextLength = contextLength;
    }

    /** The model, by name; null from a server that didn't say. */
    public String model() { return model; }

    /** The context it is loaded with, in tokens (each slot's); -1 from a server that didn't say. */
    public int contextLength() { return contextLength; }
}
