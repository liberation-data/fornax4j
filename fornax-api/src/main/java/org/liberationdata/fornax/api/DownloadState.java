package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * STAND-IN for fornax4j#489, which adds the listing's {@code state.error} to {@link ModelInfo}: this is the shape
 * proposed for it, so that Studio's server listing (fornax-studio#90) can be written against it. It is replaced by
 * #489's own when that merges.
 *
 * <p>Where a model's download stands, as a Fornax4j Server lists it: under way, or failed, with the server's stable
 * code ({@code hub_access_denied}, {@code insufficient_disk}, ...) and its words.
 *
 * @param errorCode the server's code for a failed download, else null
 * @param message   the server's words for a failed download, else null
 */
public record DownloadState(Status status, String errorCode, String message) {

    /** Under way, or failed: a model on disk with no download to say has none. */
    public enum Status { DOWNLOADING, FAILED }

    public DownloadState {
        Objects.requireNonNull(status, "status");
    }
}
