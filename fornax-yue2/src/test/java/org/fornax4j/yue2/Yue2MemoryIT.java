package org.fornax4j.yue2;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The header's figures {@link Yue2MemoryTest} sizes the catalogue's set with are the real file's: read where it's downloaded. */
@Models(reads = "yue2")   // its header, read: nothing loads
class Yue2MemoryIT {
    @Test
    void theRecordedShapeIsTheDownloadedFile() {
        int checked = 0;
        for (var e : Yue2MemoryTest.SHAPES.entrySet()) {
            ModelSet set = ModelCatalog.require(e.getKey());
            if (!FornaxHub.standard().status(set).available()) continue;
            Map<String, Path> files = new HashMap<>();
            for (var p : set.parts()) files.put(p.role(), FornaxHub.standard().find(p).orElseThrow());
            assertEquals(e.getValue(), Yue2Memory.shape(files), set.id());
            checked++;
        }
        assumeTrue(checked > 0, "no YuE2 set downloaded: fornax pull yue2");
    }
}
