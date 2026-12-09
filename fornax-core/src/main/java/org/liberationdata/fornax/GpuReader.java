package org.liberationdata.fornax;

import java.util.List;
import java.util.Optional;

/**
 * Reads GPU memory, one implementation for each kind: {@link AmdGpus} (amdgpu's sysfs, on Linux), {@link #UNIFIED}
 * (the GPU's memory is the system's, as on a Mac), or {@link #UNKNOWN} (NVIDIA's, until NVML is read, and the rest).
 * {@link MemoryReader} picks one at start; a test gives a made-up one.
 */
interface GpuReader {
    /** The room for an engine on the GPU, from the system's, read each time; empty where it can't be told. */
    Optional<Memory.Room> room(SystemReader.Reading system);

    /** Each GPU's own counters, where its driver gives them: every process's use, not this one's. Empty elsewhere. */
    List<MemoryReader.GpuCounters> counters();

    /** How far {@link #room}'s free figure can be trusted, beside the system reader's own. */
    Memory.Trust trust();

    /**
     * What the GPUs may hold in all, for a pool's default budget ({@link Budget}), with the system's memory
     * {@code installed} as {@code system} reads it; empty where it can't be told.
     */
    default Optional<MemoryReader.GpuShare> share(long installed, SystemReader system) { return Optional.empty(); }

    /**
     * A GPU whose memory is the system's, with no limit of its own to read: a Mac's. What it can have is what this
     * process can. An AMD APU isn't one of these: its driver's limit (GTT) holds it, which {@link AmdGpus} reads.
     */
    GpuReader UNIFIED = new GpuReader() {
        @Override public Optional<Memory.Room> room(SystemReader.Reading system) { return Optional.of(system.limited()); }
        @Override public List<MemoryReader.GpuCounters> counters() { return List.of(); }
        @Override public Memory.Trust trust() { return Memory.Trust.FIRM; }

        /**
         * The limit the OS sets on what the GPU may wire down (macOS's {@code iogpu.wired_limit_mb}, where it was
         * raised), else Metal's own default, as its recommended working set is: about three quarters of the memory
         * over 36 GiB, two thirds at or under.
         */
        @Override public Optional<MemoryReader.GpuShare> share(long installed, SystemReader system) {
            var set = system.gpuLimit();
            if (set.isPresent()) return Optional.of(new MemoryReader.GpuShare(Math.min(installed, set.getAsLong()), true, "the GPU's wired-memory limit"));
            long share = installed > 36L << 30 ? installed / 4 * 3 : installed / 3 * 2;
            return Optional.of(new MemoryReader.GpuShare(share, true, "the GPU's share of it"));
        }

        @Override public String toString() { return "unified"; }
    };

    /** A GPU whose memory can't be read: an engine on it can't be checked. */
    GpuReader UNKNOWN = new GpuReader() {
        @Override public Optional<Memory.Room> room(SystemReader.Reading system) { return Optional.empty(); }
        @Override public List<MemoryReader.GpuCounters> counters() { return List.of(); }
        @Override public Memory.Trust trust() { return Memory.Trust.FIRM; }
        @Override public String toString() { return "unknown"; }
    };
}
