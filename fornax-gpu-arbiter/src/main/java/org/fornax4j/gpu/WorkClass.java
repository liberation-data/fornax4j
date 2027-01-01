package org.fornax4j.gpu;

/**
 * How urgent a piece of GPU work is, most urgent first: what a {@link GpuGate} schedules by. Live work (audio played or
 * heard as it happens) before interactive work (someone waits for the answer) before batch work (long jobs: images,
 * video, songs) before background work (nobody waits for it: an index built, a library tagged).
 */
public enum WorkClass {
    /** Never waits: audio played or heard as it happens. */
    LIVE,
    /** Never waits either, but live work goes first where it can: someone waits for the answer. */
    INTERACTIVE,
    /**
     * Long jobs: one at a time per device, parked between their steps while live or interactive work runs, with a
     * bound so they still advance.
     */
    BATCH,
    /**
     * Work nobody waits for: as batch work, but after it. It waits for the batch jobs queued before or after it, and
     * one already running parks at its next step for a batch job that comes, handing it the device's turn. It has no
     * bound: it stays parked as long as live or interactive work keeps coming.
     */
    BACKGROUND
}
