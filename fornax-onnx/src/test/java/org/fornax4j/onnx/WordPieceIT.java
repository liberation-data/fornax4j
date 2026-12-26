package org.fornax4j.onnx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.Json;

/**
 * {@link WordPiece} against Hugging Face's tokenizers on MiniLM's tokenizer.json: the expected ids in
 * minilm-token-ids.json were made by {@code tokenizers} 0.22.2 (accents, CJK, emoji, odd whitespace and controls,
 * long words, over-length input, a word-final capital sigma). Needs MiniLM at its pinned commit in the Hugging Face
 * cache.
 */
@Models(reads = "sentence-transformers/all-MiniLM-L6-v2/tokenizer.json@1110a243fdf4706b3f48f1d95db1a4f5529b4d41")
class WordPieceIT {

    static final Path TOKENIZER = OrtSessionIT.MINILM.getParent().getParent().resolve("tokenizer.json");

    @Test
    @SuppressWarnings("unchecked")
    void idsMatchHuggingFaceTokenizers() throws Exception {
        assumeTrue(Files.exists(TOKENIZER), "MiniLM's tokenizer isn't in the HF cache");
        var wp = WordPiece.fromTokenizerJson(TOKENIZER);
        String json;
        try (InputStream in = WordPieceIT.class.getResourceAsStream("/minilm-token-ids.json")) {
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        var cases = (List<Map<String, Object>>) ((Map<String, Object>) Json.parse(json)).get("cases");
        var failures = new ArrayList<String>();
        for (var c : cases) {
            String text = (String) c.get("text");
            long[] expected = ((List<Object>) c.get("ids")).stream().mapToLong(o -> ((Number) o).longValue()).toArray();
            long[] got = wp.encode(text).ids();
            if (!Arrays.equals(expected, got)) {
                failures.add(text.length() > 60 ? text.substring(0, 60) + "..." : text);
                failures.add("  expected " + Arrays.toString(expected));
                failures.add("  got      " + Arrays.toString(got));
            }
        }
        failures.forEach(System.out::println);
        assertEquals(0, failures.size() / 3, "cases that differ out of " + cases.size());
    }
}
