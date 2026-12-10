package org.liberationdata.fornax.hub;

/**
 * An interrupted download in the Hugging Face cache, as {@link FornaxHub#partials} finds it from Fornax's own
 * {@code .pending} note: a pull of it resumes where it stopped, and {@link FornaxHub#discardPartial(String, String)}
 * deletes it.
 *
 * @param repo        the repo it is from ({@code "org/name"})
 * @param path        the file's path in the repo
 * @param etag        its blob's name (the sha256 of its contents, for an LFS file)
 * @param bytesSoFar  the size of what has arrived, when it was looked at: a download under way grows meanwhile
 * @param size        the file's whole size, as the Hub gave it
 * @param downloading whether a pull (in this process or another) is downloading it now; one that is can't be discarded
 */
public record PartialDownload(String repo, String path, String etag, long bytesSoFar, long size, boolean downloading) {}
