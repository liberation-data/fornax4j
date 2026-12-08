package org.liberationdata.fornax.api;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * A model's download under way ({@link Fornax#download}), in-process or on a Fornax4j Server: its {@link #result} once
 * it is on disk, and a way to {@link #cancel} it.
 */
public final class Download {
    private final String id;
    private final CompletableFuture<ModelInfo> result;
    private final Runnable cancel;

    /**
     * For the providers: {@code cancel} stops the download and deletes its partial files, then fails {@code result}
     * with a {@link java.util.concurrent.CancellationException}.
     */
    public Download(String id, CompletableFuture<ModelInfo> result, Runnable cancel) {
        this.id = Objects.requireNonNull(id, "id");
        this.result = Objects.requireNonNull(result, "result");
        this.cancel = Objects.requireNonNull(cancel, "cancel");
    }

    /** A download of a model on disk already: done, with nothing downloaded. */
    public static Download done(ModelInfo model) {
        return new Download(model.id(), CompletableFuture.completedFuture(model), () -> {});
    }

    /** The model, as {@link Fornax#models} lists it. */
    public String id() { return id; }

    /**
     * The model as {@link Fornax#models} lists it once it is on disk (not loaded: {@link Fornax#load} loads it). Fails
     * with a {@link NoDiskSpaceException} if the disk filled meanwhile, an {@link UnknownModelException} for a file the
     * Hub hasn't, a {@link HubAccessDeniedException} for a repo the Hub won't give the downloader, a
     * {@link ServerRefusedException} for a Fornax4j Server that refuses the key meanwhile (one revoked), a
     * {@link ServerUnreachableException} for one lost meanwhile, a {@link ServerFailedException} for one that fails
     * while asked after it (one lost for a moment, or a proxy's 502, 503 or 504, is asked again for some 15 seconds
     * first), an {@link UnexpectedReplyException} for one that answers with something that isn't a
     * model, a {@link java.util.concurrent.CancellationException} once cancelled, else an
     * {@link IllegalStateException} that says what the Hub or the disk refused.
     */
    public CompletableFuture<ModelInfo> result() { return result; }

    /**
     * Stops the download, whoever started it (another call, or another client of the same server, downloading the same
     * model joins one download), and deletes its partial files. Cancelling one that is done does nothing.
     */
    public void cancel() {
        if (!result.isDone()) cancel.run();
    }
}
