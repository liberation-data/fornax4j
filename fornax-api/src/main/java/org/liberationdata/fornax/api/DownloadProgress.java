package org.liberationdata.fornax.api;

/**
 * How far a model's download ({@link Fornax#download}) has got: the bytes it has of the bytes it needs, each -1 where
 * not known yet. Only the files still missing count: a model partly on disk starts where it was.
 *
 * @param id the model, as {@link Fornax#models} lists it
 */
public record DownloadProgress(String id, long downloadedBytes, long totalBytes) {

    /** How far it has got, from 0 to 1, or NaN where its size isn't known yet. */
    public double fraction() {
        if (totalBytes == 0) return 1.0;
        if (totalBytes < 0 || downloadedBytes < 0) return Double.NaN;
        return Math.clamp((double) downloadedBytes / totalBytes, 0.0, 1.0);
    }
}
