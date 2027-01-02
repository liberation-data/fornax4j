package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Each kind of machine, from made-up readings to what the check does with them: Linux with a card of its own, Linux with
 * shared memory, a Mac, a machine that can't be read, and a container's limit. None reads this machine's memory.
 */
class MemoryReaderTest {
    @TempDir Path root;
    static final long GB = 1L << 30;
    final List<String> said = new ArrayList<>();

    void put(String file, Object text) throws IOException {
        Path p = root.resolve(file);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text.toString());
    }

    void card(int n, int format, long vramUsed, long vram, long gttUsed, long gtt) throws IOException {
        String d = "sys/class/drm/card" + n + "/device/";
        put(d + "mem_info_vram_used", vramUsed * GB);
        put(d + "mem_info_vram_total", vram * GB);
        put(d + "mem_info_gtt_used", gttUsed * GB);
        put(d + "mem_info_gtt_total", gtt * GB);
        Files.write(root.resolve(d + "gpu_metrics"), new byte[] {8, 1, (byte) format, 0});
    }

    /** A system reader that reads this much, all of it this process's. */
    static SystemReader ram(long free, long total) { return new MadeUp.Ram(new Memory.Room(free * GB, total * GB), Memory.Trust.FIRM); }

    /** The check of a load that needs at least this much on the GPU, through the reader. */
    void load(MemoryReader reader, long atLeast, long likely) {
        MemoryCheck.check("m.gguf", new Memory.Need(atLeast * GB, likely * GB, likely * GB), new MemoryCheck.Parts("the parts", 0),
                reader.room(true), said::add);
    }

    @Test void linuxWithACardOfItsOwn() throws IOException {
        card(0, 1, 4, 16, 0, 32);
        var reader = new MemoryReader(ram(30, 64), new AmdGpus(root));
        var room = reader.room(true).orElseThrow();
        assertEquals(new Memory.Room(42 * GB, 80 * GB, 42 * GB, false, new Memory.Vram(12 * GB, 16 * GB, 12 * GB, true)), room);
        assertEquals(Memory.Trust.FIRM, room.trust());
        assertEquals(new Memory.Room(30 * GB, 64 * GB), reader.room(false).orElseThrow());   // on the CPU, the system's alone
        load(reader, 10, 20);
        assertTrue(said.get(0).startsWith("m.gguf may not fit on the graphics card"), said.get(0));
        assertThrows(NotEnoughMemoryException.class, () -> load(reader, 43, 43));
        assertThrows(ModelTooLargeException.class, () -> load(reader, 81, 81));
    }

    @Test void linuxWithSharedMemory() throws IOException {
        card(0, 3, 1, 2, 10, 96);   // Strix Halo: 2 GB of its own, and up to 96 GB of the system's 128
        var reader = new MemoryReader(ram(110, 128), new AmdGpus(root));
        var room = reader.room(true).orElseThrow();
        assertEquals(new Memory.Room(1 * GB + 86 * GB, 2 * GB + 96 * GB, 87 * GB), room);   // held to the driver's limit
        load(reader, 40, 40);
        assertEquals(List.of(), said);
        assertThrows(NotEnoughMemoryException.class, () -> load(reader, 88, 88));
        assertThrows(ModelTooLargeException.class, () -> load(reader, 99, 99));
    }

    /** moon's sysctls, 2026-11-30: 16 GB, 58% of it free. */
    static final Map<String, Long> MOON = Map.of("hw.memsize", 17179869184L, "kern.memorystatus_level", 58L, "hw.pagesize", 16384L,
            "vm.page_free_count", 3878L, "vm.page_pageable_external_count", 220619L, "vm.page_purgeable_count", 13L);

    @Test void aMac() {
        var reader = new MemoryReader(new MacMemory(MOON::get), GpuReader.UNIFIED);
        var room = reader.room(true).orElseThrow();
        assertEquals(Memory.Trust.MAY_READ_LOW, room.trust());
        assertEquals(reader.room(false), reader.room(true));   // the GPU's memory is the system's
        assertEquals(OptionalLong.of(17179869184L), reader.installed());
        assertEquals(List.of(), reader.gpus());
        long free = 17179869184L / 100 * 58;
        assertEquals(free, room.free());
        load(reader, free / GB + 1, free / GB + 1);   // more than is free now: a notice, and it loads
        assertEquals(1, said.size());
        assertTrue(said.get(0).contains("reads as free now, but that may read low while"), said.get(0));
        assertThrows(ModelTooLargeException.class, () -> load(reader, 17, 17));   // more than the Mac has
    }

    /**
     * A Mac's memory pressure, {@code kern.memorystatus_vm_pressure_level}: 1 normal, 2 warning, 4 critical, of which
     * warning and critical refuse a load (#1441); nothing where it can't be read or reads something else. Linux's reader
     * and one that can't read anything say none.
     */
    @Test void aMacsPressureLevel() throws IOException {
        var said = new java.util.HashMap<Long, Optional<Memory.Pressure>>();
        for (long level : new long[] {1, 2, 4, 0, 3, (1L << 32) + 2}) {
            var sysctl = new java.util.HashMap<>(MOON);
            sysctl.put("kern.memorystatus_vm_pressure_level", level);
            said.put(level, new MemoryReader(new MacMemory(sysctl::get), GpuReader.UNIFIED).pressure());
        }
        assertEquals(Map.of(1L, Optional.of(Memory.Pressure.NORMAL), 2L, Optional.of(Memory.Pressure.WARNING),
                4L, Optional.of(Memory.Pressure.CRITICAL), 0L, Optional.empty(), 3L, Optional.empty(),
                (1L << 32) + 2, Optional.empty()), said);   // not 2 cut to an int
        assertEquals(Optional.empty(), new MemoryReader(new MacMemory(MOON::get), GpuReader.UNIFIED).pressure());
        assertTrue(Memory.Pressure.WARNING.refuses() && Memory.Pressure.CRITICAL.refuses());
        assertFalse(Memory.Pressure.NORMAL.refuses());

        put("proc/meminfo", "MemTotal: 67108864 kB\nMemAvailable: 33554432 kB\n");
        assertEquals(Optional.empty(), MemoryReader.linux(root).pressure());
        assertEquals(Optional.empty(), new MemoryReader(SystemReader.UNKNOWN, GpuReader.UNKNOWN).pressure());
    }

    @Test void aMachineThatCantBeRead() {
        var reader = new MemoryReader(SystemReader.UNKNOWN, GpuReader.UNKNOWN);
        assertEquals(Optional.empty(), reader.room(true));
        assertEquals(Optional.empty(), reader.room(false));
        assertEquals(OptionalLong.empty(), reader.installed());
        load(reader, 1000, 1000);
        assertTrue(said.get(0).startsWith("couldn't check whether m.gguf fits"), said.get(0));
        assertEquals(OptionalLong.empty(), MemoryCheck.most(reader));
    }

    /** The tests' JVMs don't read this Mac's pressure, so that no test hangs on it; all else it reads as given. */
    @Test void theTestsDontReadThisMacsPressure() {
        assumeTrue(Boolean.getBoolean(MacMemory.IGNORE_PRESSURE), "set by Gradle's test tasks, not by an IDE's run");
        var sysctl = new java.util.HashMap<>(MOON);
        sysctl.put("kern.memorystatus_vm_pressure_level", 4L);
        var reader = new MacMemory(MacMemory.thisMacs(sysctl::get));
        assertEquals(Optional.empty(), reader.pressure());
        assertEquals(new MacMemory(sysctl::get).read(), reader.read());
    }

    /**
     * On a Mac, its reader reads the pressure level through sysctlbyname, a 4-byte value: one of the three it has. This
     * Mac's memory is only read, never changed.
     */
    @Test void aMacsReaderReadsItsPressure() {
        assumeTrue(System.getProperty("os.name").startsWith("Mac"));
        assertTrue(new MacMemory(MacMemory.Sysctl::read).pressure().isPresent());   // the tests' own default reads none
    }

    /** A Mac's reader where sysctlbyname can't be called (any machine but a Mac): it reads nothing, and refuses nothing. */
    @Test void aMacsReaderWithoutSysctlReadsNothing() {
        assumeFalse(System.getProperty("os.name").startsWith("Mac"));
        var reader = MemoryReader.of("Mac OS X", root);
        assertEquals(Optional.empty(), reader.room(true));
        assertEquals(OptionalLong.empty(), reader.installed());
        load(reader, 1000, 1000);
        assertTrue(said.get(0).startsWith("couldn't check whether m.gguf fits"), said.get(0));
        assertEquals(OptionalLong.empty(), MemoryCheck.most(reader));
    }

    /** A GPU that can't be read beside a system that can: the GPU's load is unknown, and the CPU's is checked. */
    @Test void aGpuThatCantBeRead() {
        var reader = new MemoryReader(ram(30, 64), GpuReader.UNKNOWN);
        assertEquals(Optional.empty(), reader.room(true));
        assertEquals(new Memory.Room(30 * GB, 64 * GB), reader.room(false).orElseThrow());
        assertEquals(OptionalLong.empty(), MemoryCheck.most(reader));   // what a GPU beside it has isn't known
    }

    @Test void aContainersLimit() throws IOException {
        put("proc/meminfo", "MemTotal: " + 64 * GB / 1024 + " kB\nMemAvailable: " + 60 * GB / 1024 + " kB\n");
        put("proc/self/cgroup", "0::/\n");
        put("sys/fs/cgroup/memory.max", 10 * GB);
        put("sys/fs/cgroup/memory.current", 2 * GB);
        var reader = new MemoryReader(new LinuxMemory(root), GpuReader.UNKNOWN);
        assertEquals(new Memory.Room(8 * GB, 10 * GB), reader.room(false).orElseThrow());
        assertEquals(OptionalLong.of(64 * GB), reader.installed());   // the machine's, limits aside
        var cpu = reader.room(false);
        assertThrows(NotEnoughMemoryException.class, () -> MemoryCheck.check("m.gguf", new Memory.Need(9 * GB, 9 * GB),
                new MemoryCheck.Parts("the parts", 0), cpu, said::add));
        // on a GPU that has the system's memory, what it maps needn't be charged to the limit: only a notice
        card(0, 3, 0, 4, 0, 60);
        var apu = MemoryReader.linux(root);
        assertEquals(new Memory.Room(64 * GB, 64 * GB, 12 * GB, true), apu.room(true).orElseThrow());
        load(apu, 30, 30);
        assertTrue(said.get(0).contains("going by this process's memory limit"), said.get(0));
        assertEquals(OptionalLong.of(64 * GB), MemoryCheck.most(apu));
    }

    @Test void theWeakerTrustOfTheTwoReadersHolds() {
        GpuReader low = new GpuReader() {
            @Override public Optional<Memory.Room> room(SystemReader.Reading system) { return Optional.of(system.limited()); }
            @Override public List<MemoryReader.GpuCounters> counters() { return List.of(); }
            @Override public Memory.Trust trust() { return Memory.Trust.MAY_READ_LOW; }
        };
        var reader = new MemoryReader(ram(30, 64), low);
        assertEquals(Memory.Trust.MAY_READ_LOW, reader.room(true).orElseThrow().trust());
        assertEquals(Memory.Trust.FIRM, reader.room(false).orElseThrow().trust());   // the GPU's doubt isn't the CPU's
        assertEquals(Memory.Trust.MAY_READ_LOW, Memory.Trust.FIRM.and(Memory.Trust.MAY_READ_LOW));
        assertEquals(Memory.Trust.MAY_READ_LOW, Memory.Trust.MAY_READ_LOW.and(Memory.Trust.FIRM));
        assertEquals(Memory.Trust.FIRM, Memory.Trust.FIRM.and(Memory.Trust.FIRM));
    }

    // ---- picked at start ----

    @Test void eachOsHasItsReaders() throws IOException {
        var mac = MemoryReader.of("Mac OS X", root);
        assertEquals("system MacMemory", mac.toString().replaceAll("\\[.*", ""));
        assertTrue(mac.toString().endsWith("GPU unified"), mac.toString());
        assertEquals(MemoryReader.linux(root).toString(), MemoryReader.of("Linux", root).toString());
        assertTrue(MemoryReader.of("Linux", root).toString().contains("AmdGpus"));
        assertEquals("system unknown, GPU unknown", MemoryReader.of("Windows 11", root).toString());
        assertEquals("system unknown, GPU unknown", MemoryReader.of("FreeBSD", root).toString());
        put("proc/meminfo", "MemTotal: 1 kB\n");   // another OS with Linux's /proc is read as Linux, as it was
        assertTrue(MemoryReader.of("FreeBSD", root).toString().contains("LinuxMemory"));
    }

    @Test void thisMachinesIsPickedOnce() { assertSame(MemoryReader.thisMachine(), MemoryReader.thisMachine()); }

    // ---- what the meters show ----

    @Test void eachGpusCountersInOrderWithWhatIsMissingNull() throws IOException {
        card(1, 3, 1, 2, 3, 4);
        card(0, 1, 5, 6, 7, 8);
        put("sys/class/drm/card2/device/mem_info_gtt_used", "9");          // one counter of four
        put("sys/class/drm/card2/device/mem_info_vram_used", "busy");
        Files.createDirectories(root.resolve("sys/class/drm/card3/device"));  // no counters: not amdgpu's
        put("sys/class/drm/card0-HDMI-A-1/status", "connected");             // a connector is no card
        var gpus = MemoryReader.linux(root).gpus();
        assertEquals(List.of(new MemoryReader.GpuCounters("card0", 5 * GB, 6 * GB, 7 * GB, 8 * GB),
                new MemoryReader.GpuCounters("card1", 1 * GB, 2 * GB, 3 * GB, 4 * GB),
                new MemoryReader.GpuCounters("card2", null, null, 9L, null)), gpus);
    }

    /** A card without counters (an NVIDIA one) makes the GPU's room unknown, though another's counters are shown. */
    @Test void aCardWithoutCountersIsShownWithoutAndLeavesTheRoomUnknown() throws IOException {
        card(0, 3, 0, 4, 0, 60);
        Files.createDirectories(root.resolve("sys/class/drm/card1/device"));
        var reader = new MemoryReader(ram(30, 64), new AmdGpus(root));
        assertEquals(1, reader.gpus().size());
        assertEquals(Optional.empty(), reader.room(true));
    }

    @Test void noDrmIsNoGpus() { assertEquals(List.of(), MemoryReader.linux(root).gpus()); }

    @Test void whatIsInstalledWithoutTheRest() throws IOException {
        assertEquals(OptionalLong.empty(), MemoryReader.linux(root).installed());
        put("proc/meminfo", "MemTotal:       127386092 kB\nMemFree: 1 kB\n");   // no MemAvailable: no room, but the total
        assertEquals(OptionalLong.of(127386092L * 1024), MemoryReader.linux(root).installed());
        assertEquals(Optional.empty(), MemoryReader.linux(root).room(false));
        assertEquals(OptionalLong.of(17179869184L), new MacMemory(Map.of("hw.memsize", 17179869184L)::get).installed());
        assertEquals(OptionalLong.empty(), new MacMemory(Map.of("hw.memsize", 0L)::get).installed());
        assertEquals(OptionalLong.empty(), new MacMemory(name -> null).installed());
    }
}
