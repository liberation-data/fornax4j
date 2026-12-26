package org.fornax4j.acestep;

import org.fornax4j.Models;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** AceStepModel by catalogue name and model reference: refusals need the native library only, loading the set. */
@Models({})   // none but what a method names
class AceStepReferencesIT {
    static void assumeLibrary() {
        String dir = System.getProperty("fornax.library.path");
        assumeTrue(dir != null && new java.io.File(dir, System.mapLibraryName("fornax_acestep")).isFile(), "native library not built");
    }

    @Test
    void anotherEnginesSetOrAFileIsRefusedBeforeAnyDownload() {
        assumeLibrary();
        var e = assertThrows(IllegalArgumentException.class, () -> new AceStepModel("yue2"));
        assertTrue(e.getMessage().startsWith("yue2 is a song model (yue2.cpp); AceStepModel loads ACE-Step song models"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> new AceStepModel("Serveurperso/ACE-Step-1.5-GGUF:vae-BF16.gguf"));
        assertTrue(e.getMessage().contains("by name (ace-step-turbo, ace-step, ace-step-xl-turbo, ace-step-xl)"), e.getMessage());
        // a set's name where one file goes
        e = assertThrows(IllegalArgumentException.class, () -> new AceStepModel(null, "ace-step", "/d.gguf", "/v.gguf", true));
        assertTrue(e.getMessage().contains("one file per path here"), e.getMessage());
    }

    /** acestep.cpp checks none of these; each ended the process. The model answers the request after one. */
    @Test
    @Models("ace-step-turbo")
    void aDurationItCantTakeFailsTheCall() {
        assumeLibrary();
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require("ace-step-turbo")).available(), "ace-step-turbo not downloaded: fornax pull ace-step-turbo");
        try (var model = new AceStepModel("ace-step-turbo")) {
            for (String d : new String[]{"0.01", "1e30", "601"}) {
                var e = assertThrows(IllegalArgumentException.class, () -> model.generate(
                        "{\"caption\": \"solo piano\", \"lyrics\": \"[Instrumental]\", \"inference_steps\": 1, \"duration\": " + d + "}"), d);
                assertTrue(e.getMessage().startsWith("duration must be"), e.getMessage());
            }
            assertTrue(model.generate("{\"caption\": \"solo piano\", \"lyrics\": \"[Instrumental]\", \"duration\": 1, \"seed\": 1, "
                    + "\"inference_steps\": 1}").audio().seconds() > 0.5);
        }
    }

    /** A VAE that isn't one ended the process on the first generation. */
    @Test
    @Models("ace-step-turbo")
    void aFileThatIsntItsModelFailsTheCall() {
        assumeLibrary();
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require("ace-step-turbo")).available(), "ace-step-turbo not downloaded: fornax pull ace-step-turbo");
        String repo = "Serveurperso/ACE-Step-1.5-GGUF:";
        try (var model = new AceStepModel(null, repo + "Qwen3-Embedding-0.6B-Q8_0.gguf", repo + "acestep-v15-turbo-Q8_0.gguf",
                repo + "Qwen3-Embedding-0.6B-Q8_0.gguf", true)) {
            for (int i = 0; i < 2; i++)
                assertThrows(IllegalStateException.class, () -> model.generate("{\"caption\": \"solo piano\", \"lyrics\": \"[Instrumental]\", "
                        + "\"duration\": 1, \"seed\": 1, \"inference_steps\": 1}"));
        }
    }

    @Test
    @Models("ace-step-turbo")
    @Tag("basic")
    void loadsTheTurboSetByName() {
        assumeLibrary();
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require("ace-step-turbo")).available(), "ace-step-turbo not downloaded: fornax pull ace-step-turbo");
        try (var model = new AceStepModel("ace-step-turbo")) {
            var r = model.generate("{\"caption\": \"solo piano\", \"lyrics\": \"[Instrumental]\", \"duration\": 4, \"seed\": 1, "
                    + "\"inference_steps\": 4, \"guidance_scale\": 1.0, \"shift\": 3.0}");
            assertTrue(r.audio().seconds() > 3, "seconds: " + r.audio().seconds());
        }
    }
}
