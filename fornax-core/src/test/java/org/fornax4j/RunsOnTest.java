package org.fornax4j;

import org.fornax4j.api.ModelInfo;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Where a loaded model runs, as its pool entry and its listing say it (#1436), for Studio's CPU badge. */
class RunsOnTest {
    /** A model that says it runs on the CPU, or not. */
    private record Placed(boolean cpu) implements AutoCloseable, GpuWork {
        @Override public boolean onGpu() { return !cpu; }
        @Override public void close() {}
    }

    private static ModelPool.Entry entry(AutoCloseable model) {
        var pool = new ModelPool(1L << 30, null);
        try (var lease = pool.acquire("m", 100, () -> model)) {
            return pool.entries().getFirst();
        }
    }

    @Test void aModelOnTheCpuIsListedSo() {
        var e = entry(new Placed(true));
        assertTrue(e.onCpu());
        assertEquals(ModelInfo.CPU, LocalRuntime.runsOn(e));
    }

    @Test void aModelOnTheGpuIsListedSoAndSoIsOneThatDoesntSay() {
        var e = entry(new Placed(false));
        assertFalse(e.onCpu());
        assertEquals(ModelInfo.GPU, LocalRuntime.runsOn(e));
        AutoCloseable plain = () -> {};
        assertEquals(ModelInfo.GPU, LocalRuntime.runsOn(entry(plain)), "a model that isn't a GpuWork is taken to be on it");
    }

    /**
     * A GPU build's model let run on the CPU for want of a GPU ({@code fornax.allowCpu}) runs there, though its library
     * is a GPU build: a model of any engine, not only llama.cpp's, which says so itself. Before any did, on the GPU.
     */
    @Test void aGpuBuildsModelLetRunOnTheCpuIsListedSo() {
        var latch = new NativesLatch(() -> null, () -> true, (k, v) -> {});
        GpuWork gpuBuild = new Placed(false);
        assertFalse(latch.onCpu(gpuBuild), "no GPU build let run on the CPU yet");
        assertTrue(latch.runOnCpu());
        assertTrue(latch.onCpu(gpuBuild), "allowCpu let it run on the CPU");
        assertTrue(new NativesLatch(() -> null, () -> false, (k, v) -> {}).onCpu(new Placed(true)),
                "a CPU build's");
    }

    @Test void aModelNotLoadedRunsNowhere() {
        assertNull(LocalRuntime.runsOn(null));
        var pool = new ModelPool(1L << 30, null);
        pool.acquire("m", 100, () -> new Placed(true)).close();
        pool.unload("m");
        assertTrue(pool.entries().stream().noneMatch(ModelPool.Entry::loaded) || pool.entries().isEmpty());
        for (var e : pool.entries()) assertNull(LocalRuntime.runsOn(e));
    }
}
