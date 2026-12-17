package org.fornax4j.onnx;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link WordPiece} on a tiny vocabulary, and the tokenizer.json files it refuses; {@link WordPieceIT} has MiniLM's. */
class WordPieceTest {

    static final String TEMPLATE = """
            {"type": "TemplateProcessing",
             "single": [{"SpecialToken": {"id": "[CLS]", "type_id": 0}}, {"Sequence": {"id": "A", "type_id": 0}},
                        {"SpecialToken": {"id": "[SEP]", "type_id": 0}}],
             "special_tokens": {"[CLS]": {"id": "[CLS]", "ids": [2], "tokens": ["[CLS]"]},
                                "[SEP]": {"id": "[SEP]", "ids": [3], "tokens": ["[SEP]"]}}}""";

    static String tokenizer(String normalizer, int maxLength) {
        return tokenizer(normalizer, maxLength, TEMPLATE);
    }

    static String tokenizer(String normalizer, int maxLength, String postProcessor) {
        return """
                {"truncation": {"max_length": %d},
                 "normalizer": %s,
                 "post_processor": %s,
                 "pre_tokenizer": {"type": "BertPreTokenizer"},
                 "model": {"type": "WordPiece", "unk_token": "[UNK]", "continuing_subword_prefix": "##",
                           "max_input_chars_per_word": 8,
                           "vocab": {"[PAD]": 0, "[UNK]": 1, "[CLS]": 2, "[SEP]": 3, "play": 4, "##ing": 5, "!": 6,
                                     "cafe": 7}}}
                """.formatted(maxLength, normalizer, postProcessor);
    }

    static final String UNCASED = """
            {"type": "BertNormalizer", "clean_text": true, "handle_chinese_chars": true, "strip_accents": null,
             "lowercase": true}""";

    @Test
    void piecesUnknownWordsAndTruncation(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("tokenizer.json");
        Files.writeString(file, tokenizer(UNCASED, 512));
        var wp = WordPiece.fromTokenizerJson(file);
        // "Café" loses its accent and case; "plays" has no "##s", so the whole word is [UNK]; so is an over-long word.
        var e = wp.encode("PLAYING Café! plays playingplaying");
        assertArrayEquals(new long[] {2, 4, 5, 7, 6, 1, 1, 3}, e.ids());
        assertArrayEquals(new long[] {1, 1, 1, 1, 1, 1, 1, 1}, e.attentionMask());
        assertArrayEquals(new long[8], e.typeIds());

        Files.writeString(file, tokenizer(UNCASED, 4));
        assertArrayEquals(new long[] {2, 4, 5, 3}, WordPiece.fromTokenizerJson(file).encode("playing cafe").ids());
    }

    @Test
    void anyOtherConfigurationIsRefused(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("tokenizer.json");
        for (String normalizer : new String[] {
                UNCASED.replace("\"lowercase\": true", "\"lowercase\": false"),
                UNCASED.replace("\"strip_accents\": null", "\"strip_accents\": false"),
                UNCASED.replace("BertNormalizer", "NFC"),
                "null"}) {
            Files.writeString(file, tokenizer(normalizer, 512));
            assertThrows(IllegalArgumentException.class, () -> WordPiece.fromTokenizerJson(file), normalizer);
        }
    }

    @Test
    void postProcessorMustBeBertsClsSep(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("tokenizer.json");
        Files.writeString(file, tokenizer(UNCASED, 512,
                "{\"type\": \"BertProcessing\", \"cls\": [\"[CLS]\", 2], \"sep\": [\"[SEP]\", 3]}"));
        assertArrayEquals(new long[] {2, 4, 3}, WordPiece.fromTokenizerJson(file).encode("play").ids());
        for (String post : new String[] {
                "null",
                "{\"type\": \"RobertaProcessing\", \"cls\": [\"[CLS]\", 2], \"sep\": [\"[SEP]\", 3]}",
                "{\"type\": \"BertProcessing\", \"cls\": [\"[CLS]\", 0], \"sep\": [\"[SEP]\", 3]}",
                TEMPLATE.replace("\"ids\": [3]", "\"ids\": [0]"),
                TEMPLATE.replace("{\"SpecialToken\": {\"id\": \"[CLS]\", \"type_id\": 0}}, {\"Sequence\"", "{\"Sequence\"")}) {
            Files.writeString(file, tokenizer(UNCASED, 512, post));
            assertThrows(IllegalArgumentException.class, () -> WordPiece.fromTokenizerJson(file), post);
        }
    }

    /** A tokenizer.json nested a million deep is refused as any other unreadable one is, not a StackOverflowError. */
    @Test
    void aDeeplyNestedFileIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> WordPiece.fromTokenizerJson("{\"model\": " + "[".repeat(1_000_000)));
    }
}
