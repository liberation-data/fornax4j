package org.fornax4j;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Reads a machine's memory: the system's, as its OS tells it, and its GPU's, as the GPU's kind tells it. The readers
 * for this machine are picked once, at start ({@link #thisMachine()}); what they read is read again each time, as an
 * unload frees what the system says it did and no more. {@link MemoryCheck} answers from these readings, and Fornax
 * Studio's GPU meter and the benchmarks show them.
 *
 * <ul>
 *   <li><b>Linux:</b> {@code /proc/meminfo}, ZFS's cache and the cgroup's limit; GPU memory from amdgpu's counters in
 *       sysfs, a card's own and what an APU (Strix Halo) may map. NVIDIA's isn't read yet.
 *   <li><b>macOS:</b> sysctl; the GPU has the system's memory. What is free there may read low, so being over it only
 *       has a notice; its memory-pressure level ({@link #pressure}), at warning or critical, refuses a load.
 *   <li><b>Elsewhere:</b> nothing is read, and the check says so.
 * </ul>
 */
public final class MemoryReader {
    private final SystemReader system;
    private final GpuReader gpu;

    MemoryReader(SystemReader system, GpuReader gpu) {
        this.system = system;
        this.gpu = gpu;
    }

    /** The readers for this machine, picked by its OS when first asked for. */
    public static MemoryReader thisMachine() { return ThisMachine.READER; }

    private static final class ThisMachine {
        static final MemoryReader READER = of(System.getProperty("os.name", ""), Path.of("/"));
    }

    /** A Linux machine's, with {@code /proc} and {@code /sys} under {@code root}: a test's copy of them, or a mount of a host's. */
    public static MemoryReader linux(Path root) { return new MemoryReader(new LinuxMemory(root), new AmdGpus(root)); }

    /** The readers for an OS by its name ({@code os.name}), Linux's under {@code root}. */
    static MemoryReader of(String os, Path root) {
        if (os.startsWith("Mac")) return new MemoryReader(new MacMemory(), GpuReader.UNIFIED);
        if (os.startsWith("Linux") || Files.exists(root.resolve("proc/meminfo"))) return linux(root);   // or another OS with Linux's /proc
        return new MemoryReader(SystemReader.UNKNOWN, GpuReader.UNKNOWN);
    }

    /** All the system memory the machine has, as its OS says (MemTotal, hw.memsize), limits aside; empty where it can't be read. */
    public OptionalLong installed() { return system.installed(); }

    /**
     * What of the system's memory this process may have: {@link #installed()}, held to a container's limit where there
     * is one (a cgroup's {@code memory.max}, as {@link LinuxMemory} reads it), so a server in a 16 GB container on a
     * 64 GB host has 16 GB. A pool's default floor and budget are worked out from it ({@link ModelPool#defaultFloorBytes},
     * {@link Budget}). Empty where the installed memory can't be read.
     */
    public OptionalLong allowed() {
        var installed = installed();
        if (installed.isEmpty()) return installed;
        long limit = system.read().map(r -> r.limited().total()).filter(t -> t > 0).orElse(Long.MAX_VALUE);
        return OptionalLong.of(Math.min(installed.getAsLong(), limit));
    }

    /**
     * What the GPUs may hold in all ({@link GpuReader#share}): a pool's default budget is held to it ({@link Budget});
     * empty where it, or the system's memory, can't be read.
     */
    public Optional<GpuShare> gpuShare() {
        var installed = installed();
        return installed.isEmpty() ? Optional.empty() : gpu.share(installed.getAsLong(), system);
    }

    /**
     * Each GPU's memory counters, where its driver gives them (amdgpu's, in sysfs): every process's use, not only this
     * one's. Empty elsewhere, as on a Mac, whose GPU has the system's memory.
     */
    public List<GpuCounters> gpus() { return gpu.counters(); }

    /**
     * What GPUs may hold: {@code bytes}, of the system's memory ({@code ofSystem}: a Mac, an APU) or of their own
     * (cards); {@code what} says where the figure came from, for a person to read.
     */
    public record GpuShare(long bytes, boolean ofSystem, String what) {}

    /**
     * A GPU's memory counters, in bytes, each null where the driver doesn't give it.
     * @param card its name, as in {@code /sys/class/drm} ({@code card1})
     * @param vramUsed of its own memory, what is used
     * @param vramTotal its own memory
     * @param gttUsed of the system's memory it maps (GTT), what is used: most of it on an APU
     * @param gttTotal the system's memory it may map
     */
    public record GpuCounters(String card, Long vramUsed, Long vramTotal, Long gttUsed, Long gttTotal) {}

    /**
     * The room for an engine, on the GPU or not, as trusted as the less trusted of the readers it came from; empty
     * where it can't be read.
     */
    Optional<Memory.Room> room(boolean onGpu) {
        var reading = system.read();
        if (reading.isEmpty()) return Optional.empty();
        var room = onGpu ? gpu.room(reading.get()) : Optional.of(reading.get().limited());
        var trust = onGpu ? system.trust().and(gpu.trust()) : system.trust();
        return room.map(r -> r.trusted(trust));
    }

    /**
     * How hard the OS says its memory is pressed now (macOS's pressure level), where it says; empty elsewhere, or where
     * it can't be read.
     */
    Optional<Memory.Pressure> pressure() { return system.pressure(); }

    @Override public String toString() { return "system " + system + ", GPU " + gpu; }
}
