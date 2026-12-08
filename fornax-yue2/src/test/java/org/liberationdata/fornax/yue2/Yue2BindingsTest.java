package org.liberationdata.fornax.yue2;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.SingleModelEngine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The shim exports every function of native/fornax_engine.h's contract, by its prefix (no model needed), and returns
 * the codes the Java class reads.
 */
class Yue2BindingsTest {
    @Test
    void bindsEveryFunction() {
        String dir = System.getProperty("fornax.library.path");
        assumeTrue(dir != null && new java.io.File(dir, System.mapLibraryName("fornax_yue2")).isFile(), "native library not built");
        // Binding needs no GPU, and CI runners have none: don't let Fornax's GPU check refuse the library.
        String allowCpu = System.setProperty("fornax.allowCpu", "true");
        try {
            assertDoesNotThrow(() -> SingleModelEngine.bind("fornax_yue2", "fornax_yue2"));
        } finally {
            if (allowCpu == null) System.clearProperty("fornax.allowCpu");
            else System.setProperty("fornax.allowCpu", allowCpu);
        }
    }

    /**
     * The code Yue2Model reads as a prompt longer than the LM's context is the one the shim returns for
     * {@code lm_context_full}, read from its source.
     */
    @Test
    void theContextFullCodeIsTheShims() throws IOException {
        String shim = Files.readString(Path.of("native/fornax_yue2.cpp"));
        var caught = Pattern.compile("catch \\(const lm_context_full & e\\) \\{\\s*return fail\\(e\\.what\\(\\), (\\d+)\\);")
                .matcher(shim);
        assertTrue(caught.find(), "the shim's lm_context_full");
        assertEquals(Yue2Model.CONTEXT_FULL, Integer.parseInt(caught.group(1)));
    }

    /**
     * What Yue2Model and the refusal (#557) say of the LM's context is yue2.cpp's, in the checkout native/build.sh
     * fetched when there is one: the context, the frames a second, and the default presets' budgets, the score's and the
     * song's, which it keeps room for.
     */
    @Test
    void theLmsContextIsYue2Cpps() throws IOException {
        Path src = Path.of(System.getProperty("user.dir")).resolveSibling("engines-src/yue2.cpp/src");
        assumeTrue(Files.isDirectory(src), "yue2.cpp not fetched");
        assertTrue(Files.readString(src.resolve("prompt.h")).contains("YUE2_CONTEXT = " + Yue2Model.LM_CONTEXT + ";"));
        assertTrue(Pattern.compile("#define YUE2_FRAME_RATE\\s+" + Yue2Model.FRAMES_PER_SECOND + "\\b")
                .matcher(Files.readString(src.resolve("pipeline.h"))).find(), "the frame rate");
        String sampling = Files.readString(src.resolve("sampling.h"));
        assertTrue(Pattern.compile("YUE2_ABC_SAMPLING\\s*=\\s*\\{[^}]*, " + Yue2Model.SCORE_TOKENS + " };").matcher(sampling).find(),
                "the score's budget");
        assertTrue(Pattern.compile("YUE2_SEMANTIC_SAMPLING\\s*=\\s*\\{[^}]*, " + Yue2Model.SONG_FRAMES + " };").matcher(sampling).find(),
                "the song's budget");
    }
}
