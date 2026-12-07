package org.liberationdata.fornax.acestep;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.ContextFullException;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The same request twice on one model gives the same song: nothing the first generation leaves behind (the LM's KV
 * cache, its cached decode graph, the backend's scratch buffers) changes the second. Before acestep.cpp's KV sets were
 * zeroed on reset (patch 0005), this request's second codes parted from the first's at code 4 on Vulkan and at code 0
 * on ROCm: flash attention rounded differently over the masked tail the first song left in the cache (fornax#171).
 */
class AceStepRepeatIT {
    static final String REQUEST = """
            {"caption": "modern country rock, contemporary Nashville, male baritone lead vocal with a southern twang, \
            overdriven electric guitars, punchy kick and snare, big singalong chorus, mid-tempo stomp",
             "lyrics": "[Verse 1]\\nRusty rolled in on a Tuesday night\\nChrome on his knuckles and his eyes burned bright\\n\\n\
            [Chorus]\\nOh, he's a machine with a honky-tonk heart\\nRuns on diesel and a broken old part\\n",
             "bpm": 96, "duration": 30, "keyscale": "G major", "timesignature": "4", "vocal_language": "en",
             "seed": 11, "lm_seed": 11, "inference_steps": 8, "guidance_scale": 1.0, "shift": 3.0}""";

    static final Pattern CODES = Pattern.compile("\"audio_codes\"\\s*:\\s*\"([0-9,]*)\"");

    static String codes(AceStepModel.Result r) {
        var m = CODES.matcher(r.resolvedRequestJson());
        assertTrue(m.find(), "no audio_codes in " + r.resolvedRequestJson());
        return m.group(1);
    }

    /**
     * Lyrics that fill the LM's 8192-token context fail the call, with a {@link ContextFullException} (the server's 400
     * context_length_exceeded). Longer ones than it holds were sampled from logits
     * nothing had computed; ones it just holds ended the process when the codes filled the rest.
     */
    @Test
    void lyricsThatFillTheContextFailTheCall() {
        AceStepReferencesIT.assumeLibrary();
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require("ace-step")).available(),
                "ace-step not downloaded: fornax pull ace-step");
        try (var model = new AceStepModel("ace-step")) {
            String first = codes(model.generate(REQUEST));
            for (int words : new int[]{12000, 7900}) {
                var e = assertThrows(ContextFullException.class, () -> model.generate(REQUEST.replace("[Verse 1]", "la ".repeat(words))));
                System.out.println(words + " words: " + e.getMessage());
            }
            assertEquals(first, codes(model.generate(REQUEST)), "the song after the refused ones");
        }
    }

    @Test
    void theSameRequestTwiceGivesTheSameCodes() {
        AceStepReferencesIT.assumeLibrary();
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require("ace-step")).available(),
                "ace-step not downloaded: fornax pull ace-step");
        try (var model = new AceStepModel("ace-step")) {
            String first = codes(model.generate(REQUEST)), second = codes(model.generate(REQUEST));
            assertFalse(first.isEmpty(), "the LM wrote no codes");
            String[] a = first.split(","), b = second.split(",");
            int i = 0;
            while (i < Math.min(a.length, b.length) && a[i].equals(b[i])) i++;
            assertEquals(first, second, "the second song's codes diverge at code " + i + " of " + a.length);
        }
    }
}
