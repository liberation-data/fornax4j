package org.fornax4j.internal;

import java.time.Duration;

/**
 * About how long a model of a size takes to load where none has been timed yet: what a server's startup bar weighs each
 * load by ({@code fornax server --progress-file}), and what a load's report says ({@code LoadReport#expectedLoad})
 * until the pool has timed the model's own loads ({@code ModelPool.Churn#expectedLoad}). One estimate, so the two agree.
 *
 * <p>Measured on a Ryzen AI Max+ 395 (Radeon 8060S, Vulkan, NVMe), three starts each, the files in the page cache:
 * loading Qwen3 0.6B (0.64 GB) took 0.4 to 0.8 s and Qwen3 4B (2.5 GB) 0.8 to 1.8 s, which 0.4 s plus 0.3 s a GB fits.
 * Files not in the page cache take longer: their disk's read speed decides.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class LoadEstimate {
    private LoadEstimate() {}

    /** The seconds every load takes, whatever its size. */
    public static final double SECONDS = 0.4;

    /** The seconds each GB (10^9 bytes) adds. */
    public static final double SECONDS_PER_GB = 0.3;

    /** The seconds a model of {@code bytes} is expected to take to load; a size below 0 as 0. */
    public static double seconds(long bytes) { return SECONDS + SECONDS_PER_GB * Math.max(0, bytes) / 1e9; }

    /** {@link #seconds}, as a time, to the millisecond. */
    public static Duration of(long bytes) { return Duration.ofMillis(Math.round(seconds(bytes) * 1000)); }
}
