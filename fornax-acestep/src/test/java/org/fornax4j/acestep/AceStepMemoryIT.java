package org.fornax4j.acestep;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The headers' figures {@link AceStepMemoryTest} sizes the catalogue's sets with are the real files': read from each
 * set downloaded (headers only: nothing loads), with the tile fornax_acestep.cpp decodes at.
 */
class AceStepMemoryIT {
    @Test
    @Models(reads = "ace-step-turbo")   // one set at least, the smallest; any other one there is checked too
    void theRecordedShapesAreTheDownloadedFiles() {
        int checked = 0;
        for (var e : AceStepMemoryTest.SHAPES.entrySet()) {
            ModelSet set = ModelCatalog.require(e.getKey());
            if (!FornaxHub.standard().status(set).available()) continue;
            Map<String, Path> files = new HashMap<>();
            for (var p : set.parts()) files.put(p.role(), FornaxHub.standard().find(p).orElseThrow());
            var expected = e.getValue();
            assertEquals(new AceStepMemory.Shape(expected.lm(), expected.lmHeadBytes(), expected.ditHidden(), expected.ditFfn(),
                    expected.ditLayers(), expected.patch(), AceStepMemory.VAE_CHUNK), AceStepMemory.shape(files), set.id());
            checked++;
        }
        assumeTrue(checked > 0, "no ACE-Step set downloaded: fornax pull ace-step-turbo");
    }

    /**
     * The lyric LM tokenizes text as the text encoder does, which {@link AceStepMemory#lyricTokens} bounds a set with
     * the LM's lyrics by: the same merges, and the same tokens (the one's a prefix of the other's: the LM's may go on to
     * its audio codes'), as acestep.cpp's {@code bpe.h} reads them ({@code tokenizer.ggml.merges} and
     * {@code tokenizer.ggml.tokens}).
     */
    @Test
    @Models(reads = "ace-step")
    void theLmTokenizesAsTheTextEncoderDoes() throws Exception {
        ModelSet set = ModelCatalog.require("ace-step");
        assumeTrue(FornaxHub.standard().status(set).available(), "ace-step isn't downloaded: fornax pull ace-step");
        Path lm = FornaxHub.standard().find(set.part("lm").orElseThrow()).orElseThrow();
        Path text = FornaxHub.standard().find(set.part("text_encoder").orElseThrow()).orElseThrow();
        assertEquals(strings(text, "tokenizer.ggml.merges"), strings(lm, "tokenizer.ggml.merges"));
        List<String> lmTokens = strings(lm, "tokenizer.ggml.tokens"), textTokens = strings(text, "tokenizer.ggml.tokens");
        int common = Math.min(lmTokens.size(), textTokens.size());
        assertTrue(common > 150_000, "tokens: " + common);
        assertEquals(textTokens.subList(0, common), lmTokens.subList(0, common));
    }

    /** A GGUF's array of strings under this key, read from its header. */
    static List<String> strings(Path gguf, String key) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(gguf), 1 << 16))) {
            in.skipNBytes(8);   // the magic and the version
            u64(in);            // the tensors
            long keys = u64(in);
            for (long k = 0; k < keys; k++) {
                String name = string(in);
                int type = (int) u32(in);
                if (type != 9) { skip(in, type); continue; }
                int of = (int) u32(in);
                long n = u64(in);
                if (!name.equals(key)) { for (long i = 0; i < n; i++) skip(in, of); continue; }
                assertEquals(8, of, key + ": strings");
                List<String> out = new ArrayList<>();
                for (long i = 0; i < n; i++) out.add(string(in));
                return out;
            }
        }
        throw new AssertionError("no " + key + " in " + gguf.getFileName());
    }

    private static final int[] SIZE = {1, 1, 2, 2, 4, 4, 4, 1, 0, 0, 8, 8, 8};

    private static void skip(DataInputStream in, int type) throws IOException {
        if (type == 8) in.skipNBytes(u64(in));
        else if (type == 9) { int of = (int) u32(in); long n = u64(in); for (long i = 0; i < n; i++) skip(in, of); }
        else in.skipNBytes(SIZE[type]);
    }

    private static String string(DataInputStream in) throws IOException {
        return new String(in.readNBytes(Math.toIntExact(u64(in))), StandardCharsets.UTF_8);
    }

    private static long u32(DataInputStream in) throws IOException { return Integer.toUnsignedLong(Integer.reverseBytes(in.readInt())); }

    private static long u64(DataInputStream in) throws IOException { return Long.reverseBytes(in.readLong()); }
}
