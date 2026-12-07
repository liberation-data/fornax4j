package org.liberationdata.fornax.hub;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.hub.ModelSet.Part;
import org.liberationdata.fornax.hub.ModelSet.Source;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ModelCatalogTest {
    /** A catalogue model is the same files on every pull: each at a commit, with the sha256 its download must have. */
    @Test void everyFileIsPinnedToACommitAndItsHash() {
        for (ModelSet m : ModelCatalog.all())
            for (Part p : m.parts())
                for (Source s : p.sources())
                    assertTrue(s.pinned(), m.id() + ": " + s.repo() + " " + s.file() + " follows " + s.revision()
                            + (s.sha256() == null ? ", with no sha256" : ""));
    }

    @Test void aRepoIsAtOneCommitAndAFileHasOneHash() {
        Map<String, String> commits = new HashMap<>(), hashes = new HashMap<>();
        for (ModelSet m : ModelCatalog.all())
            for (Part p : m.parts())
                for (Source s : p.sources()) {
                    assertEquals(commits.computeIfAbsent(s.repo(), r -> s.revision()), s.revision(), s.repo());
                    assertEquals(hashes.computeIfAbsent(s.repo() + " " + s.file(), f -> s.sha256()), s.sha256(), s.file());
                }
    }

    @Test void namesAreUnique() {
        Set<String> seen = new HashSet<>();
        for (ModelSet m : ModelCatalog.all()) {
            assertTrue(seen.add(m.id().toLowerCase(Locale.ROOT)), m.id());
            for (String a : m.aliases()) assertTrue(seen.add(a.toLowerCase(Locale.ROOT)), a);
        }
    }

    @Test void fornaxStudiosIdsAndTheClisNamesBothFindASet() {
        for (String studio : List.of("image:flux2-klein", "image:qwen-image-2512", "song:acestep-turbo", "song:acestep-turbo-lm4b",
                "song:acestep-xl-turbo", "song:yue2-3b", "video:ltx-2.5-distilled", "video:ltx-2.5-dev", "vision:qwen3-vl-4b",
                "vision:paddleocr-vl", "vision:medgemma-4b", "vision:ocria-1", "vision:glm-ocr", "vision:lightonocr-2-1b"))
            assertTrue(ModelCatalog.byName(studio).isPresent(), studio);
        for (String cli : List.of("qwen3-0.6b", "qwen3-4b", "ace-step", "ace-step-xl", "yue2", "flux2-klein", "qwen-image", "qwen-image-edit"))
            assertTrue(ModelCatalog.byName(cli).isPresent(), cli);
        assertEquals("flux2-klein", ModelCatalog.require("IMAGE:FLUX2-KLEIN").id());
        var e = assertThrows(IllegalArgumentException.class, () -> ModelCatalog.require("nope"));
        assertTrue(e.getMessage().contains("qwen3-4b"));
    }

    @Test void theCliAceStepHasTheLyricLmAndStudiosTurboDoesNot() {
        assertEquals(List.of("lm", "text_encoder", "dit", "vae"), roles("ace-step"));
        assertEquals(List.of("text_encoder", "dit", "vae"), roles("song:acestep-turbo"));
        assertEquals("acestep-v15-xl-turbo-Q8_0.gguf", ModelCatalog.require("ace-step-xl").part("dit").orElseThrow().primary().file());
    }

    @Test void theSmallOcrModelsAreVisionSetsWithNothingToFlag() {
        for (String ocr : List.of("glm-ocr", "lightonocr-2-1b")) {
            assertEquals(Kind.VISION, ModelCatalog.require(ocr).kind(), ocr);
            assertEquals(List.of("gguf", "mmproj"), roles(ocr), ocr);
            assertNull(ModelCatalog.require(ocr).license(), ocr);   // MIT and Apache-2.0
        }
    }

    @Test void ltxIsFiveGatedPartsAndCanDropItsAudioVae() {
        ModelSet ltx = ModelCatalog.require("ltx-2.5-distilled");
        assertEquals(Kind.VIDEO, ltx.kind());
        assertTrue(ltx.gated());
        assertEquals(List.of("diffusion_model", "llm", "vae", "audio_vae", "upscaler"), roles("ltx-2.5-distilled"));
        ModelSet silent = ltx.without("audio_vae", "+silent", " (no audio)");
        assertEquals("ltx-2.5-distilled+silent", silent.id());
        assertEquals(4, silent.parts().size());
        assertTrue(silent.part("audio_vae").isEmpty());
        assertTrue(silent.gated());
        assertThrows(IllegalArgumentException.class, () -> silent.without("audio_vae", "", ""));
    }

    @Test void imageSetsHaveTheStepsAndGuidanceTheyAreTunedFor() {
        assertEquals(20, ModelCatalog.imageSteps(ModelCatalog.require("flux2-klein")));
        assertEquals(4.0, ModelCatalog.imageCfg(ModelCatalog.require("flux2-klein")));
        assertEquals(2.5, ModelCatalog.imageCfg(ModelCatalog.require("qwen-image-edit")));
        assertEquals(8, ModelCatalog.imageSteps(ModelCatalog.require("image:z-image-turbo")));
        assertEquals(1.0, ModelCatalog.imageCfg(ModelCatalog.require("z-image-turbo")));
        assertEquals(List.of("diffusion_model", "vae", "llm"), roles("z-image-turbo"));
        assertEquals(8, ModelCatalog.imageSteps(ModelCatalog.require("image:ernie-image-turbo")));
        assertEquals(1.0, ModelCatalog.imageCfg(ModelCatalog.require("ernie-image-turbo")));
        assertEquals(List.of("diffusion_model", "vae", "llm"), roles("ernie-image-turbo"));
        // the FLUX.2 VAE is klein's own file, so pulling one brings it for the other
        assertEquals(ModelCatalog.require("flux2-klein").part("vae").orElseThrow().primary(),
                ModelCatalog.require("ernie-image-turbo").part("vae").orElseThrow().primary());
    }

    @Test void theLargerChatAndVisionModelsAreThereAndQwen35DefaultsToNoThinking() {
        for (String v : List.of("qwen3.5-4b", "qwen3.5-9b", "gemma4-e4b", "gemma4-26b", "qwen3.8-27b", "inkling-2-mini")) {
            ModelSet m = ModelCatalog.require("vision:" + v);
            assertEquals(Kind.VISION, m.kind());
            assertEquals(List.of("gguf", "mmproj"), roles(v));
            assertNull(m.license(), v);   // Apache-2.0: nothing to flag
        }
        assertEquals(Kind.CHAT, ModelCatalog.require("gpt-oss-120b").kind());
        assertEquals(Kind.CHAT, ModelCatalog.require("gpt-oss-20b").kind());
        assertNull(ModelCatalog.require("gpt-oss-20b").license());   // Apache-2.0: nothing to flag
        assertFalse(ModelCatalog.thinksTooLong("gpt-oss-20b"));     // its effort, not thinking, says how long
        assertEquals(Kind.CHAT, ModelCatalog.require("qwen3-coder-30b").kind());
        assertNull(ModelCatalog.require("qwen3-coder-30b").license());   // Apache-2.0: nothing to flag
        for (String llama : List.of("llama3.2-3b", "llama3.1-8b")) {
            assertEquals(Kind.CHAT, ModelCatalog.require(llama).kind(), llama);
            assertFalse(ModelCatalog.thinksTooLong(llama), llama);   // no reasoning to turn off
        }
        // Llama 4 Scout: its IQ4_XS in two files, both pinned so a pull fetches both, then its mmproj
        ModelSet scout = ModelCatalog.require("vision:llama4-scout");
        assertEquals(Kind.VISION, scout.kind());
        String second = "IQ4_XS/Llama-4-Scout-17B-16E-Instruct-IQ4_XS-00002-of-00002.gguf";
        assertEquals(List.of("gguf", second, "mmproj"), roles("llama4-scout"));
        assertEquals(second, scout.part(second).orElseThrow().primary().file());
        assertTrue(ModelCatalog.source("unsloth/Llama-4-Scout-17B-16E-Instruct-GGUF", second).isPresent());
        for (String mt : List.of("hy-mt3-1.8b", "hy-mt3-7b")) {   // translation models are chat models asked to translate
            assertEquals(Kind.CHAT, ModelCatalog.require(mt).kind(), mt);
            assertNull(ModelCatalog.require(mt).license(), mt);   // plain Apache-2.0 (the repos' LICENSE.txt): nothing to flag
        }
        assertTrue(ModelCatalog.thinksTooLong("qwen3.5-4b"));
        assertTrue(ModelCatalog.thinksTooLong("vision:qwen3.5-9b"));
        assertTrue(ModelCatalog.thinksTooLong("ocria-1"));
        assertFalse(ModelCatalog.thinksTooLong("gemma4-26b"));
        assertFalse(ModelCatalog.thinksTooLong("qwen3-coder-30b"));   // no reasoning to turn off
        assertFalse(ModelCatalog.thinksTooLong("qwen3.8-27b"));   // with thinking on, it reasons briefly, then answers
        assertFalse(ModelCatalog.thinksTooLong(null));
        assertFalse(ModelCatalog.thinksTooLong("nope"));
    }

    /**
     * Qwen3 4B Instruct 2507's template takes thinking, but the model doesn't think; the catalogue's other chat models
     * that llama.cpp says think do. Llama 4 Scout's template takes tools, but the pinned llama.cpp can't parse its
     * calls. A set that isn't the catalogue's, even under its id, isn't known.
     */
    @Test void onlyTheCataloguesOwnSetsLoseTemplateTraits() {
        assertEquals(Set.of(Capability.THINKING), ModelCatalog.withoutTraits(ModelCatalog.require("qwen3-4b")));
        // Llama 4 Scout's tool calls aren't parsed by the pinned llama.cpp (MetaLlamaIT)
        assertEquals(Set.of(Capability.TOOLS), ModelCatalog.withoutTraits(ModelCatalog.require("llama4-scout")));
        for (String id : List.of("qwen3-0.6b", "gpt-oss-120b", "qwen3-vl-4b", "ocria-1", "qwen3.5-4b", "gemma4-26b",
                "inkling-2-mini", "llama3.2-3b", "llama3.1-8b"))
            assertEquals(Set.of(), ModelCatalog.withoutTraits(ModelCatalog.require(id)), id);
        ModelSet qwen = ModelCatalog.require("qwen3-4b");
        var lookalike = ModelSet.of(qwen.id(), Kind.CHAT, qwen.title(), qwen.engine(), Part.of("gguf", "someone/else", "q.gguf"));
        assertEquals(Set.of(), ModelCatalog.withoutTraits(lookalike), "not the catalogue's set");
    }

    @Test void licensesThatLimitUseAreSaid() {
        assertTrue(ModelCatalog.require("yue2").license().startsWith("CC BY-NC 4.0"));
        assertTrue(ModelCatalog.require("medgemma-4b").license().startsWith("Health AI Developer Foundations"));
        assertTrue(ModelCatalog.require("ocria-1").license().contains("not open source"));
        assertTrue(ModelCatalog.require("ocria-1").license().contains("LlamaParse"));
        assertNull(ModelCatalog.require("qwen3-4b").license());
        // Meta's Llama: its Community License, which Studio shows before a download, as it does other limits
        assertTrue(ModelCatalog.require("llama3.1-8b").license().startsWith("Llama 3.1 Community License"));
        assertTrue(ModelCatalog.require("llama3.2-3b").license().startsWith("Llama 3.2 Community License"));
        for (String llama : List.of("llama3.1-8b", "llama3.2-3b", "llama4-scout")) {
            assertTrue(ModelCatalog.require(llama).license().contains("700 million monthly active users"), llama);
            assertTrue(ModelCatalog.require(llama).license().contains("\"Built with Llama\""), llama);
            assertFalse(ModelCatalog.require(llama).gated(), llama);   // an ungated copy of the weights
        }
        assertTrue(ModelCatalog.require("llama4-scout").license().contains("EU"));   // its multimodal models' terms
        assertFalse(ModelCatalog.require("llama3.2-3b").license().contains("EU"));   // text only: they don't apply
        assertTrue(ModelCatalog.all().stream().filter(ModelSet::gated).allMatch(m -> m.kind() == Kind.VIDEO));
    }

    @Test void transcriptionIsWhisperFirstThenQwen3AsrWithItsMmproj() {
        assertEquals(List.of("whisper-large-v3-turbo", "whisper-base.en", "qwen3-asr-0.6b", "qwen3-asr-1.7b"),
                ModelCatalog.of(Kind.TRANSCRIPTION).stream().map(ModelSet::id).toList());
        for (String id : List.of("qwen3-asr-0.6b", "qwen3-asr-1.7b")) {
            assertEquals("llama.cpp", ModelCatalog.require(id).engine());
            assertEquals(List.of("gguf", "mmproj"), roles(id));
        }
        assertEquals(List.of("model"), roles("whisper-base.en"));
        // Fornax Studio's ids find them too, as its other kinds' do
        for (var s : ModelCatalog.of(Kind.TRANSCRIPTION))
            assertEquals(s, ModelCatalog.require("transcription:" + s.id()), s.id());
    }

    @Test void everyKindHasASet() {
        for (Kind k : Kind.values()) assertFalse(ModelCatalog.of(k).isEmpty(), k.toString());
    }

    @Test void qwenImageAcceptsItsTextEncoderFromEitherRepo() {
        Part llm = ModelCatalog.require("qwen-image").part("llm").orElseThrow();
        assertEquals(2, llm.sources().size());
        assertEquals("Comfy-Org/Qwen-Image_ComfyUI", llm.primary().repo());
        assertTrue(llm.uses("Comfy-Org/HunyuanVideo_1.5_repackaged", "split_files/text_encoders/qwen_2.5_vl_7b_fp8_scaled.safetensors"));
    }

    @Test void aSetRejectsNonsense() {
        assertThrows(IllegalArgumentException.class, () -> Part.of("x", "not-a-repo", "f"));
        assertThrows(IllegalArgumentException.class, () -> Part.of("x", "a/b", "../../etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> ModelSet.of("x", Kind.CHAT, "x", "e", Part.of("a", "a/b", "f"), Part.of("a", "a/b", "g")));
        assertEquals("main", Part.of("x", "a/b", "f").primary().revision());
    }

    private static List<String> roles(String name) { return ModelCatalog.require(name).parts().stream().map(Part::role).toList(); }

    @Test void qwenImageEditNeedsAReferenceImageAndKleinMayHaveSome() {
        for (ModelSet m : ModelCatalog.of(Kind.IMAGE)) {
            assertEquals(m.id().equals("qwen-image-edit"), ModelCatalog.needsRefImage(m), m.id());
            assertEquals(m.id().equals("qwen-image-edit") || m.id().equals("flux2-klein"), ModelCatalog.takesRefImages(m), m.id());
        }
    }

    /** The kinds the server has no endpoint for: these run from Java, so the server neither lists nor loads them. */
    @Test void songsVideoDetectionSegmentationAndVadHaveNoServerEndpoint() {
        assertEquals(Set.of(Kind.SONG, Kind.VIDEO, Kind.DETECTION, Kind.SEGMENTATION, Kind.VAD),
                Set.copyOf(java.util.Arrays.stream(Kind.values()).filter(k -> !ModelCatalog.hasServerEndpoint(k)).toList()));
    }
}
