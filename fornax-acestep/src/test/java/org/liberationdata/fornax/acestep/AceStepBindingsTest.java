package org.liberationdata.fornax.acestep;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.SingleModelEngine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The shim exports every function of native/fornax_engine.h's contract, by its prefix (no model needed), and returns
 * the codes the Java class reads.
 */
class AceStepBindingsTest {
    @Test
    void bindsEveryFunction() {
        String dir = System.getProperty("fornax.library.path");
        assumeTrue(dir != null && new java.io.File(dir, System.mapLibraryName("fornax_acestep")).isFile(), "native library not built");
        // Binding needs no GPU, and CI runners have none: don't let Fornax's GPU check refuse the library.
        String allowCpu = System.setProperty("fornax.allowCpu", "true");
        try {
            assertDoesNotThrow(() -> SingleModelEngine.bind("fornax_acestep", "fornax_acestep"));
        } finally {
            if (allowCpu == null) System.clearProperty("fornax.allowCpu");
            else System.setProperty("fornax.allowCpu", allowCpu);
        }
    }

    /**
     * The code AceStepModel reads as a prompt longer than the LM's context is the one the shim returns for
     * {@code lm_context_full}, read from its source.
     */
    @Test
    void theContextFullCodeIsTheShims() throws IOException {
        String shim = Files.readString(Path.of("native/fornax_acestep.cpp"));
        var caught = Pattern.compile("catch \\(const lm_context_full & e\\) \\{\\s*return fail\\(e\\.what\\(\\), (\\d+)\\);")
                .matcher(shim);
        assertTrue(caught.find(), "the shim's lm_context_full");
        assertEquals(AceStepModel.CONTEXT_FULL, Integer.parseInt(caught.group(1)));
    }

    /**
     * AceStepModel.LM_CONTEXT is the KV cache acestep.cpp gives its LM, in the checkout native/build.sh fetched when
     * there is one: the default ace_lm_default_params sets, which the shim doesn't change. And the LM writes the song's
     * codes at AceStepModel.CODES_PER_SECOND a second and AceStepModel.CODES_MARGIN more, as the refusal says (#557).
     */
    @Test
    void theLmsContextIsAcestepCpps() throws IOException {
        Path src = Path.of(System.getProperty("user.dir")).resolveSibling("engines-src/acestep.cpp/src/pipeline-lm.cpp");
        assumeTrue(Files.exists(src), "acestep.cpp not fetched");
        String lm = Files.readString(src);
        var maxSeq = Pattern.compile("p->max_seq\\s*=\\s*(\\d+);").matcher(lm);
        assertTrue(maxSeq.find(), "ace_lm_default_params' max_seq");
        assertEquals(AceStepModel.LM_CONTEXT, Integer.parseInt(maxSeq.group(1)));
        assertTrue(lm.contains("(int) (a.duration * " + AceStepModel.CODES_PER_SECOND + ") + " + AceStepModel.CODES_MARGIN + ";"),
                "the codes' budget");
        assertFalse(Files.readString(Path.of("native/fornax_acestep.cpp")).contains("max_seq"), "the shim keeps the default");
    }
}
