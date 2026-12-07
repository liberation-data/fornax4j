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
     * Lyrics past the 8192 characters a request may have are refused before the engine runs (#505); lyrics within them
     * that fill the LM's 8192-token context fail the call with a {@link ContextFullException} (the server's 400
     * context_length_exceeded): 7000 of a rare letter, ꙮ (U+A66E), each one character and more than one token (3500
     * musical symbols, two characters each, took only 7059 tokens and fit). Longer lyrics than the context holds were
     * sampled from logits nothing had computed; ones it just holds ended the process when the codes filled the rest.
     * Neither refusal changes the next song.
     */
    @Test
    void lyricsThatFillTheContextFailTheCall() {
        AceStepReferencesIT.assumeLibrary();
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require("ace-step")).available(),
                "ace-step not downloaded: fornax pull ace-step");
        try (var model = new AceStepModel("ace-step")) {
            String first = codes(model.generate(REQUEST));
            var tooLong = assertThrows(IllegalArgumentException.class, () -> model.generate(REQUEST.replace("[Verse 1]", "la ".repeat(12000))));
            assertFalse(tooLong instanceof ContextFullException, tooLong.getMessage());
            System.out.println("12000 words: " + tooLong.getMessage());
            var full = assertThrows(ContextFullException.class, () -> model.generate(REQUEST.replace("[Verse 1]", "\uA66E".repeat(7000))));
            System.out.println("7000 letters: " + full.getMessage());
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
