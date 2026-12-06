package org.liberationdata.fornax.api.internal;

import org.liberationdata.fornax.api.NoDiskSpaceException;
import org.liberationdata.fornax.api.UnknownModelException;

/**
 * What a failed download ({@link org.liberationdata.fornax.api.Fornax#download}) fails with, from the code a Fornax4j
 * Server gives it (its refusal's, or its listing's {@code state.error.code}), which the in-process side names the same
 * way: one mapping, so a download fails alike in-process and from a server.
 */
public final class DownloadFailures {
    private DownloadFailures() {}

    /** The code of a disk without room for the download. */
    public static final String INSUFFICIENT_DISK = "insufficient_disk";
    /** The code of a file the Hub hasn't. */
    public static final String MODEL_NOT_FOUND = "model_not_found";

    /**
     * {@link NoDiskSpaceException} for {@value #INSUFFICIENT_DISK}, {@link UnknownModelException} for
     * {@value #MODEL_NOT_FOUND}, else an {@link IllegalStateException} with the message and code.
     */
    public static RuntimeException of(String code, String message, String model) {
        if (INSUFFICIENT_DISK.equals(code)) return new NoDiskSpaceException(message, model);
        if (MODEL_NOT_FOUND.equals(code)) return new UnknownModelException(message);
        return new IllegalStateException(code == null ? message : message + " (" + code + ")");
    }
}
