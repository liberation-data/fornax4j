package org.liberationdata.fornax.api;

/**
 * A model's download ({@link Fornax#download}) was refused by Hugging Face: its repo is gated or private, and the
 * access the downloader has (on a Fornax4j Server, the server's own) can't read it; or the downloader's token was
 * refused, or has a character no HTTP header can carry, so it couldn't be sent. A Fornax4j Server's
 * {@code hub_access_denied}. Nothing was downloaded for it. Whoever runs the downloader gives it access that can read
 * the repo (its terms accepted on Hugging Face), or installs the model there themselves. An
 * {@link IllegalStateException}, as the downloader's access, not the call, is why.
 */
public class HubAccessDeniedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private final String model;

    /** @param model the model, by name; null where not known */
    public HubAccessDeniedException(String message, String model) {
        super(message);
        this.model = model;
    }

    /** The model, by name; null where not known. */
    public String model() { return model; }
}
