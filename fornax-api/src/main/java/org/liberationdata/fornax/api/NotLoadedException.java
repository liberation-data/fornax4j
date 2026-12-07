package org.liberationdata.fornax.api;

/**
 * A call named a model that isn't loaded, where models load only when told to: a Fornax4j Server started with
 * {@code --load explicit}, whose 409 ({@code model_not_loaded}) this is. Nothing was loaded for it. Load it first
 * ({@link Fornax#load} or {@link Fornax#pin}) and call again. An {@link IllegalStateException}, as the server's state,
 * not the call, is why.
 */
public class NotLoadedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private final String model;
    private final long sizeBytes;

    /**
     * @param model     the model, by name
     * @param sizeBytes what loading it takes of the memory budget (the resident bytes it will have)
     */
    public NotLoadedException(String message, String model, long sizeBytes) {
        super(message);
        this.model = model;
        this.sizeBytes = sizeBytes;
    }

    /** The model, by name; null from a server that didn't say. */
    public String model() { return model; }

    /** What loading it takes of the memory budget, for a caller weighing whether to; 0 from a server that didn't say. */
    public long sizeBytes() { return sizeBytes; }
}
