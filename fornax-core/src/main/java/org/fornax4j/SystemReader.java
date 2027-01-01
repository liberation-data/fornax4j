package org.fornax4j;

import java.util.Optional;
import java.util.OptionalLong;

/**
 * Reads the system's memory, one implementation for each way an OS tells it: {@link LinuxMemory}, {@link MacMemory},
 * or {@link #UNKNOWN}. {@link MemoryReader} picks one at start; a test gives a made-up one.
 */
interface SystemReader {
    /** The room for an engine on the CPU, read each time: what was freed is what the system says was. Empty when unread. */
    Optional<Reading> read();

    /** All the memory the machine has, limits aside, as its OS gives it; empty when unread. */
    OptionalLong installed();

    /**
     * The most of the system's memory a GPU that shares it may have, where the OS sets a limit of its own (macOS's
     * {@code iogpu.wired_limit_mb}, once raised from its default of 0); empty where it doesn't, or it can't be read.
     */
    default OptionalLong gpuLimit() { return OptionalLong.empty(); }

    /**
     * How hard the OS says its memory is pressed, read each time, where it says (macOS); empty where it doesn't, or it
     * can't be read. A load is refused while it is at warning or past it ({@link Memory.Pressure#refuses}).
     */
    default Optional<Memory.Pressure> pressure() { return Optional.empty(); }

    /** How far {@link Reading}'s free figures can be trusted. */
    Memory.Trust trust();

    /**
     * The system's memory: the machine's, and what of it this process may have (a container's limit). A GPU reader
     * needs both, as what a GPU maps needn't be charged to the limit.
     */
    record Reading(Memory.Room machine, Memory.Room limited) {
        Reading(Memory.Room unlimited) { this(unlimited, unlimited); }
    }

    /** Where the system's memory can't be read (Windows, the BSDs): every answer is that it isn't known. */
    SystemReader UNKNOWN = new SystemReader() {
        @Override public Optional<Reading> read() { return Optional.empty(); }
        @Override public OptionalLong installed() { return OptionalLong.empty(); }
        @Override public Memory.Trust trust() { return Memory.Trust.FIRM; }
        @Override public String toString() { return "unknown"; }
    };
}
