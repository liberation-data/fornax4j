package org.fornax4j.studio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.MemoryReader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The status's GPU meter, from a copy of amdgpu's counters in sysfs: the fields and their order as the page reads them. */
class GpuMeterTest {
    @TempDir Path root;

    void put(String card, String counter, String value) throws IOException {
        Path p = root.resolve("sys/class/drm/" + card + "/device/mem_info_" + counter);
        Files.createDirectories(p.getParent());
        Files.writeString(p, value);
    }

    @Test void eachCardWithATotalInOrder() throws IOException {
        put("card1", "vram_used", "1\n");
        put("card1", "vram_total", "2\n");
        put("card1", "gtt_used", "3\n");
        put("card1", "gtt_total", "4\n");
        put("card0", "gtt_used", "5");        // a total of neither kind: not shown
        put("card2", "gtt_total", "6");       // a total without its use: shown, the rest null
        put("card2", "vram_used", "busy");
        Files.createDirectories(root.resolve("sys/class/drm/card1-HDMI-A-1"));
        assertEquals("[{\"card\":\"card1\",\"vramUsed\":1,\"vramTotal\":2,\"gttUsed\":3,\"gttTotal\":4},"
                + "{\"card\":\"card2\",\"vramUsed\":null,\"vramTotal\":null,\"gttUsed\":null,\"gttTotal\":6}]",
                Json.write(Studio.gpu(MemoryReader.linux(root))));
    }

    @Test void noCardsIsAnEmptyList() { assertEquals(List.of(), Studio.gpu(MemoryReader.linux(root))); }
}
