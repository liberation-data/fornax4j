package org.liberationdata.fornax.onnx;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Byte-level BPE on a vocabulary small enough to follow by hand. Florence-2's own tokenizer is checked against
 * transformers' in {@code Florence2Test}.
 */
class ByteLevelBpeTest {

    /** a, b and space (written Ġ, as byte-level BPE writes byte 0x20), merged into ab and Ġab; two added tokens. */
    static final String TINY = """
            {"normalizer": null,
             "pre_tokenizer": {"type": "ByteLevel", "add_prefix_space": false, "trim_offsets": true, "use_regex": true},
             "decoder": {"type": "ByteLevel", "add_prefix_space": true, "trim_offsets": true, "use_regex": true},
             "added_tokens": [
               {"id": 5, "content": "<x>", "single_word": false, "lstrip": false, "rstrip": false, "special": true},
               {"id": 6, "content": "<y>", "single_word": false, "lstrip": true, "rstrip": false, "special": true}],
             "model": {"type": "BPE", "dropout": null, "continuing_subword_prefix": "", "end_of_word_suffix": "",
               "vocab": {"a": 0, "b": 1, "Ġ": 2, "ab": 3, "Ġab": 4},
               "merges": ["a b", ["Ġ", "ab"]]}}""";

    @Test
    void mergesByRankAndFindsAddedTokensFirst() {
        var bpe = ByteLevelBpe.fromTokenizerJson(TINY);
        assertArrayEquals(new long[] {3, 4, 5}, bpe.encode("ab ab<x>"));
        assertArrayEquals(new long[] {0, 2, 1}, bpe.encode("a b"), "a merge needs both halves in one piece");
        // <y> takes the space before it
        assertArrayEquals(new long[] {0, 6, 1}, bpe.encode("a <y>b"));
        assertEquals("ab ab<x>", bpe.decode(new long[] {3, 4, 5}));
        assertEquals(5, bpe.id("<x>"));
        assertEquals(4, bpe.id("Ġab"));
        assertEquals(-1, bpe.id("c"));
        assertThrows(IllegalArgumentException.class, () -> bpe.decode(new long[] {7}));
        assertThrows(IllegalStateException.class, () -> bpe.encode("c"), "a byte the vocabulary doesn't have");
    }

    /** é is two bytes, written Ã©; two added tokens where one starts the other. */
    static final String ACCENT = """
            {"normalizer": null, "pre_tokenizer": {"type": "ByteLevel", "add_prefix_space": false}, "decoder": {"type": "ByteLevel"},
             "added_tokens": [
               {"id": 3, "content": "<a>", "single_word": false, "lstrip": false, "rstrip": false, "special": true},
               {"id": 4, "content": "<a>b", "single_word": false, "lstrip": false, "rstrip": false, "special": true}],
             "model": {"type": "BPE", "vocab": {"Ã": 0, "©": 1, "Ã©": 2}, "merges": ["Ã ©"]}}""";

    @Test
    void bytesOfOneCharacterMergeAndTheLongestAddedTokenWins() {
        var bpe = ByteLevelBpe.fromTokenizerJson(ACCENT);
        assertArrayEquals(new long[0], bpe.encode(""));
        assertArrayEquals(new long[] {2}, bpe.encode("é"));
        assertArrayEquals(new long[] {4, 3}, bpe.encode("<a>b<a>"));
        assertEquals("é", bpe.decode(new long[] {2}));
        assertEquals("\uFFFD", bpe.decode(new long[] {0}), "half a character is malformed UTF-8");
        assertEquals("", bpe.decode(new long[0]));
    }

    @Test
    void anyOtherConfigurationIsRefused() {
        for (String odd : List.of(
                TINY.replace("\"normalizer\": null", "\"normalizer\": {\"type\": \"NFC\"}"),
                TINY.replace("\"add_prefix_space\": false", "\"add_prefix_space\": true"),
                TINY.replaceFirst("\"use_regex\": true", "\"use_regex\": false"),
                TINY.replace("\"decoder\": {\"type\": \"ByteLevel\"", "\"decoder\": {\"type\": \"WordPiece\""),
                TINY.replace("\"type\": \"BPE\"", "\"type\": \"WordPiece\""),
                TINY.replace("\"dropout\": null", "\"dropout\": 0.1"),
                TINY.replace("\"continuing_subword_prefix\": \"\"", "\"continuing_subword_prefix\": \"##\""),
                TINY.replace("\"end_of_word_suffix\": \"\"", "\"end_of_word_suffix\": \"</w>\""),
                TINY.replace("\"dropout\": null", "\"dropout\": null, \"byte_fallback\": true"),
                TINY.replace("\"dropout\": null", "\"dropout\": null, \"ignore_merges\": true"),
                TINY.replace("\"single_word\": false, \"lstrip\": true", "\"single_word\": true, \"lstrip\": true"))) {
            assertThrows(IllegalArgumentException.class, () -> ByteLevelBpe.fromTokenizerJson(odd), odd);
        }
    }

    /**
     * The whitespace an added token's lstrip and rstrip take: Rust's {@code char::is_whitespace}, Unicode's White_Space,
     * which is neither Java's isWhitespace nor Python's isspace (that has U+001C to U+001F as well).
     */
    @Test
    void whiteSpaceIsUnicodes() {
        for (char c : "\t\n\u000b\f\r \u0085        　".toCharArray()) {
            assertEquals(true, ByteLevelBpe.whiteSpace(c), Integer.toHexString(c));
        }
        for (char c : "a​᠎\u001c".toCharArray()) assertEquals(false, ByteLevelBpe.whiteSpace(c), Integer.toHexString(c));
    }

    @Test
    void bytesAreWrittenAsGpt2sPrintableCharacters() {
        assertEquals("ĠhÃ©", ByteLevelBpe.bytesAsChars(" hé"));
        assertEquals("ĊĀ", ByteLevelBpe.bytesAsChars("\n\u0000"));
    }
}
