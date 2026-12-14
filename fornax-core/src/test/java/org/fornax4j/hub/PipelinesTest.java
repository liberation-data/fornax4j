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
            Pipelines.IMAGE_VAE, Pipelines.AUDIO_VAE, Pipelines.UPSCALER, Pipelines.PROJECTOR, Pipelines.MODEL);

    /** A new set, or a new role in one, fails here until the table draws it. */
    @Test void everyCatalogueSetsEveryRoleIsInTheTable() {
        for (ModelSet m : ModelCatalog.all()) {
            assertEquals(List.of(), Pipelines.uncovered(m), m.id() + " has roles the pipelines table doesn't draw");
            var p = Pipelines.of(m).orElseThrow(() -> new AssertionError(m.id() + " has no pipeline"));
            assertEquals(m.parts().stream().map(Part::role).toList(), List.copyOf(p.roles().keySet()), m.id());
            check(m.id(), p);
            for (var g : m.optional()) assertTrue(Pipelines.uncovered(m.including(List.of(g.name()))).isEmpty(), m.id() + "+" + g.name());
        }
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
        assertTrue(unknown.edges().contains(new Pipelines.Edge("model-00002-of-00002.gguf", "model", "weights")));
    }

    /** Each role's category is one of the eight, its about a line, and each edge's ends nodes of the pipeline. */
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
        assertFalse(p.outputs().isEmpty(), what + " has no output");
    }
}
