package org.liberationdata.fornax;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.function.Supplier;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * A Mac's memory; its GPU has the system's ({@link GpuReader#UNIFIED}). What Metal recommends a program keeps to (two
 * thirds or three quarters of it) isn't counted: it is advice, and a model may load past it.
 *
 * <p>What is free is what Activity Monitor calls available: free, inactive, speculative and purgeable pages, as
 * {@code vm_stat} lists them, from host_statistics64. Not {@code kern.memorystatus_level}, which counts what the
 * compressor could squeeze out of other programs as free too: a pool's floor held against that would let a load push
 * the machine into compressing. Of that, what is had without squeezing anyone ({@link Memory.Room#easily}) is the
 * unused, file-backed and purgeable pages, from sysctl.
 *
 * <p>It may still read low ({@link Memory.Trust#MAY_READ_LOW}): Metal maps a GGUF's pages without copying them, and
 * while a model's file is mapped they count as active, though they are given up when another program wants them.
 *
 * @param sysctl a value by its name, or null when it can't be read
 * @param vmStat this moment's page counts, or null when they can't be read
 */
record MacMemory(Function<String, Long> sysctl, Supplier<Pages> vmStat) implements SystemReader {
    /** This Mac's, through sysctlbyname and host_statistics64. */
    MacMemory() { this(Sysctl::read, HostStatistics::read); }

    /**
     * Page counts as {@code vm_stat} prints them: "Pages free" (host_statistics64's free count less the speculative
     * pages, which it lists apart), "Pages inactive", "Pages speculative" and "Pages purgeable".
     */
    record Pages(long free, long inactive, long speculative, long purgeable) {
        /** Activity Monitor's available memory, in pages. */
        long available() { return free + inactive + speculative + purgeable; }
    }

    @Override public Optional<Reading> read() {
        Long total = sysctl.apply("hw.memsize"), page = sysctl.apply("hw.pagesize");
        if (total == null || total <= 0 || page == null || page <= 0) return Optional.empty();
        Pages pages = vmStat.get();
        if (pages == null) return Optional.empty();
        long free = Math.min(total, pages.available() * page);
        Long unused = sysctl.apply("vm.page_free_count"), files = sysctl.apply("vm.page_pageable_external_count"),
                purgeable = sysctl.apply("vm.page_purgeable_count");
        // A Mac compresses other programs' memory: what is had without squeezing them may be less again.
        if (unused == null || files == null || purgeable == null) return Optional.of(new Reading(new Memory.Room(free, total)));
        return Optional.of(new Reading(new Memory.Room(free, total, Math.min(free, (unused + files + purgeable) * page))));
    }

    @Override public OptionalLong installed() {
        Long total = sysctl.apply("hw.memsize");
        return total == null || total <= 0 ? OptionalLong.empty() : OptionalLong.of(total);
    }

    @Override public Memory.Trust trust() { return Memory.Trust.MAY_READ_LOW; }

    /**
     * The page counts from host_statistics64's {@code vm_statistics64}, {@code ints} of whose 4-byte words the kernel
     * filled: a count past them reads as 0, as a line missing from {@code vm_stat} would, but without the free count
     * there is nothing. Unsigned 32-bit counts ({@code natural_t}), at their offsets in {@code <mach/vm_statistics.h>}.
     */
    static Pages pages(MemorySegment info, int ints) {
        if (ints < 1) return null;
        long free = count(info, ints, 0), inactive = count(info, ints, 8), purgeable = count(info, ints, 88),
                speculative = count(info, ints, 92);
        return new Pages(Math.max(0, free - speculative), inactive, speculative, purgeable);
    }

    private static long count(MemorySegment info, int ints, long offset) {
        return offset / 4 < ints ? Integer.toUnsignedLong(info.get(JAVA_INT, offset)) : 0;
    }

    /** macOS's host_statistics64, as {@code vm_stat} reads it. */
    private static final class HostStatistics {
        /** HOST_VM_INFO64, and HOST_VM_INFO64_COUNT: the size of {@code vm_statistics64} in 4-byte words. */
        private static final int HOST_VM_INFO64 = 4, INTS = 38;
        private static final MethodHandle STATISTICS = Linker.nativeLinker().defaultLookup().find("host_statistics64")
                .map(f -> Linker.nativeLinker().downcallHandle(f, FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS)))
                .orElse(null);
        /** mach_host_self(), asked once: each call adds a reference to the host port, which nothing would give back. */
        private static final int HOST = host();

        private static int host() {
            var self = Linker.nativeLinker().defaultLookup().find("mach_host_self")
                    .map(f -> Linker.nativeLinker().downcallHandle(f, FunctionDescriptor.of(JAVA_INT)));
            if (self.isEmpty()) return 0;
            try {
                return (int) self.get().invokeExact();
            } catch (Throwable e) {
                return 0;
            }
        }

        static Pages read() {
            if (STATISTICS == null || HOST == 0) return null;
            try (Arena a = Arena.ofConfined()) {
                MemorySegment info = a.allocate(INTS * 4L, 8), count = a.allocate(JAVA_INT);
                count.set(JAVA_INT, 0, INTS);
                int rc = (int) STATISTICS.invokeExact(HOST, HOST_VM_INFO64, info, count);
                if (rc != 0) return null;
                return pages(info, Math.min(INTS, count.get(JAVA_INT, 0)));
            } catch (Throwable e) {
                return null;
            }
        }
    }

    /** macOS's sysctlbyname. Not java.management, which the desktop app's runtime needn't have. */
    private static final class Sysctl {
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
