package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryTest {
    @TempDir Path root;
    static final long GB = 1L << 30;

    void put(String file, Object text) throws IOException {
        Path p = root.resolve(file);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text.toString());
    }

    void system(long available, long total) throws IOException {
        put("proc/meminfo", "MemTotal:       " + total * GB / 1024 + " kB\nMemFree:  1 kB\nMemAvailable:   " + available * GB / 1024 + " kB\n");
    }

    void card(int n, int format, long vramUsed, long vram, long gttUsed, long gtt) throws IOException {
        String d = "sys/class/drm/card" + n + "/device/";
        put(d + "mem_info_vram_used", vramUsed * GB + "\n");
        put(d + "mem_info_vram_total", vram * GB + "\n");
        put(d + "mem_info_gtt_used", gttUsed * GB + "\n");
        put(d + "mem_info_gtt_total", gtt * GB + "\n");
        if (format >= 0) Files.write(root.resolve(d + "gpu_metrics"), new byte[] {8, 1, (byte) format, 0, 99});
    }

    void room(long free, long total, boolean gpu) { assertEquals(Optional.of(new Memory.Room(free * GB, total * GB)), sum(MemoryReader.linux(root).room(gpu))); }

    /** The room without what of it is graphics memory. */
    static Optional<Memory.Room> sum(Optional<Memory.Room> room) { return room.map(r -> new Memory.Room(r.free(), r.total(), r.easily(), r.limited())); }

    /** A Mac's room, from these sysctls and {@link #MOON_PAGES}. */
    static Optional<Memory.Room> mac(java.util.function.Function<String, Long> sysctl) {
        return new MacMemory(sysctl, () -> MOON_PAGES).read().map(SystemReader.Reading::limited);
    }

    Memory.Room gpuRoom() { return MemoryReader.linux(root).room(true).orElseThrow(); }

    static Memory.Answer answer(double atLeast, double likely, double onGpu, Memory.Room room) {
        return Memory.answer(new Memory.Need((long) (atLeast * GB), (long) (likely * GB), (long) (onGpu * GB)), Optional.of(room));
    }

    static Memory.Answer answer(long atLeast, long likely, long free, long total) {
        return Memory.answer(new Memory.Need(atLeast * GB, likely * GB), Optional.of(new Memory.Room(free * GB, total * GB)));
    }

    @Test void eachAnswerAtItsEdge() {
        assertEquals(Memory.Answer.NEVER, answer(65, 65, 60, 64));
        assertEquals(Memory.Answer.NOT_NOW, answer(64, 64, 60, 64));
        assertEquals(Memory.Answer.NOT_NOW, answer(61, 61, 60, 64));
        assertEquals(Memory.Answer.JUST, answer(60, 60, 60, 64));
        assertEquals(Memory.Answer.JUST, answer(1, 53, 60, 64));   // 8 GB are kept
        assertEquals(Memory.Answer.FITS, answer(1, 52, 60, 64));
        assertEquals(Memory.Answer.UNKNOWN, Memory.answer(new Memory.Need(Long.MAX_VALUE, Long.MAX_VALUE), Optional.empty()));
    }

    @Test void aGuessNeverRefuses() { assertEquals(Memory.Answer.JUST, answer(0, 1000, 60, 64)); }

    @Test void lessFreeThanTheReserveIsJust() { assertEquals(Memory.Answer.JUST, answer(0, 0, 1, 64)); }

    @Test void theReserveIsAnEighthFromTwoToSixteen() {
        assertEquals(2 * GB, new Memory.Room(0, 8 * GB).reserve());
        assertEquals(8 * GB, new Memory.Room(0, 64 * GB).reserve());
        assertEquals(16 * GB, new Memory.Room(0, 256 * GB).reserve());
    }

    @Test void aNeedMakesSense() {
        assertThrows(IllegalArgumentException.class, () -> new Memory.Need(2, 1));
        assertThrows(IllegalArgumentException.class, () -> new Memory.Need(-1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Memory.Need(1, 1, -1));
    }

    @Test void withoutAGpuItIsTheSystems() throws IOException {
        system(40, 64);
        room(40, 64, false);
    }

    @Test void anApuIsHeldToTheDriversLimit() throws IOException {
        for (int format : new int[] {2, 3}) {
            system(110, 121);
            card(1, format, 3, 4, 10, 60);
            room(1 + 50, 4 + 60, true);
            room(110, 121, false);
        }
    }

    @Test void anApuIsHeldToTheSystemsMemory() throws IOException {
        system(30, 50);
        card(1, 3, 3, 4, 10, 60);
        room(1 + 30, 4 + 50, true);
    }

    @Test void aCardHasItsOwnAndTheSystems() throws IOException {
        system(30, 64);
        card(0, 1, 4, 16, 1, 32);
        room(12 + 30, 16 + 64, true);
    }

    @Test void aCardOfAnUnreadKindIsGivenTheLargerRoom() throws IOException {
        system(30, 64);
        card(0, -1, 4, 16, 30, 32);
        room(12 + 30, 16 + 64, true);
        Files.write(root.resolve("sys/class/drm/card0/device/gpu_metrics"), new byte[] {8, 1, 3});   // cut short
        room(12 + 30, 16 + 64, true);
    }

    // ---- the machines people have ----

    /** 8 GB beside 64 GB of RAM, and a 30 GB model: there is room for it in all, so only the card's own limit says anything. */
    @Test void aModelOverTheCardButNotOverAllOfItIsNoticedAndNotRefused() throws IOException {
        system(60, 64);
        card(0, 1, 0, 8, 0, 32);
        var room = gpuRoom();
        assertEquals(new Memory.Vram(8 * GB, 8 * GB, 8 * GB, true), room.vram());
        assertEquals(Memory.Answer.JUST, answer(30, 32, 32, room));
        assertEquals(Memory.Answer.FITS, answer(30, 32, 0, room));      // only the card's limit: the rest has room
        assertEquals(Memory.Answer.FITS, answer(6, 8, 8, room));        // just what the card has
        assertEquals(Memory.Answer.JUST, answer(6, 9, 8.1, room));
        assertEquals(Memory.Answer.NOT_NOW, answer(69, 69, 69, room));  // refused by the sum, and by nothing less
        assertEquals(Memory.Answer.JUST, answer(68, 68, 68, room));
        assertEquals(Memory.Answer.NEVER, answer(73, 73, 73, room));
    }

    @Test void whatTheCardHoldsIsNotHeldToTheReserve() throws IOException {
        system(1, 64);
        card(0, 1, 0, 24, 0, 32);
        assertEquals(8 * GB, gpuRoom().reserve());   // an eighth of the system's 64, not of 88
        assertEquals(GB, gpuRoom().kept());
        assertEquals(Memory.Answer.FITS, answer(20, 24, 24, gpuRoom()));
        assertEquals(Memory.Answer.JUST, answer(20, 25, 24, gpuRoom()));   // the last of the system's is the rest's
        system(30, 64);
        assertEquals(Memory.Answer.FITS, answer(20, 24 + 22, 24, gpuRoom()));
        assertEquals(Memory.Answer.JUST, answer(20, 24 + 23, 24, gpuRoom()));
    }

    @Test void eightGbShared() throws IOException {
        system(6, 7);
        card(0, 3, 0, 1, 0, 4);
        assertNull(gpuRoom().vram());
        assertEquals(Memory.Answer.FITS, answer(2, 3, 3, gpuRoom()));
        assertEquals(Memory.Answer.JUST, answer(2, 4, 4, gpuRoom()));
        assertEquals(Memory.Answer.NOT_NOW, answer(5.1, 5.1, 5.1, new Memory.Room(5 * GB, 6 * GB)));
        assertEquals(Memory.Answer.NEVER, answer(6, 6, 6, gpuRoom()));
    }

    @Test void fiveHundredAndTwelveGbShared() throws IOException {
        system(490, 510);
        card(0, 3, 0, 2, 0, 500);
        assertEquals(16 * GB, gpuRoom().reserve());
        assertEquals(Memory.Answer.FITS, answer(400, 476, 476, gpuRoom()));
        assertEquals(Memory.Answer.JUST, answer(400, 477, 477, gpuRoom()));
        assertEquals(Memory.Answer.NOT_NOW, answer(493, 493, 493, gpuRoom()));
        assertEquals(Memory.Answer.NEVER, answer(503, 503, 503, gpuRoom()));
    }

    @Test void aGpuBesideACardThatHasTheSystemsMemoryIsNotTheCards() throws IOException {
        system(60, 64);
        card(0, 1, 2, 8, 0, 32);
        card(1, 3, 0, 4, 0, 32);
        assertEquals(new Memory.Vram(10 * GB, 12 * GB, 6 * GB, true), gpuRoom().vram());
        card(1, 1, 1, 16, 0, 32);
        assertEquals(new Memory.Vram(21 * GB, 24 * GB, 21 * GB, true), gpuRoom().vram());   // layers go over both
    }

    @Test void aKindThatCouldntBeReadIsMarked() throws IOException {
        system(60, 64);
        card(0, -1, 0, 8, 0, 32);
        assertEquals(new Memory.Vram(8 * GB, 8 * GB, 8 * GB, false), gpuRoom().vram());
        card(0, 9, 0, 8, 0, 32);   // a format newer than this
        assertFalse(gpuRoom().vram().kindRead());
        put("sys/class/drm/card0/device/gpu_metrics", 4);   // cut short: the number is shorter than a header
        assertFalse(gpuRoom().vram().kindRead());
        card(0, 1, 0, 8, 0, 32);
        card(1, 9, 0, 8, 0, 32);
        assertFalse(gpuRoom().vram().kindRead());
    }

    @Test void twoGpus() throws IOException {
        system(30, 64);
        card(0, 1, 4, 16, 1, 32);
        card(1, 3, 3, 4, 10, 60);
        room(12 + 1 + 30, 16 + 4 + 64, true);
        card(0, 3, 0, 2, 0, 20);
        room(2 + 1 + 30, 2 + 4 + 60, true);   // the system's is there once
        system(100, 121);
        room(2 + 1 + 50, 2 + 4 + 60, true);   // and so is what may be mapped, the larger limit
    }

    @Test void aGpuThatCantBeReadIsUnknown() throws IOException {
        system(30, 64);
        assertEquals(Optional.empty(), MemoryReader.linux(root).room(true));   // no drm at all
        put("sys/class/drm/card0-HDMI-A-1/status", "connected");
        assertEquals(Optional.empty(), MemoryReader.linux(root).room(true));   // a connector is no card
        card(0, 3, 0, 4, 0, 60);
        put("sys/class/drm/card1/device/vendor", "0x10de");
        assertEquals(Optional.empty(), MemoryReader.linux(root).room(true));   // NVIDIA beside it
        Files.delete(root.resolve("sys/class/drm/card1/device/vendor"));
        for (String f : new String[] {"vram_used", "vram_total", "gtt_used", "gtt_total"}) {
            card(1, 3, 0, 4, 0, 60);
            put("sys/class/drm/card1/device/mem_info_" + f, "what");
            assertEquals(Optional.empty(), MemoryReader.linux(root).room(true), f);
        }
        room(30, 64, false);
    }

    /** NVIDIA's driver without its display part (nvidia-drm), as on a server, has no card in /sys. */
    @Test void besideNvidiasDriverItIsUnknown() throws IOException {
        system(30, 64);
        card(0, 3, 0, 1, 0, 30);
        room(1 + 30, 1 + 30, true);
        put("proc/driver/nvidia/version", "NVRM version");
        assertEquals(Optional.empty(), MemoryReader.linux(root).room(true));
        room(30, 64, false);
    }

    @Test void moreUsedThanThereIsIsNoneFree() throws IOException {
        system(30, 64);
        card(0, 3, 5, 4, 61, 60);
        room(0, 4 + 60, true);
        card(0, 3, 1, 4, 61, 60);
        room(3, 4 + 60, true);
    }

    @Test void aConnectorIsNoCard() throws IOException {
        system(110, 121);
        card(1, 3, 3, 4, 10, 60);
        put("sys/class/drm/card1-HDMI-A-1/status", "connected");
        room(1 + 50, 4 + 60, true);
    }

    @Test void noMeminfoIsUnknown() throws IOException {
        assertEquals(Optional.empty(), MemoryReader.linux(root).room(false));
        put("proc/meminfo", "MemTotal: 64 kB\n");   // no MemAvailable
        assertEquals(Optional.empty(), MemoryReader.linux(root).room(false));
        put("proc/meminfo", "MemTotal: x kB\nMemAvailable: 3 kB\n");
        assertEquals(Optional.empty(), MemoryReader.linux(root).room(false));
    }

    @Test void aCgroupsLimitHoldsAndTheOnesAboveIt() throws IOException {
        system(60, 64);
        put("proc/self/cgroup", "0::/a/b\n");
        put("sys/fs/cgroup/a/b/memory.max", "max\n");
        room(60, 64, false);
        put("sys/fs/cgroup/a/memory.max", 20 * GB);
        room(20, 20, false);   // its use unread: only the limit
        put("sys/fs/cgroup/a/memory.current", 15 * GB);
        room(5, 20, false);
        put("sys/fs/cgroup/a/memory.stat", "anon 1\ninactive_file " + 4 * GB + "\nactive_file " + 2 * GB + "\n");
        room(11, 20, false);
        put("sys/fs/cgroup/a/b/memory.max", 8 * GB);
        put("sys/fs/cgroup/a/b/memory.current", 1 * GB);
        room(7, 8, false);
        put("sys/fs/cgroup/a/b/memory.current", 9 * GB);
        room(0, 8, false);
    }

    @Test void aContainersOwnRootIsItsCgroup() throws IOException {
        system(60, 64);
        put("sys/fs/cgroup/memory.max", 10 * GB);
        put("sys/fs/cgroup/memory.current", 2 * GB);
        for (String own : new String[] {"0::/\n", "0::/../../other\n"}) {
            put("proc/self/cgroup", own);
            room(8, 10, false);
        }
        put("proc/self/cgroup", "4:memory:/v1\n");   // v1 isn't read
        room(60, 64, false);
    }

    /** What a GPU maps isn't charged to the cgroup on every kernel, so its limit is a guess there, and refuses nothing. */
    @Test void aCgroupOnlyMakesAGpusANotice() throws IOException {
        system(60, 64);
        card(0, 3, 0, 4, 0, 60);
        put("proc/self/cgroup", "0::/\n");
        put("sys/fs/cgroup/memory.max", 10 * GB);
        put("sys/fs/cgroup/memory.current", 0);
        var apu = MemoryReader.linux(root).room(true);
        assertEquals(Optional.of(new Memory.Room(64 * GB, 64 * GB, 14 * GB, true)), apu);
        assertEquals(Memory.Answer.JUST, Memory.answer(new Memory.Need(30 * GB, 30 * GB), apu));
        card(0, 1, 4, 16, 0, 60);
        assertEquals(Optional.of(new Memory.Room(72 * GB, 80 * GB, 22 * GB, true)), sum(MemoryReader.linux(root).room(true)));
        put("sys/fs/cgroup/memory.max", 50 * GB);
        card(0, 3, 0, 4, 0, 30);
        room(34, 34, true);   // the driver's limit is the lower
    }

    @Test void whatZfsCachesIsNoLimit() throws IOException {
        system(20, 64);
        put("proc/spl/kstat/zfs/arcstats", "c_min 4 " + 2 * GB + "\nsize 4 " + 30 * GB + "\n");
        card(0, 3, 0, 4, 0, 60);
        assertEquals(Optional.of(new Memory.Room(52 * GB, 64 * GB, 24 * GB)), MemoryReader.linux(root).room(true));
        card(0, 1, 0, 16, 0, 60);
        assertEquals(Optional.of(new Memory.Room(64 * GB, 80 * GB, 36 * GB)), sum(MemoryReader.linux(root).room(true)));
    }

    @Test void whatZfsCachesIsFreeButNotEasily() throws IOException {
        system(20, 64);
        put("proc/spl/kstat/zfs/arcstats", "9 1 0x01 147 39984 1 2\nname  type data\nc_min  4  " + 2 * GB + "\nsize   4  " + 30 * GB + "\n");
        assertEquals(Optional.of(new Memory.Room(48 * GB, 64 * GB, 20 * GB)), MemoryReader.linux(root).room(false));
        put("proc/meminfo", Files.readString(root.resolve("proc/meminfo")) + "SwapFree:  " + 8 * GB / 1024 + " kB\n");
        put("proc/spl/kstat/zfs/arcstats", "size 4 " + 60 * GB + "\n");
        assertEquals(Optional.of(new Memory.Room(64 * GB, 64 * GB, 20 * GB)), MemoryReader.linux(root).room(false));   // never more than there is
        put("proc/spl/kstat/zfs/arcstats", "c_min 4 " + 2 * GB + "\nsize 4 " + GB + "\n");
        room(20, 64, false);   // a cache that hasn't grown to its least has nothing to give, and takes nothing
        put("proc/spl/kstat/zfs/arcstats", "size 4 what\n");
        room(20, 64, false);
    }

    /** An unload that gives back less than it took, or nothing yet, isn't room: each answer reads the system again. */
    @Test void whatAnUnloadFreedIsWhatTheSystemSays() throws IOException {
        var need = new Memory.Need(40 * GB, 40 * GB);
        system(100, 121);
        card(1, 3, 0, 4, 44, 60);
        assertEquals(Memory.Answer.NOT_NOW, Memory.answer(need, MemoryReader.linux(root).room(true)));
        card(1, 3, 0, 4, 44, 60);   // unloaded 40 GB: the device's free hasn't grown
        assertEquals(Memory.Answer.NOT_NOW, Memory.answer(need, MemoryReader.linux(root).room(true)));
        card(1, 3, 0, 4, 4, 60);    // the device's has, and the system's hasn't
        system(20, 121);
        assertEquals(Memory.Answer.NOT_NOW, Memory.answer(need, MemoryReader.linux(root).room(true)));
        system(100, 121);
        assertEquals(Memory.Answer.FITS, Memory.answer(need, MemoryReader.linux(root).room(true)));
    }

    /** moon's sysctls, 2026-11-30: 16 GB in 16 KiB pages, nearly none of it unused. */
    private static java.util.Map<String, Long> moon() {
        return new java.util.HashMap<>(java.util.Map.of("hw.memsize", 17179869184L, "hw.pagesize", 16384L,
                "vm.page_free_count", 3878L, "vm.page_pageable_external_count", 220619L, "vm.page_purgeable_count", 13L));
    }

    /**
     * Page counts in the shape {@code vm_stat} prints them, beside moon's sysctls: "Pages free: 3878.", "Pages inactive:
     * 400000.", "Pages speculative: 1200.", "Pages purgeable: 13.". Made up, not captured (no Mac was at hand), with
     * the free count moon's sysctl gave; 405091 pages of 16 KiB, about 6.2 GB available.
     */
    static final MacMemory.Pages MOON_PAGES = new MacMemory.Pages(3878, 400000, 1200, 13);

    /** host_statistics64's words for {@link #MOON_PAGES}: its free count has the speculative pages in it. */
    private static java.lang.foreign.MemorySegment moonsStatistics(java.lang.foreign.Arena arena) {
        var info = arena.allocate(38 * 4L, 8);
        info.set(java.lang.foreign.ValueLayout.JAVA_INT, 0, 3878 + 1200);   // free_count
        info.set(java.lang.foreign.ValueLayout.JAVA_INT, 4, 123456);       // active_count: not counted
        info.set(java.lang.foreign.ValueLayout.JAVA_INT, 8, 400000);       // inactive_count
        info.set(java.lang.foreign.ValueLayout.JAVA_INT, 12, 98765);       // wire_count: not counted
        info.set(java.lang.foreign.ValueLayout.JAVA_INT, 88, 13);          // purgeable_count
        info.set(java.lang.foreign.ValueLayout.JAVA_INT, 92, 1200);        // speculative_count
        return info;
    }

    /** Free is Activity Monitor's available memory: free, inactive, speculative and purgeable pages. */
    @Test void aMacsFreeIsWhatActivityMonitorCallsAvailable() {
        var room = mac(moon()::get).orElseThrow();
        assertEquals((3878L + 400000 + 1200 + 13) * 16384, room.free());
        assertEquals(17179869184L, room.total());
    }

    @Test void aMacsPageCountsAreReadAsVmStatListsThem() {
        try (var arena = java.lang.foreign.Arena.ofConfined()) {
            var info = moonsStatistics(arena);
            assertEquals(MOON_PAGES, MacMemory.pages(info, 38));
            // a count the kernel didn't fill is 0, as a line missing from vm_stat would be
            assertEquals(new MacMemory.Pages(3878 + 1200, 400000, 0, 0), MacMemory.pages(info, 22));
            assertEquals(new MacMemory.Pages(3878 + 1200, 0, 0, 0), MacMemory.pages(info, 2));
            assertEquals(null, MacMemory.pages(info, 0), "without the free count there is nothing");
            info.set(java.lang.foreign.ValueLayout.JAVA_INT, 8, -1);   // natural_t is unsigned
            assertEquals(4294967295L, MacMemory.pages(info, 38).inactive());
            info.set(java.lang.foreign.ValueLayout.JAVA_INT, 92, 10000);   // more speculative than free: none free
            assertEquals(0, MacMemory.pages(info, 38).free());
        }
    }

    @Test void aMacsFreeIsNoMoreThanItHas() {
        var room = new MacMemory(moon()::get, () -> new MacMemory.Pages(1L << 20, 1L << 20, 0, 0)).read().orElseThrow();
        assertEquals(17179869184L, room.machine().free());
    }

    @Test void aMacsSqueezedMemoryIsFreeButNotEasily() {
        long easily = (3878L + 220619 + 13) * 16384, free = (3878L + 400000 + 1200 + 13) * 16384;
        var room = mac(moon()::get);
        assertEquals(new Memory.Room(free, 17179869184L, easily), room.orElseThrow());
        long least = easily - (2L << 30);   // an eighth of 16 GB
        assertEquals(Memory.Answer.FITS, Memory.answer(new Memory.Need(least, least), room));
        assertEquals(Memory.Answer.JUST, Memory.answer(new Memory.Need(least + 1, least + 1), room));
        assertEquals(Memory.Answer.JUST, Memory.answer(new Memory.Need(free, free), room));
        assertEquals(Memory.Answer.NOT_NOW, Memory.answer(new Memory.Need(free + 1, free + 1), room));
        assertEquals(Memory.Answer.NEVER, Memory.answer(new Memory.Need(17179869185L, 17179869185L), room));
    }

    @Test void noMoreOfAMacsIsEasyThanFree() {
        var m = moon();
        m.put("vm.page_free_count", 1L << 20);
        var room = mac(m::get).orElseThrow();
        assertEquals(room.free(), room.easily());
    }

    @Test void aMacWithoutTheCountsHasWhatIsFree() {
        for (String name : List.of("vm.page_free_count", "vm.page_pageable_external_count", "vm.page_purgeable_count")) {
            var m = moon();
            m.remove(name);
            var room = mac(m::get).orElseThrow();
            assertEquals(room.free(), room.easily(), name);
        }
    }

    @Test void aMacThatCantBeReadIsUnknown() {
        for (String name : List.of("hw.memsize", "hw.pagesize")) {
            var m = moon();
            m.remove(name);
            assertTrue(mac(m::get).isEmpty(), name);
        }
        var none = moon();
        none.put("hw.memsize", 0L);
        assertTrue(mac(none::get).isEmpty());
        assertTrue(new MacMemory(moon()::get, () -> null).read().isEmpty(), "no page counts");
    }

    /** On a Mac, its own sysctls; on Linux, its /proc. */
    @Test void thisMachines() {
        String os = System.getProperty("os.name");
        if (os.startsWith("Windows")) return;
        var room = MemoryReader.thisMachine().room(false).orElseThrow();
        assertTrue(room.total() >= 1L << 30 && room.free() <= room.total() && room.easily() <= room.free(), room.toString());
        assertTrue(room.free() > 0 && room.easily() > 0, room.toString());
    }
}
