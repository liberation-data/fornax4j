package org.liberationdata.fornax.acestep;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The headers' figures {@link AceStepMemoryTest} sizes the catalogue's sets with are the real files': read from each
 * set downloaded (headers only: nothing loads), with the tile fornax_acestep.cpp decodes at.
 */
class AceStepMemoryIT {
    @Test
    void theRecordedShapesAreTheDownloadedFiles() {
        int checked = 0;
        for (var e : AceStepMemoryTest.SHAPES.entrySet()) {
            ModelSet set = ModelCatalog.require(e.getKey());
            if (!FornaxHub.standard().status(set).available()) continue;
            Map<String, Path> files = new HashMap<>();
            for (var p : set.parts()) files.put(p.role(), FornaxHub.standard().find(p).orElseThrow());
            var expected = e.getValue();
            assertEquals(new AceStepMemory.Shape(expected.lm(), expected.lmHeadBytes(), expected.ditHidden(), expected.ditFfn(),
                    expected.patch(), AceStepMemory.VAE_CHUNK), AceStepMemory.shape(files), set.id());
            checked++;
        }
        assumeTrue(checked > 0, "no ACE-Step set downloaded: fornax pull ace-step-turbo");
    }
}
