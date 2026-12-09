package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The default budget on made-up machines (#247): the machine's memory less the pool's floor, held to what its GPU may
 * hold. Of these, real machines have shown the 128 GB APU (sidepiece: 4 GB of VRAM and 60.7 GB of GTT) and the 16 GB
 * Mac (moon); the others are made up from what their drivers say.
 */
class BudgetTest {
    @TempDir Path root;
    static final long GB = 1L << 30;

    private void card(int n, int format, long vram, long gtt) throws IOException {
        String d = "sys/class/drm/card" + n + "/device/";
        for (var e : Map.of("mem_info_vram_used", 0L, "mem_info_vram_total", vram, "mem_info_gtt_used", 0L, "mem_info_gtt_total", gtt).entrySet()) {
            Path p = root.resolve(d + e.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, Long.toString(e.getValue()));
        }
        Files.write(root.resolve(d + "gpu_metrics"), new byte[] {8, 1, (byte) format, 0});
    }

    private MemoryReader linux(long ram) {
        return new MemoryReader(new MadeUp.Ram(new Memory.Room(ram, ram), Memory.Trust.FIRM), new AmdGpus(root));
    }

    /** A Linux machine with {@code ram}, this process in a container (a cgroup) limited to {@code limit}. */
    private MemoryReader container(long ram, long limit) {
        return new MemoryReader(new MadeUp.Ram(new Memory.Room(ram, ram), new Memory.Room(limit, limit), Memory.Trust.FIRM),
                new AmdGpus(root));
    }

    private static MemoryReader mac(long ram, Long wiredLimitMb) {
        Map<String, Long> sysctl = new HashMap<>(Map.of("hw.memsize", ram, "kern.memorystatus_level", 50L));
        if (wiredLimitMb != null) sysctl.put("iogpu.wired_limit_mb", wiredLimitMb);
        return new MemoryReader(new MacMemory(sysctl::get), GpuReader.UNIFIED);
    }

    @Test void anEightGbCardIsHeldToItsOwnMemory() throws IOException {
        card(0, 1, 8 * GB, 8 * GB);
        var small = Budget.of(linux(16 * GB));   // 16 GB less its 4 GB floor would be 12
        assertEquals(new Budget(8 * GB, Budget.Source.MACHINE,
                "the graphics card's own memory, 8 GB, within this machine's 16 GB less the 4 GB floor"), small);
        assertEquals(8 * GB, Budget.of(linux(64 * GB)).bytes(), "more RAM doesn't make the card larger");
    }

    @Test void aCardLargerThanTheRamLeftIsHeldToTheRam() throws IOException {
        card(0, 1, 48 * GB, 16 * GB);
        assertEquals(new Budget(24 * GB, Budget.Source.MACHINE,
                "this machine's 32 GB less the 8 GB floor, within the graphics card's own memory (48 GB)"), Budget.of(linux(32 * GB)));
    }

    @Test void twoCardsTogether() throws IOException {
        card(0, 1, 16 * GB, 8 * GB);
        card(1, 1, 16 * GB, 8 * GB);
        assertEquals(32 * GB, Budget.of(linux(128 * GB)).bytes());
    }

    /** An APU beside a card: models go on the card, so its memory alone counts. */
    @Test void anApuBesideACardCountsTheCard() throws IOException {
        card(0, 1, 12 * GB, 8 * GB);
        card(1, 3, 1 * GB, 30 * GB);
        assertEquals(12 * GB, Budget.of(linux(64 * GB)).bytes());
    }

    /** sidepiece: Strix Halo, 128 GB, 4 GB of VRAM and up to 60.7 GB of GTT (what Studio 0.3.9 refused a 29 GB model in). */
    @Test void anApuIsHeldToItsShare() throws IOException {
        card(0, 3, 4 * GB, 62200L << 20);
        var b = Budget.of(linux(127385960L << 10));
        assertEquals((4L << 30) + (62200L << 20), b.bytes());
        assertEquals("the GPU's share of it (VRAM and GTT), 64.7 GB, within this machine's 121.5 GB less the 16 GB floor", b.reason());
        assertTrue(b.bytes() > 29 * GB, "the model it refused fits");
    }

    @Test void aSixteenGbMac() {
        var b = Budget.of(mac(16 * GB, null));   // moon
        assertEquals(16 * GB / 3 * 2, b.bytes());
        assertEquals("the GPU's share of it, 10.7 GB, within this machine's 16 GB less the 4 GB floor", b.reason());
    }

    @Test void aBigMacIsHeldToMetalsShareUnlessItWasRaised() {
        assertEquals(96 * GB, Budget.of(mac(128 * GB, null)).bytes());
        assertEquals(112 * GB, Budget.of(mac(128 * GB, 120_000L)).bytes(), "raised past the floor: the floor holds");
        assertEquals(64 * GB, Budget.of(mac(128 * GB, 65_536L)).bytes(), "lowered: the limit holds");
        assertEquals(new Budget(384 * GB, Budget.Source.MACHINE,
                "the GPU's share of it, 384 GB, within this machine's 512 GB less the 64 GB floor"), Budget.of(mac(512 * GB, null)));
    }

    /** A GPU that can't be read (NVIDIA's, or none): the machine's memory less the floor, said so. */
    @Test void aGpuThatCantBeRead() throws IOException {
        assertEquals(new Budget(24 * GB, Budget.Source.MACHINE, "this machine's 32 GB less the 8 GB floor (the GPU's memory can't be read)"),
                Budget.of(linux(32 * GB)));
        Files.createDirectories(root.resolve("proc/driver/nvidia"));
        card(0, 1, 8 * GB, 8 * GB);
        assertEquals(112 * GB, Budget.of(linux(128 * GB)).bytes());
        Files.delete(root.resolve("proc/driver/nvidia"));
        card(0, 1, 0, 8 * GB);   // a card that says it has none: no share to hold the budget to
        assertEquals(new Budget(112 * GB, Budget.Source.MACHINE, "this machine's 128 GB less the 16 GB floor (the GPU's memory can't be read)"),
                Budget.of(linux(128 * GB)));
        assertEquals(24 * GB, Budget.of(new MemoryReader(new MadeUp.Ram(new Memory.Room(32 * GB, 32 * GB), Memory.Trust.FIRM),
                GpuReader.UNKNOWN)).bytes());
    }

    /** A GPU whose kind or counters can't be read: no telling what it may hold, so the machine's memory less the floor. */
    @Test void aGpuWhoseKindOrCountersCantBeRead() throws IOException {
        card(0, 1, 8 * GB, 8 * GB);
        card(1, 9, 8 * GB, 8 * GB);   // a metrics format amdgpu doesn't have yet
        assertEquals(112 * GB, Budget.of(linux(128 * GB)).bytes());
        Files.delete(root.resolve("sys/class/drm/card1/device/gpu_metrics"));
        assertEquals(112 * GB, Budget.of(linux(128 * GB)).bytes());
        card(1, 1, 8 * GB, 8 * GB);
        Files.delete(root.resolve("sys/class/drm/card1/device/mem_info_vram_used"));
        assertEquals(112 * GB, Budget.of(linux(128 * GB)).bytes());
    }

    /** Metal's share is two thirds at 36 GB and under, and a wired limit past the memory is held to it. */
    @Test void aMacsShareAtThirtySixGbAndALimitPastItsMemory() {
        assertEquals(36 * GB / 3 * 2, Budget.of(mac(36 * GB, null)).bytes());
        assertEquals(java.util.Optional.of(new MemoryReader.GpuShare(16 * GB, true, "the GPU's wired-memory limit")),
                mac(16 * GB, 65_536L).gpuShare());
    }

    /** A container's limit holds the memory side of the rule, and the floor scales with it, not with the host (#644). */
    @Test void aContainersLimitHoldsTheBudget() {
        assertEquals(new Budget(12 * GB, Budget.Source.MACHINE, "this process's 16 GB memory limit (of the machine's 64 GB) less"
                + " the 4 GB floor (the GPU's memory can't be read)"), Budget.of(container(64 * GB, 16 * GB)));
        assertEquals(4 * GB, ModelPool.defaultFloorBytes(container(64 * GB, 16 * GB)), "a 16 GB floor would leave nothing");
        assertEquals(48 * GB, Budget.of(container(64 * GB, 128 * GB)).bytes(), "a limit over the machine's memory: the machine's");
    }

    /** What a card or an APU maps needn't be charged to a container's limit, so the limit holds only the memory side. */
    @Test void aContainersLimitWithAGpu() throws IOException {
        card(0, 1, 8 * GB, 8 * GB);
        assertEquals(new Budget(8 * GB, Budget.Source.MACHINE, "the graphics card's own memory, 8 GB, within this process's"
                + " 16 GB memory limit (of the machine's 64 GB) less the 4 GB floor"), Budget.of(container(64 * GB, 16 * GB)));
        card(0, 1, 24 * GB, 8 * GB);
        assertEquals(12 * GB, Budget.of(container(64 * GB, 16 * GB)).bytes(), "a card larger than the limit left: the limit's");
        card(0, 3, 4 * GB, 62200L << 20);   // sidepiece's APU, its server in a 32 GB container
        assertEquals(24 * GB, Budget.of(container(127385960L << 10, 32 * GB)).bytes());
    }

    @Test void aMachineThatCantBeReadHasTheStatedDefault() {
        var b = Budget.of(new MemoryReader(SystemReader.UNKNOWN, GpuReader.UNKNOWN));
        assertEquals(new Budget(ModelPool.DEFAULT_BUDGET_BYTES, Budget.Source.DEFAULT,
                "this machine's memory can't be read, so 24 GB by default"), b);
        assertEquals("a 24 GB model budget: this machine's memory can't be read, so 24 GB by default", b.describe());
    }

    @Test void oneSetIsSaidSo() {
        assertEquals(Map.of("bytes", 10 * GB, "source", "set", "reason", "set"), Budget.set(10 * GB).json());
        assertThrows(IllegalArgumentException.class, () -> Budget.set(0));
    }
}
