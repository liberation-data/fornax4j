package org.fornax4j.hub;

import org.fornax4j.hub.ModelSet.FineTune;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The pipelines table (#899): every catalogue set's every role has an entry, and the pipelines read as drawn. */
class PipelinesTest {
    static final Set<String> CATEGORIES = Set.of(Pipelines.DIFFUSION, Pipelines.TEXT_ENCODER, Pipelines.VIDEO_VAE,
            Pipelines.IMAGE_VAE, Pipelines.AUDIO_VAE, Pipelines.UPSCALER, Pipelines.PROJECTOR, Pipelines.MODEL,
            Pipelines.DATA, Pipelines.CONFIG);

    /** A new set, or a new role in one, fails here until the table draws it. */
    @Test void everyCatalogueSetsEveryRoleIsInTheTable() {
        for (ModelSet m : ModelCatalog.all()) {
            assertEquals(List.of(), Pipelines.uncovered(m), m.id() + " has roles the pipelines table doesn't draw");
            var p = Pipelines.of(m).orElseThrow(() -> new AssertionError(m.id() + " has no pipeline"));
            assertEquals(m.parts().stream().map(Part::role).toList(), List.copyOf(p.roles().keySet()), m.id());
            check(m.id(), p);
            for (var g : m.optional()) {
                ModelSet with = m.including(List.of(g.name()));
                assertTrue(Pipelines.uncovered(with).isEmpty(), m.id() + "+" + g.name());
                check(with.id(), Pipelines.of(with).orElseThrow());
            }
        }
    }

    /**
     * Tokenizers, configs and weights kept beside their part's are supporting files: each names the part it belongs to,
     * and joins no edge.
     */
    @Test void supportingFilesNameThePartTheyBelongTo() {
        var sam = Pipelines.of(ModelCatalog.require("sam2.1-tiny")).orElseThrow();
        assertEquals(new Pipelines.Role(Pipelines.DATA, "Image encoder's weights", "The image encoder's weights, kept in a file beside it",
                "encoder"), sam.role("encoder data").orElseThrow());
        assertEquals("decoder", sam.role("decoder data").orElseThrow().of());
        assertNull(sam.role("encoder").orElseThrow().of());
        var dino = Pipelines.of(ModelCatalog.require("grounding-dino-tiny")).orElseThrow();
        assertEquals(Pipelines.CONFIG, dino.role("tokenizer").orElseThrow().category());
        assertEquals("model", dino.role("tokenizer").orElseThrow().of());
        assertTrue(dino.edges().contains(new Pipelines.Edge("prompt", "model", "text")));
        assertEquals(List.of("boxes"), dino.outputs().stream().map(Pipelines.Node::id).toList());
        var florence = Pipelines.of(ModelCatalog.require("florence-2-base")).orElseThrow();
        assertEquals("embed", florence.role("tokenizer").orElseThrow().of());
        assertEquals("vision", florence.role("preprocessor").orElseThrow().of());
        assertEquals("decoder", florence.role("generation").orElseThrow().of());
        assertEquals(Pipelines.CONFIG, florence.role("generation").orElseThrow().category());
        assertTrue(florence.edges().contains(new Pipelines.Edge("prompt", "embed", "text")));
        ModelSet flux3 = ModelCatalog.all().stream().filter(m -> m.optional().stream().anyMatch(g -> g.name().equals("pup")))
                .findFirst().orElseThrow();
        var pup = Pipelines.of(flux3.including(List.of("pup"))).orElseThrow();
        assertEquals(new Pipelines.Role(Pipelines.CONFIG, "Upsampler's instructions",
                "The instructions the prompt upsampler was trained with", "pup"), pup.role("pup-prompts").orElseThrow());
    }

    /** Qwen4 35B-A3B's GGUF is split in three: its later files are the language model's data, drawn as no flow of their own. */
    @Test void aSplitGgufsLaterFilesAreDataOfTheModel() {
        var p = Pipelines.of(ModelCatalog.require("qwen4-35b")).orElseThrow();
        String second = "Qwen4-35B-A3B-Q4_K_M-00002-of-00003.gguf", third = "Qwen4-35B-A3B-Q4_K_M-00003-of-00003.gguf";
        assertEquals(List.of("gguf", second, third, "mmproj"), List.copyOf(p.roles().keySet()));
        for (String f : List.of(second, third)) {
            assertEquals(Pipelines.DATA, p.roles().get(f).category(), f);
            assertEquals("gguf", p.roles().get(f).of(), f);
        }
        assertTrue(Pipelines.laterSplitPart(second));
        assertFalse(Pipelines.laterSplitPart("Qwen4-35B-A3B-Q4_K_M-00001-of-00003.gguf"));   // the first is the model
        assertFalse(Pipelines.laterSplitPart("gguf"));
    }

    @Test void aRoleTheTableHasntIsUncovered() {
        ModelSet odd = ModelSet.of("odd", Kind.IMAGE, "Odd", "stable-diffusion.cpp",
                Part.of("diffusion_model", "a/b", "d.safetensors"), Part.of("clip_l", "a/b", "c.safetensors"));
        assertEquals(List.of("clip_l"), Pipelines.uncovered(odd));
        assertTrue(Pipelines.of(odd).isEmpty());
        ModelSet unknownEngine = ModelSet.of("x", Kind.CHAT, "X", "some.cpp", Part.of("gguf", "a/b", "x.gguf"));
        assertEquals(List.of("gguf"), Pipelines.uncovered(unknownEngine));
    }

    @Test void ltxDrawsPromptToFramesAndSoundtrack() {
        var p = Pipelines.of(ModelCatalog.require("ltx-2.5-distilled")).orElseThrow();
        assertEquals(List.of("prompt"), p.inputs().stream().map(Pipelines.Node::id).toList());
        assertEquals(List.of("frames", "soundtrack"), p.outputs().stream().map(Pipelines.Node::id).toList());
        assertEquals(Pipelines.TEXT_ENCODER, p.role("llm").orElseThrow().category());
        assertEquals("Turns your prompt into what the diffusion model reads", p.role("llm").orElseThrow().about());
        assertEquals(Pipelines.VIDEO_VAE, p.role("vae").orElseThrow().category());
        assertEquals(Pipelines.AUDIO_VAE, p.role("audio_vae").orElseThrow().category());
        assertTrue(p.edges().contains(new Pipelines.Edge("prompt", "llm", "text")));
        assertTrue(p.edges().contains(new Pipelines.Edge("upscaler", "vae", "larger latents")));
        // the edge that stands in for an upscaler is drawn only without one
        assertFalse(p.edges().stream().anyMatch(e -> e.from().equals("diffusion_model") && e.to().equals("vae")));
        var noUpscaler = Pipelines.of(ModelCatalog.require("ltx-2.5-distilled").without("upscaler", "-x", "")).orElseThrow();
        assertTrue(noUpscaler.edges().contains(new Pipelines.Edge("diffusion_model", "vae", "video latents")));
        // without its audio VAE: no soundtrack
        var silent = Pipelines.of(ModelCatalog.require("ltx-2.5-distilled").without("audio_vae", "-silent", "")).orElseThrow();
        assertEquals(List.of("frames"), silent.outputs().stream().map(Pipelines.Node::id).toList());
    }

    @Test void partsAndInputsASetLacksArentDrawn() {
        var turbo = Pipelines.of(ModelCatalog.require("ace-step-turbo")).orElseThrow();
        assertFalse(turbo.roles().containsKey("lm"));
        assertTrue(turbo.edges().stream().noneMatch(e -> e.from().equals("lm") || e.to().equals("lm")));
        assertEquals(Pipelines.AUDIO_VAE, turbo.role("vae").orElseThrow().category());
        // a reference image only for the image sets that take one
        assertTrue(Pipelines.of(ModelCatalog.require("flux2-klein")).orElseThrow().inputs().stream().anyMatch(n -> n.id().equals("image")));
        assertTrue(Pipelines.of(ModelCatalog.require("z-image-turbo")).orElseThrow().inputs().stream().noneMatch(n -> n.id().equals("image")));
        assertEquals(Pipelines.IMAGE_VAE, Pipelines.of(ModelCatalog.require("z-image-turbo")).orElseThrow().role("vae").orElseThrow().category());
        assertEquals(Pipelines.PROJECTOR, Pipelines.of(ModelCatalog.require("qwen3-vl-4b")).orElseThrow().role("mmproj").orElseThrow().category());
    }

    @Test void aFineTuneIsDrawnAsItsBase() {
        ModelSet base = ModelCatalog.require("ltx-2.5-distilled");
        ModelSet tune = FineTunes.assemble(base, new FineTune(base.id(), "acme/Tune", null, "a".repeat(40), "q8_0", List.of()),
                java.util.Map.of("diffusion_model", new ModelSet.Source("acme/Tune", "split/diffusion_models/t-Q8_0.gguf", "a".repeat(40))));
        assertEquals(Pipelines.of(base), Pipelines.of(tune));
    }

    @Test void aSingleFileIsInputModelOutputByItsKind() {
        var chat = Pipelines.single(Kind.CHAT, "gguf", List.of());
        assertEquals(List.of(new Pipelines.Edge("prompt", "gguf", null), new Pipelines.Edge("gguf", "text", null)), chat.edges());
        check("chat", chat);
        for (Kind k : Kind.values()) check(k.name(), Pipelines.single(k, "model", List.of()));
        var unknown = Pipelines.single(null, "model", List.of("model-00002-of-00002.gguf"));
        check("unknown", unknown);
        // a split GGUF's later file is the first's data, joining no edge
        assertEquals(new Pipelines.Role(Pipelines.DATA, "More of the model", "More of the model's weights, split across files", "model"),
                unknown.role("model-00002-of-00002.gguf").orElseThrow());
        assertTrue(unknown.edges().stream().noneMatch(e -> e.from().startsWith("model-0")));
    }

    /**
     * Each role's category is one of the ten, its about a line, and each edge's ends nodes of the pipeline; a supporting
     * file (data, config) belongs to a part of the pipeline that isn't one, and joins no edge, and no other part
     * belongs to one.
     */
    private static void check(String what, Pipelines.Pipeline p) {
        Set<String> nodes = new HashSet<>(p.roles().keySet());
        p.inputs().forEach(n -> nodes.add(n.id()));
        p.outputs().forEach(n -> nodes.add(n.id()));
        assertEquals(nodes.size(), p.roles().size() + p.inputs().size() + p.outputs().size(), what + ": an id used twice");
        for (var r : p.roles().values()) {
            assertTrue(CATEGORIES.contains(r.category()), what + ": " + r);
            assertTrue(r.about().length() <= 60 && !r.about().isBlank(), what + ": " + r.about());
        }
        for (var e : p.edges()) assertTrue(nodes.contains(e.from()) && nodes.contains(e.to()), what + ": " + e);
        p.roles().forEach((id, r) -> {
            assertEquals(r.supporting(), r.of() != null, what + ": " + id + " is " + r.category() + " of " + r.of());
            if (r.of() == null) return;
            assertTrue(p.roles().containsKey(r.of()) && !p.roles().get(r.of()).supporting(), what + ": " + id + " of " + r.of());
            assertTrue(p.edges().stream().noneMatch(e -> e.from().equals(id) || e.to().equals(id)), what + ": an edge reaches " + id);
        });
        assertFalse(p.outputs().isEmpty(), what + " has no output");
    }
}
