package org.liberationdata.fornax;

import java.util.Optional;
import java.util.OptionalLong;

/** Made-up readers, so that what a test checks doesn't hang on this machine's memory. */
final class MadeUp {
    private MadeUp() {}

    /** A system reader that reads the same room every time, trusted as far as given; or nothing, for a null room. */
    record Ram(Memory.Room machine, Memory.Room limited, Memory.Trust trust) implements SystemReader {
        Ram(Memory.Room room, Memory.Trust trust) { this(room, room, trust); }

        @Override public Optional<Reading> read() { return Optional.ofNullable(machine).map(m -> new Reading(m, limited)); }

        @Override public OptionalLong installed() { return machine == null ? OptionalLong.empty() : OptionalLong.of(machine.total()); }
    }

    /** A machine with plenty of memory free, for a pool that goes over its budget without its floor in question. */
    static MemoryReader roomy() { return new MemoryReader(new Ram(new Memory.Room(1L << 50, 1L << 50), Memory.Trust.FIRM), GpuReader.UNKNOWN); }

    /** A small machine (a CI runner's): 16 GiB, 6 GiB of it free, so the default floor is 4 GiB. */
    static MemoryReader small() {
        return new MemoryReader(new Ram(new Memory.Room(6L << 30, 16L << 30), Memory.Trust.FIRM), GpuReader.UNKNOWN);
    }

    /** A machine whose GPU has the system's memory, with this room, read as firm. */
    static MemoryReader unified(Memory.Room room) { return new MemoryReader(new Ram(room, Memory.Trust.FIRM), GpuReader.UNIFIED); }
}
