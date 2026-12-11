package org.liberationdata.fornax.hub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** {@link ModelCard}: the few keys of a model card's front matter Fornax4j reads, and nothing it can't read (#758). */
class ModelCardTest {
    @TempDir Path dir;

    static final String ENCODER = """
            ---
            license: apache-2.0
            base_model: Qwen/Qwen3-VL-4B-Instruct
            pipeline_tag: text-to-image
            tags:
              - text-encoder
              - "FLUX"
              - gguf   # a comment
            ---
            # A text encoder

            pipeline_tag: chat, said in the prose, isn't read
            """;

    @Test void readsThePipelineTagsAndBaseModel() {
        var card = ModelCard.parse(ENCODER).orElseThrow();
        assertEquals("text-to-image", card.pipelineTag());
        assertEquals(List.of("text-encoder", "flux", "gguf"), card.tags());
        assertEquals(List.of("Qwen/Qwen3-VL-4B-Instruct"), card.baseModels());
        assertTrue(card.textEncoder());
    }

    @Test void flowListsQuotesAndBlockListsAtTheKeysOwnIndent() {
        var card = ModelCard.parse("""
                ---
                pipeline_tag: 'image-to-image'
                tags: [text-encoder, "a, b"]
                base_model:
                - org/one
                - org/two
                library_name: gguf
                ---
                """).orElseThrow();
        assertEquals("image-to-image", card.pipelineTag());
        assertTrue(card.tags().contains("text-encoder"), card.tags().toString());
        assertEquals(List.of("org/one", "org/two"), card.baseModels());
        assertTrue(card.textEncoder());
    }

    @Test void aByteOrderMarkAndWindowsLineEndsAreRead() {
        var card = ModelCard.parse("﻿" + ENCODER.replace("\n", "\r\n")).orElseThrow();
        assertEquals("text-to-image", card.pipelineTag());
        assertEquals(List.of("text-encoder", "flux", "gguf"), card.tags());
    }

    @Test void noFrontMatterOrOneThatNeverClosesSaysNothing() {
        assertEquals(Optional.empty(), ModelCard.parse("# Just prose\npipeline_tag: text-to-image\n"));
        assertEquals(Optional.empty(), ModelCard.parse("---\npipeline_tag: text-to-image\ntags: [text-encoder]\n"));
        assertEquals(Optional.empty(), ModelCard.parse(""));
        assertEquals(Optional.empty(), ModelCard.parse(null));
        assertEquals(Optional.empty(), ModelCard.parse("# Title\n---\npipeline_tag: text-to-image\n---\n"), "after prose");
    }

    /** The Hub reads front matter after blank lines (its {@code ^\s*---}), so a card it shows as a text encoder's is one here too. */
    @Test void frontMatterAfterBlankLinesOrWithSpacesAfterItsDashesIsRead() {
        assertEquals("text-to-image", ModelCard.parse("\n  \n---  \npipeline_tag: text-to-image\n---\n").orElseThrow().pipelineTag());
    }

    @Test void aDocumentEndMarkClosesTheFrontMatterToo() {
        var card = ModelCard.parse("---\npipeline_tag: text-to-image\ntags: [text-encoder]\n...\nprose\n").orElseThrow();
        assertTrue(card.textEncoder());
    }

    @Test void oddButValidShapesNeverThrow() {
        var card = ModelCard.parse("""
                ---
                pipeline_tag: text-to-image
                tags: text-encoder
                model-index:
                  - name: x
                    tags: [not, these]
                base_model: [org/a, ]
                widget: "%s"
                ---
                """.formatted("y".repeat(200_000))).orElseThrow();
        assertEquals(List.of("text-encoder"), card.tags(), "a scalar is a list of one; a nested key isn't read");
        assertEquals(List.of("org/a"), card.baseModels());
        assertTrue(card.textEncoder());
        for (String odd : List.of("---\ntags:\n---\n", "---\ntags: [\n---\n", "---\ntags: []\n---\n", "---\ntags: '\n---\n",
                "---\n:\n---\n", "---\ntags: -\n---\n", "---\ntags:\n-\n- ''\n---\n"))
            assertDoesNotThrow(() -> ModelCard.parse(odd), odd);
    }

    @Test void malformedValuesAreNoneRatherThanAFailure() {
        var card = ModelCard.parse("""
                ---
                pipeline_tag: {a: b}
                tags: [text-encoder,
                  more]
                base_model:
                  adapter: org/one
                ---
                """).orElseThrow();
        assertNull(card.pipelineTag());
        assertEquals(List.of(), card.tags(), "a flow list over lines isn't read");
        assertEquals(List.of(), card.baseModels(), "a mapping isn't a list");
        assertFalse(card.textEncoder());
        var empty = ModelCard.parse("---\n---\n").orElseThrow();
        assertEquals(new ModelCard(null, List.of(), List.of()), empty);
    }

    @Test void aTextEncoderNeedsAnImagePipelineAndTheTag() {
        assertFalse(new ModelCard("text-generation", List.of("text-encoder"), List.of()).textEncoder());
        assertFalse(new ModelCard("text-to-image", List.of("flux"), List.of()).textEncoder());
        assertFalse(new ModelCard(null, List.of("text-encoder"), List.of()).textEncoder());
        assertTrue(new ModelCard("Text-To-Image", List.of("Text-Encoder"), List.of()).textEncoder());
    }

    @Test void aHugeCardIsntRead() throws Exception {
        String huge = ENCODER + "x".repeat((int) ModelCard.MAX_BYTES);
        assertEquals(Optional.empty(), ModelCard.parse(huge));
        assertEquals(Optional.empty(), ModelCard.read(Files.writeString(dir.resolve("README.md"), huge)));
        assertTrue(ModelCard.read(Files.writeString(dir.resolve("README.md"), ENCODER)).isPresent());
        assertEquals(Optional.empty(), ModelCard.read(dir.resolve("missing.md")));
    }

    @Test void aFilesCardIsItsSnapshotsReadme() throws Exception {
        Path snap = dir.resolve("models--org--Enc-GGUF/snapshots/" + "a".repeat(40));
        Path gguf = Files.createDirectories(snap.resolve("Q4")).resolve("enc-Q4_K_M.gguf");
        Files.writeString(gguf, "x");
        assertEquals(Optional.empty(), ModelCard.of(gguf), "no card pulled");
        Files.writeString(snap.resolve(ModelCard.FILE), ENCODER);
        assertTrue(ModelCard.of(gguf).orElseThrow().textEncoder());
        // a folder of one's own is no snapshot: a README beside a file there isn't its repo's card
        Path own = Files.createDirectories(dir.resolve("mine")).resolve("enc.gguf");
        Files.writeString(own, "x");
        Files.writeString(own.resolveSibling(ModelCard.FILE), ENCODER);
        assertEquals(Optional.empty(), ModelCard.of(own));
    }
}
