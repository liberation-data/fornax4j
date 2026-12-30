package org.fornax4j.hub;

import org.junit.jupiter.api.Test;
import org.fornax4j.api.Capability;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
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
        for (String r1 : List.of("deepseek-r1-8b", "deepseek-r1-14b", "deepseek-r1-32b")) {
            assertEquals(Kind.CHAT, ModelCatalog.require(r1).kind(), r1);
            assertNull(ModelCatalog.require(r1).license(), r1);   // MIT, from Apache-2.0 Qwen bases: nothing to flag
            assertFalse(ModelCatalog.thinksTooLong(r1), r1);       // its reasoning can't be turned off, so nothing to default
        }
        // Granite 4.2 8B: one GGUF, Apache-2.0; it reasons, calls tools, and its thinking switches off, so nothing to default
        assertEquals(Kind.CHAT, ModelCatalog.require("granite-4.2-8b").kind());
        assertEquals(List.of("gguf"), roles("granite-4.2-8b"));
        assertNull(ModelCatalog.require("granite-4.2-8b").license());   // Apache-2.0: nothing to flag
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING),
                ModelCatalog.declared(ModelCatalog.require("granite-4.2-8b")));
        assertFalse(ModelCatalog.thinksTooLong("granite-4.2-8b"));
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
        // Qwen4 35B-A3B: its Q4_K_M in three files, each a part, which pulling it fetches; reasons briefly too
        ModelSet qwen4 = ModelCatalog.require("vision:qwen4-35b");
        assertEquals(Kind.VISION, qwen4.kind());
        assertEquals(List.of("gguf", "Qwen4-35B-A3B-Q4_K_M-00002-of-00003.gguf", "Qwen4-35B-A3B-Q4_K_M-00003-of-00003.gguf",
                "mmproj"), roles("qwen4-35b"));
        assertEquals("Qwen4-35B-A3B-Q4_K_M-00001-of-00003.gguf", qwen4.part("gguf").orElseThrow().primary().file());
        assertNull(qwen4.license());   // Apache-2.0: nothing to flag
        assertEquals(Set.of(Capability.CHAT, Capability.VISION, Capability.TOOLS, Capability.THINKING),
                ModelCatalog.declared(qwen4));
        assertFalse(ModelCatalog.thinksTooLong("qwen4-35b"));
        assertFalse(ModelCatalog.thinksTooLong(null));
        assertFalse(ModelCatalog.thinksTooLong("nope"));
    }

    /**
     * gemma4-e4b-q4 (#1403) is gemma4-e4b's Q4_0 model alone: the same repo and commit, one gguf part and no mmproj, so
     * a text-only chat set. It declares chat, tools and thinking, as gemma4-e4b does, but not images or audio, which need
     * the mmproj it hasn't got.
     */
    @Test void gemma4E4bQ4IsGemma4E4bsQ4_0AloneForText() {
        ModelSet q4 = ModelCatalog.require("gemma4-e4b-q4");
        assertEquals(Kind.CHAT, q4.kind());
        assertEquals("Gemma 4 E4B (Q4_0, text only)", q4.title());
        assertEquals("llama.cpp", q4.engine());
        assertEquals(List.of("gguf"), roles("gemma4-e4b-q4"));
        Source gguf = q4.part("gguf").orElseThrow().primary();
        Source q8 = ModelCatalog.require("gemma4-e4b").part("gguf").orElseThrow().primary();
        assertEquals(List.of(q8.repo(), q8.revision()), List.of(gguf.repo(), gguf.revision()));
        assertEquals("gemma-4-E4B-it-Q4_0.gguf", gguf.file());
        assertEquals("a555b900214b477d8880e7832e0b8925e139b0159640036b09fe472b6f2097f2", gguf.sha256());
        assertNull(q4.license());   // Apache-2.0: nothing to flag
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING), ModelCatalog.declared(q4));
        Set<Capability> e4b = new HashSet<>(ModelCatalog.declared(ModelCatalog.require("gemma4-e4b")));
        e4b.removeAll(Set.of(Capability.VISION, Capability.AUDIO_INPUT));
        assertEquals(e4b, ModelCatalog.declared(q4), "gemma4-e4b's, less what its mmproj gives");
        assertEquals(Set.of(Capability.GENERIC_TOOLS), ModelCatalog.withoutTraits(q4));
        assertFalse(ModelCatalog.thinksTooLong("gemma4-e4b-q4"));
        assertTrue(q4.aliases().isEmpty(), "not a vision set, so no vision: alias");
    }

    /**
     * Qwen3 4B Instruct 2507's template takes thinking, but the model doesn't think; the catalogue's other chat models
     * that llama.cpp says think do. withoutTraits is what a template could give that the catalogue doesn't declare. A
     * set that isn't the catalogue's, even under its id, isn't known.
     */
    @Test void onlyTheCataloguesQwen3Instruct2507IsKnownNotToThink() {
        assertTrue(ModelCatalog.withoutTraits(ModelCatalog.require("qwen3-4b")).contains(Capability.THINKING));
        for (String id : List.of("qwen3-0.6b", "gpt-oss-120b", "ocria-1", "qwen3.5-4b", "gemma4-26b", "inkling-2-mini"))
            assertFalse(ModelCatalog.withoutTraits(ModelCatalog.require(id)).contains(Capability.THINKING), id);
        assertEquals(Set.of(Capability.GENERIC_TOOLS, Capability.THINKING),
                ModelCatalog.withoutTraits(ModelCatalog.require("qwen3-4b")));
        assertEquals(Set.of(Capability.THINKING), ModelCatalog.withoutTraits(ModelCatalog.require("hy-mt3-7b")));
        assertEquals(Set.of(Capability.TOOLS, Capability.GENERIC_TOOLS, Capability.THINKING),
                ModelCatalog.withoutTraits(ModelCatalog.require("kokoro")), "a speech model calls no tools");
        ModelSet qwen = ModelCatalog.require("qwen3-4b");
        var lookalike = ModelSet.of(qwen.id(), Kind.CHAT, qwen.title(), qwen.engine(), Part.of("gguf", "someone/else", "q.gguf"));
        assertEquals(Set.of(), ModelCatalog.withoutTraits(lookalike), "not the catalogue's set");
        assertEquals(Set.of(), ModelCatalog.declared(lookalike.withCapabilities(Capability.CHAT)), "not the catalogue's set");
    }

    /**
     * Every set declares what it can do, by its kind: a chat or vision set chats, a vision set reads images, an OCR or
     * translation model is a chat model, and every other kind declares its own use, or none for a voice activity
     * detector. A set made from one (without a part) isn't the catalogue's.
     */
    @Test void everySetDeclaresWhatItsKindDoes() {
        for (ModelSet m : ModelCatalog.all()) {
            Set<Capability> c = ModelCatalog.declared(m);
            assertEquals(c, m.capabilities(), m.id());
            switch (m.kind()) {
                case CHAT -> assertTrue(c.contains(Capability.CHAT) && !c.contains(Capability.VISION), m.id() + " " + c);
                case VISION -> assertTrue(c.containsAll(Set.of(Capability.CHAT, Capability.VISION)), m.id() + " " + c);
                case EMBEDDING -> assertEquals(Set.of(Capability.EMBEDDING), c, m.id());
                case RERANK -> assertEquals(Set.of(Capability.RERANK), c, m.id());
                case SPEECH -> assertEquals(Set.of(Capability.SPEECH), c, m.id());
                case TRANSCRIPTION -> assertEquals(m.engine().equals("whisper.cpp")
                        ? Set.of(Capability.TRANSCRIPTION, Capability.WORD_TIMES, Capability.LANGUAGE)
                        : m.id().equals("lfm3-audio-asr") ? Set.of(Capability.TRANSCRIPTION, Capability.LANGUAGE)
                        : Set.of(Capability.TRANSCRIPTION), c, m.id());
                case IMAGE -> assertEquals(ModelCatalog.needsRefImage(m) ? Set.of(Capability.IMAGE_EDIT)
                        : ModelCatalog.takesRefImages(m) ? Set.of(Capability.IMAGE, Capability.IMAGE_EDIT)
                        : Set.of(Capability.IMAGE), c, m.id());
                case SONG -> assertEquals(Set.of(Capability.SONG), c, m.id());
                case VIDEO -> assertEquals(Set.of(Capability.VIDEO), c, m.id());
                case DETECTION -> assertEquals(Set.of(Capability.DETECTION), c, m.id());
                case SEGMENTATION -> assertEquals(Set.of(Capability.SEGMENTATION), c, m.id());
                case VAD -> assertEquals(Set.of(), c, m.id());
            }
            if (c.contains(Capability.OCR)) assertTrue(c.contains(Capability.VISION), m.id());
            if (c.contains(Capability.GENERIC_TOOLS)) assertTrue(c.contains(Capability.TOOLS), m.id());
            // so fornax-llama refuses none tools: only a response schema with them, where the generic format calls them
            if (c.contains(Capability.CHAT)) assertTrue(c.contains(Capability.TOOLS), m.id() + " calls tools");
        }
        assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.GENERIC_TOOLS, Capability.TRANSLATION),
                ModelCatalog.require("hy-mt3-1.8b").capabilities());
        assertTrue(ModelCatalog.require("gemma4-e4b").capabilities().contains(Capability.AUDIO_INPUT));
        ModelSet ltx = ModelCatalog.require("ltx-2.5-distilled");
        assertEquals(Set.of(), ModelCatalog.declared(ltx.without("audio_vae", "+silent", " (no audio)")));
    }

    @Test void licensesThatLimitUseAreSaid() {
        assertTrue(ModelCatalog.require("yue2").license().startsWith("CC BY-NC 4.0"));
        assertTrue(ModelCatalog.require("medgemma-4b").license().startsWith("Health AI Developer Foundations"));
        assertTrue(ModelCatalog.require("ocria-1").license().contains("not open source"));
        assertTrue(ModelCatalog.require("ocria-1").license().contains("LlamaParse"));
        assertNull(ModelCatalog.require("qwen3-4b").license());
        // LFM3-Audio's, on both its sets, so the licence shows before its files download whichever is chosen
        for (String id : List.of("lfm3-audio", "lfm3-audio-asr")) {
            assertEquals(ModelCatalog.LFM3_LICENSE, ModelCatalog.require(id).license(), id);
            assertTrue(ModelCatalog.require(id).license().startsWith("LFM Open License v1.0 (not open source)"), id);
            assertTrue(ModelCatalog.require(id).license().contains("US$10M"), id);
        }
        assertTrue(ModelCatalog.all().stream().filter(ModelSet::gated).allMatch(m -> m.kind() == Kind.VIDEO));
    }

    @Test void transcriptionIsWhisperFirstThenTheLlamaCppSetsWithTheirMmproj() {
        assertEquals(List.of("whisper-large-v3-turbo", "whisper-base.en", "qwen3-asr-0.6b", "qwen3-asr-1.7b", "lfm3-audio-asr"),
                ModelCatalog.of(Kind.TRANSCRIPTION).stream().map(ModelSet::id).toList());
        for (String id : List.of("qwen3-asr-0.6b", "qwen3-asr-1.7b", "lfm3-audio-asr")) {
            assertEquals("llama.cpp", ModelCatalog.require(id).engine());
            assertEquals(List.of("gguf", "mmproj"), roles(id));
        }
        assertEquals(List.of("model"), roles("whisper-base.en"));
        // Fornax Studio's ids find them too, as its other kinds' do: transcription: and the id, but LFM3-Audio's
        // transcription:lfm3-audio, as lfm3-audio is its speech set's id
        for (var s : ModelCatalog.of(Kind.TRANSCRIPTION))
            assertEquals(s, ModelCatalog.require("transcription:" + (s.id().equals("lfm3-audio-asr") ? "lfm3-audio" : s.id())), s.id());
    }

    /**
     * LFM3-Audio is offered twice from the same two files: as a speech set, by TtsModel's name for it, and as a
     * transcription set (text only, no word times). A pull of either fetches both files; fetching its files names the
     * speech set, listed first.
     */
    @Test void lfm3AudioSpeaksAndHearsFromTheSameFiles() {
        ModelSet speech = ModelCatalog.require("lfm3-audio"), asr = ModelCatalog.require("transcription:lfm3-audio");
        assertEquals(Kind.SPEECH, speech.kind());
        assertEquals(Kind.TRANSCRIPTION, asr.kind());
        assertEquals("lfm3-audio-asr", asr.id());
        assertEquals(speech.parts(), asr.parts());
        assertEquals(List.of("gguf", "mmproj"), roles("lfm3-audio"));
        var gguf = speech.part("gguf").orElseThrow().primary();
        assertEquals(List.of("LiquidAI/LFM3-Audio-2B-GGUF", "LFM3-Audio-2B-Q8_0.gguf", "mmproj-LFM3-Audio-2B-F16.gguf"),
                List.of(gguf.repo(), gguf.file(), speech.part("mmproj").orElseThrow().primary().file()));
        assertEquals(Set.of(Capability.SPEECH), speech.capabilities());
        assertEquals(Set.of(Capability.TRANSCRIPTION, Capability.LANGUAGE), asr.capabilities(),
                "no word times (nothing to shift by its lead-in), but its prompt names a language");
        assertFalse(speech.gated() || asr.gated());
        assertEquals(speech, ModelCatalog.pulling(speech.parts().stream().map(ModelSet.Part::primary).toList()).orElseThrow());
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

    /** The set {@code fornax pull} names for missing files: one that downloads them all, at their revision. */
    @Test void theSetThatPullsFilesIsTheSmallestThatDownloadsThemAll() {
        var vl = ModelCatalog.require("qwen3-vl-4b");
        var gguf = vl.part("gguf").orElseThrow().primary();
        var mmproj = vl.part("mmproj").orElseThrow().primary();
        assertEquals(Optional.of(vl), ModelCatalog.pulling(List.of(gguf)));
        assertEquals(Optional.of(vl), ModelCatalog.pulling(List.of(gguf, mmproj)));
        assertEquals(Optional.of(vl), ModelCatalog.pulling(List.of(new Source(gguf.repo(), gguf.file(), gguf.revision()))),
                "the same file at the same commit, without its sha256");
        assertEquals(Optional.empty(), ModelCatalog.pulling(List.of(new Source(gguf.repo(), gguf.file()))), "at main, not the pin");
        assertEquals(Optional.empty(), ModelCatalog.pulling(List.of(new Source("org/Model-GGUF", "a.gguf"))));
        assertEquals(Optional.empty(), ModelCatalog.pulling(List.of(gguf, new Source("org/Model-GGUF", "a.gguf"))),
                "no set downloads both");
        assertEquals(Optional.empty(), ModelCatalog.pulling(List.of()));

        // shared parts: the ACE-Step encoder is in four sets, the FLUX.2 VAE in two; the fewest parts, then the first
        assertEquals("ace-step-turbo", ModelCatalog.pulling(List.of(ModelCatalog.require("ace-step").part("text_encoder")
                .orElseThrow().primary())).orElseThrow().id());
        assertEquals("ace-step", ModelCatalog.pulling(List.of(ModelCatalog.require("ace-step").part("lm")
                .orElseThrow().primary())).orElseThrow().id());
        assertEquals("flux2-klein", ModelCatalog.pulling(List.of(ModelCatalog.require("ernie-image-turbo").part("vae")
                .orElseThrow().primary())).orElseThrow().id());
        // Qwen-Image's text encoder from the HunyuanVideo repo is accepted, but a pull downloads the Qwen-Image repo's
        Source hunyuanCopy = ModelCatalog.require("qwen-image").part("llm").orElseThrow().sources().get(1);
        assertEquals(Optional.empty(), ModelCatalog.pulling(List.of(hunyuanCopy)));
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
            assertEquals(Set.of("qwen-image-edit", "flux2-klein", "flux3-klein").contains(m.id()), ModelCatalog.takesRefImages(m), m.id());
            assertEquals(switch (m.id()) { case "qwen-image-edit" -> 3; case "flux2-klein" -> 4; case "flux3-klein" -> 10; default -> 0; },
                    ModelCatalog.maxRefImages(m), m.id());
        }
    }

    /**
     * FLUX 3 Image Klein (#758): distilled to 16 steps without guidance, as its model card says; its text encoder the
     * qwen3-vl-4b chat set's file, so one download serves both; Black Forest Labs' licence, from a repo that isn't gated.
     */
    @Test void flux3KleinTakes16StepsWithoutGuidanceAndSharesQwen3VlsFile() {
        ModelSet klein = ModelCatalog.require("flux3-klein");
        assertEquals(16, ModelCatalog.imageSteps(klein));
        assertEquals(1.0, ModelCatalog.imageCfg(klein));
        assertEquals(java.util.EnumSet.of(Capability.IMAGE, Capability.IMAGE_EDIT), klein.capabilities());
        assertEquals(ModelCatalog.FLUX_KOMMUNITY_LICENSE, klein.license());
        assertFalse(klein.gated());
        var llm = klein.parts().stream().filter(p -> p.role().equals("llm")).findFirst().orElseThrow().primary();
        var vl = ModelCatalog.require("qwen3-vl-4b").parts().stream().filter(p -> p.role().equals("gguf")).findFirst().orElseThrow().primary();
        assertEquals(vl, llm);
        assertEquals(ModelCatalog.require("flux2-klein").parts().stream().filter(p -> p.role().equals("vae")).findFirst().orElseThrow(),
                klein.parts().stream().filter(p -> p.role().equals("vae")).findFirst().orElseThrow());
    }

    /**
     * FLUX 3 Image Klein's prompt upsampler (#773), its optional {@code pup} group: Black Forest Labs' model quantised to
     * GGUF in unsloth's repo (Q8_0 unless the catalogue picks Q4_K_M), its F16 mmproj, and the system prompts from Black
     * Forest Labs' repo, each at a commit; the weights with their sha256. The set itself is the three files it was: the
     * group isn't among its parts, so nothing that loads or sizes the set sees it. Only flux3-klein has one.
     */
    @Test void flux3KleinsUpsamplerIsAnOptionalPinnedGroup() {
        ModelSet klein = ModelCatalog.require("flux3-klein");
        assertEquals(List.of("diffusion_model", "vae", "llm"), klein.parts().stream().map(Part::role).toList());
        var pup = klein.optionalGroup(ModelCatalog.UPSAMPLER).orElseThrow();
        assertEquals("pup", pup.name());
        assertEquals(Kind.VISION, pup.kind());
        assertEquals("llama.cpp", pup.engine());
        assertTrue(pup.license().startsWith("Apache-2.0"), pup.license());
        assertEquals(List.of(ModelCatalog.UPSAMPLER_MODEL, ModelCatalog.UPSAMPLER_MMPROJ, ModelCatalog.UPSAMPLER_PROMPTS),
                pup.parts().stream().map(Part::role).toList());
        Source gguf = pup.parts().get(0).primary(), mmproj = pup.parts().get(1).primary(), prompts = pup.parts().get(2).primary();
        assertEquals(new Source("unsloth/flux-3-image-klein-pup-GGUF", "flux-3-image-klein-pup-Q8_0.gguf",
                "3dc3ad42e7ad7491e4b18ee350caba0afb9bdd9d", "3dc80d0b5405a0f95b216a1de13487a3929a3abdf3ed7048c82e3b31d937225a"), gguf);
        assertEquals(new Source("unsloth/flux-3-image-klein-pup-GGUF", "mmproj-F16.gguf",
                "3dc3ad42e7ad7491e4b18ee350caba0afb9bdd9d", "c7693f84d0896a38af84b5483b3bf68dda09ec21a20a8cca238c6b744e5b85b3"), mmproj);
        // a small file kept in git: the Hub names it by its git sha1, so it is pinned by its commit alone
        assertEquals(new Source("black-forest-labs/flux-3-image-klein-pup", "system_prompts.json",
                "a57899549f8f6f64c6c4d88db30827d496ff76d0"), prompts);
        assertTrue(gguf.pinned() && mmproj.pinned());
        assertTrue(CacheLayout.isCommit(prompts.revision()));

        assertEquals(List.of(klein), ModelCatalog.withGroup(ModelCatalog.UPSAMPLER));
        assertEquals("fornax pull flux3-klein --with pup", ModelCatalog.pullCommand(klein.id(), List.of(ModelCatalog.UPSAMPLER)));
        assertEquals(List.of(klein), ModelCatalog.all().stream().filter(m -> !m.optional().isEmpty()).toList());
        assertEquals(Optional.of(klein), ModelCatalog.withOptionalFile(gguf.repo(), gguf.file()));
        assertEquals(Optional.empty(), ModelCatalog.withOptionalFile(klein.parts().get(0).primary().repo(),
                klein.parts().get(0).primary().file()), "a part of the set is the set's own, not an optional group's");
        assertEquals(Optional.of(gguf), ModelCatalog.source(gguf.repo(), gguf.file()), "its pin is the catalogue's");
        assertEquals(Optional.empty(), ModelKinds.set(gguf.repo(), gguf.file()), "not a file of the image model");
    }

    /** No optional group's file is any set's own part, or another group's: a group is pulled and removed apart. */
    @Test void optionalFilesAreNoSetsOwn() {
        Set<String> own = new HashSet<>();
        for (ModelSet m : ModelCatalog.all()) for (Part p : m.parts()) for (Source s : p.sources()) own.add(s.repo() + " " + s.file());
        Set<String> optional = new HashSet<>();
        for (ModelSet m : ModelCatalog.all())
            for (var g : m.optional()) for (Part p : g.parts()) for (Source s : p.sources()) {
                assertFalse(own.contains(s.repo() + " " + s.file()), s.file());
                assertTrue(optional.add(s.repo() + " " + s.file()), s.file());
            }
    }

    /**
     * The kinds the server has no endpoint for: these run from Java, so the server neither lists nor loads them. Songs
     * have one, Fornax4j's own {@code /v1/audio/songs}, video its jobs, {@code /v1/videos} (#554), and detection
     * {@code /v1/detections} (#751).
     */
    @Test void segmentationAndVadHaveNoServerEndpoint() {
        assertEquals(Set.of(Kind.SEGMENTATION, Kind.VAD),
                Set.copyOf(java.util.Arrays.stream(Kind.values()).filter(k -> !ModelCatalog.hasServerEndpoint(k)).toList()));
    }

    /**
     * The embedding sets (#671): each one GGUF, pinned to the commit and sha256 the embedding models known by name had
     * (bge-m3's) or the commit Qwen's repo was checked at, so Studio's Get models and fornax pull fetch the file a load by
     * name finds; served at /v1/embeddings.
     */
    @Test void theEmbeddingSetsArePinnedLlamaCppFiles() {
        assertEquals(List.of("all-minilm-l6-v2", "bge-small-en-v1.5", "nomic-embed-text-v1.5", "qwen3-embedding-0.6b", "bge-m3"),
                ModelCatalog.of(Kind.EMBEDDING).stream().map(ModelSet::id).toList());
        assertEquals(new Source("Qwen/Qwen3-Embedding-0.6B-GGUF", "Qwen3-Embedding-0.6B-Q8_0.gguf",
                        "370f27d7550e0def9b39c1f16d3fbaa13aa67728", "06507c7b42688469c4e7298b0a1e16deff06caf291cf0a5b278c308249c3e439"),
                ModelCatalog.require("qwen3-embedding-0.6b").part("gguf").orElseThrow().primary());
        assertEquals(new Source("ggml-org/bge-m3-Q8_0-GGUF", "bge-m3-q8_0.gguf",
                        "9eba04c5d75ba5a1595e45de734d36bef4e5cb98", "aa473d51f451a22f0fcf39ba3330c14bed38a385712b1113440f69df4047a173"),
                ModelCatalog.require("bge-m3").part("gguf").orElseThrow().primary());
        // nomic-embed-text (#745), at the commit and sha256 checked against sentence-transformers
        assertEquals(new Source("nomic-ai/nomic-embed-text-v1.5-GGUF", "nomic-embed-text-v1.5.Q8_0.gguf",
                        "0188c9bf409793f810680a5a431e7b899c46104c", "3e24342164b3d94991ba9692fdc0dd08e3fd7362e0aacc396a9a5c54a544c3b7"),
                ModelCatalog.require("nomic-embed-text-v1.5").part("gguf").orElseThrow().primary());
        // the two smaller English ones, listed first (#745), at the commit and sha256 checked against sentence-transformers
        assertEquals(new Source("leliuga/all-MiniLM-L6-v2-GGUF", "all-MiniLM-L6-v2.Q8_0.gguf",
                        "ddf2e25d5b8530422e7b14aa39f33a657ff9aec0", "e5ec722e8c82dc4ffaf965175ca472f5da3f97b695590b5b0780bdbfa29bcaf3"),
                ModelCatalog.require("all-minilm-l6-v2").part("gguf").orElseThrow().primary());
        assertEquals(new Source("ggml-org/bge-small-en-v1.5-Q8_0-GGUF", "bge-small-en-v1.5-q8_0.gguf",
                        "f2068edd9b54f2a369549ccc71f70ed273a2a801", "f046db1dc724cf4f6f0a0c5917e922823b73eb1d27b8f9a9c2797f7866974804"),
                ModelCatalog.require("bge-small-en-v1.5").part("gguf").orElseThrow().primary());
        for (ModelSet m : ModelCatalog.of(Kind.EMBEDDING)) {
            assertEquals("llama.cpp", m.engine(), m.id());
            assertEquals("fornax-llama", m.module(), m.id());
            assertEquals(1, m.parts().size(), m.id());
            assertTrue(m.parts().getFirst().primary().pinned(), m.id());
            assertNull(m.license(), m.id() + ": Apache-2.0 and MIT limit nothing");
            assertEquals(Set.of(Capability.EMBEDDING), ModelCatalog.declared(m), m.id());
        }
        assertEquals("Qwen3 Embedding 0.6B", ModelCatalog.require("qwen3-embedding-0.6b").title());
        assertEquals("BGE-M3", ModelCatalog.require("BGE-M3").title(), "by its id in any case");
        assertTrue(ModelCatalog.hasServerEndpoint(Kind.EMBEDDING), "/v1/embeddings");
    }

    /**
     * The reranker set (#745), as the embedding sets are: one GGUF pinned to a commit and its sha256, which the rerankers
     * known by name read, so fornax pull and Studio's Get models fetch the file a load by name finds; served at
     * /v1/rerank.
     */
    @Test void theRerankerSetIsAPinnedLlamaCppFile() {
        assertEquals(List.of("qwen3-reranker-0.6b"), ModelCatalog.of(Kind.RERANK).stream().map(ModelSet::id).toList());
        ModelSet m = ModelCatalog.require("Qwen3-Reranker-0.6B");
        assertEquals(new Source("ggml-org/Qwen3-Reranker-0.6B-Q8_0-GGUF", "qwen3-reranker-0.6b-q8_0.gguf",
                        "a02f48bb4f057028298c21fa033da2b30d7742d5", "22c9979ce4fbcdc5acdc310c6641c32797eff1aa980b8f7a2db8a8ea23429a48"),
                m.part("gguf").orElseThrow().primary());
        assertEquals(1, m.parts().size());
        assertEquals("llama.cpp", m.engine());
        assertEquals("fornax-llama", m.module());
        assertEquals("Qwen3 Reranker 0.6B", m.title());
        assertNull(m.license(), "Apache-2.0 limits nothing");
        assertEquals(Set.of(Capability.RERANK), ModelCatalog.declared(m));
        assertEquals("a reranker", Kind.RERANK.aNoun());
        assertTrue(ModelCatalog.hasServerEndpoint(Kind.RERANK), "/v1/rerank");
    }

    /**
     * Every image set records its own text encoder's shape (#758), and each is its file's, read from the header where
     * the cache has the file: nothing is downloaded, so a machine without them checks only that each is recorded, with
     * an architecture (so that a match is never width and depth alone).
     */
    @Test void everyImageSetRecordsItsTextEncodersShapeAsItsFileHasIt() {
        for (ModelSet m : ModelCatalog.of(Kind.IMAGE)) {
            var shape = ModelCatalog.textEncoderShape(m);
            assertTrue(shape.isPresent() && shape.get().architecture() != null, m.id());
            for (Source s : m.part("llm").orElseThrow().sources()) {
                var file = org.fornax4j.HfCache.find(s);
                if (file.isEmpty()) continue;
                var read = TextEncoders.shape(file.get()).orElseThrow();
                assertEquals(shape.get().width(), read.width(), m.id() + ": " + file.get());
                assertEquals(shape.get().layers(), read.layers(), m.id() + ": " + file.get());
                // a safetensors file names no architecture: the recorded one is its model's GGUF name
                if (read.architecture() != null) assertEquals(shape.get().architecture(), read.architecture(), m.id());
            }
        }
        assertEquals(Optional.empty(), ModelCatalog.textEncoderShape(ModelCatalog.require("qwen3-4b")));
    }
}
