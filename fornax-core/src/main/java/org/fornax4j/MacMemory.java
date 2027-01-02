package org.fornax4j;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * A Mac's memory, from its sysctls; its GPU has the system's ({@link GpuReader#UNIFIED}). What Metal recommends a
 * program keeps to (two thirds or three quarters of it) isn't counted: it is advice, and a model may load past it.
 *
 * <p>What is free may read low ({@link Memory.Trust#MAY_READ_LOW}): Metal maps a GGUF's pages without copying them, and
 * while a model's file is mapped they count as in use, though they are given up when another program wants them.
 * Its pressure level ({@link #pressure}) doesn't: while it is at warning or critical, no load is let in (#1441).
 *
 * @param sysctl a value by its name, or null when it can't be read
 */
record MacMemory(Function<String, Long> sysctl) implements SystemReader {
    /** This Mac's, through sysctlbyname. */
    MacMemory() { this(thisMacs(Sysctl::read)); }

    /**
     * The system property Gradle's test tasks set so that this Mac's pressure isn't read: the tests' pools load made-up
     * models, which must not be refused for what else the machine is doing. A made-up Mac's sysctls are read as given.
     */
    static final String IGNORE_PRESSURE = "fornax.test.ignoreMemoryPressure";
    private static final String PRESSURE_LEVEL = "kern.memorystatus_vm_pressure_level";

    /** This Mac's sysctls: {@code sysctl}'s, without the pressure level where {@link #IGNORE_PRESSURE} is set. */
    static Function<String, Long> thisMacs(Function<String, Long> sysctl) {
        if (!Boolean.getBoolean(IGNORE_PRESSURE)) return sysctl;
        return name -> name.equals(PRESSURE_LEVEL) ? null : sysctl.apply(name);
    }

    @Override public Optional<Reading> read() {
        Long total = sysctl.apply("hw.memsize"), level = sysctl.apply("kern.memorystatus_level"), page = sysctl.apply("hw.pagesize");
        Long unused = sysctl.apply("vm.page_free_count"), files = sysctl.apply("vm.page_pageable_external_count"),
                purgeable = sysctl.apply("vm.page_purgeable_count");
        // the level: the percentage that isn't wired down or holding what has been compressed. It is macOS's own
        // memory-pressure figure, the one the OS goes by when it kills processes, so it answers whether a load will get
        // us killed. The pages counted "available" (free, inactive, speculative and purgeable) leave the compressor
        // out, and would refuse loads the machine handles fine: on two Macs they read about half the level.
        if (total == null || total <= 0 || level == null || level < 0 || level > 100) return Optional.empty();
        long free = total / 100 * level;
        // A Mac compresses other programs' memory: much more is free than is had without squeezing them.
        if (page == null || unused == null || files == null || purgeable == null) return Optional.of(new Reading(new Memory.Room(free, total)));
        return Optional.of(new Reading(new Memory.Room(free, total, Math.min(free, (unused + files + purgeable) * page))));
    }

    @Override public OptionalLong installed() {
        Long total = sysctl.apply("hw.memsize");
        return total == null || total <= 0 ? OptionalLong.empty() : OptionalLong.of(total);
    }

    /** {@code iogpu.wired_limit_mb}, where it was set: 0, its default, leaves Metal's own share. */
    @Override public OptionalLong gpuLimit() {
        Long mb = sysctl.apply("iogpu.wired_limit_mb");
        return mb == null || mb <= 0 ? OptionalLong.empty() : OptionalLong.of(mb << 20);
    }

    /**
     * {@code kern.memorystatus_vm_pressure_level}: 1 normal, 2 warning, 4 critical, as macOS's own memory-pressure
     * notices go by. Unlike the level, it doesn't drop while a model's file is mapped: those pages are given up without
     * pressure. Empty where it can't be read, or reads something else.
     */
    @Override public Optional<Memory.Pressure> pressure() {
        Long level = sysctl.apply(PRESSURE_LEVEL);
        if (level == null || level != level.intValue()) return Optional.empty();
        return switch (level.intValue()) {
            case 1 -> Optional.of(Memory.Pressure.NORMAL);
            case 2 -> Optional.of(Memory.Pressure.WARNING);
            case 4 -> Optional.of(Memory.Pressure.CRITICAL);
            default -> Optional.empty();
        };
    }

    @Override public Memory.Trust trust() { return Memory.Trust.MAY_READ_LOW; }

    /** macOS's sysctlbyname. Not java.management, which the desktop app's runtime needn't have. */
    static final class Sysctl {
        private static final MethodHandle BY_NAME = Linker.nativeLinker().defaultLookup().find("sysctlbyname")
                .map(f -> Linker.nativeLinker().downcallHandle(f, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG)))
                .orElse(null);

        static Long read(String name) {
            if (BY_NAME == null) return null;
            try (Arena a = Arena.ofConfined()) {
                MemorySegment value = a.allocate(JAVA_LONG), size = a.allocate(JAVA_LONG);
                size.set(JAVA_LONG, 0, 8);
                int rc = (int) BY_NAME.invokeExact(NativeLibrary.cString(a, name), value, size, MemorySegment.NULL, 0L);
                if (rc != 0) return null;
                return switch ((int) size.get(JAVA_LONG, 0)) {
                    case 4 -> (long) value.get(JAVA_INT, 0);
                    case 8 -> value.get(JAVA_LONG, 0);
                    default -> null;
                };
            } catch (Throwable e) {
                return null;
            }
        }
    }
}
