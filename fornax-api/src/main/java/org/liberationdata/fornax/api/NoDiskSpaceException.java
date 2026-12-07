package org.liberationdata.fornax.api;

/**
 * A model's download ({@link Fornax#download}) needs more disk than is free where models are kept, keeping the
 * reserve Fornax leaves free: a Fornax4j Server's 409 ({@code insufficient_disk}). Nothing was downloaded for it. Free
 * some space (evict a model) and download it again. An {@link IllegalStateException}, as the disk, not the call, is
 * why.
 */
public class NoDiskSpaceException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private final String model;

    /** @param model the model, by name; null where not known */
    public NoDiskSpaceException(String message, String model) {
        super(message);
        this.model = model;
    }

    /** The model, by name; null where not known. */
    public String model() { return model; }
}
