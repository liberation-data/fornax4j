package org.fornax4j.hub;

import org.fornax4j.Json;
import org.fornax4j.api.Capability;
import org.fornax4j.hub.ModelSet.FineTune;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.fornax4j.hub.WeightFiles.gguf;
import static org.fornax4j.hub.WeightFiles.safetensors;
import static org.fornax4j.hub.WeightFiles.shape;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Fine-tunes of a catalogue set run as sets of their own (#890), against a fake Hub on localhost: the reference, the
 * matching of a repo's files to the base's parts (ComfyUI's {@code split/} folders, or headers in a flat repo), the
 * variants, the header check that refuses a misfit before anything is downloaded, and the pinned manifest a pull keeps
 * and reads back offline. No network, no GPU, no real weights: the files are a few bytes past their headers.
 */
class FineTunesTest {
    static final String BASE_REPO = "base/Video", TUNE = "acme/Tune", BAD = "acme/Bad", FLAT = "acme/Flat";

    @TempDir Path dir;
    FakeHub fake;
    /** The base set: five parts, as LTX-2.5 has, from one repo at main. */
    ModelSet base;
    FakeHub.File q4, q8, fp8, badQ8;

    static final byte[] DIFFUSION = safetensors(
            "model.diffusion_model.blocks.0.w.weight", "BF16", shape(8, 4),
            "model.diffusion_model.blocks.0.w.bias", "BF16", shape(8));
    static final byte[] ENCODER = safetensors(
            "model.embed_tokens.weight", "BF16", shape(32, 16),
            "model.layers.0.mlp.weight", "BF16", shape(16, 16),
            "model.layers.1.mlp.weight", "BF16", shape(16, 16));
    static final byte[] VIDEO_VAE = safetensors("decoder.conv.weight", "BF16", shape(4, 4, 3, 3, 3), "decoder.conv.bias", "BF16", shape(4));
    static final byte[] AUDIO_VAE = safetensors("audio.conv.weight", "BF16", shape(2, 2, 3));
    static final byte[] UPSCALER = safetensors("up.weight", "BF16", shape(4, 4));

    @BeforeEach
    void start() throws Exception {
        fake = new FakeHub();
        fake.add(BASE_REPO, "diffusion_models/video-bf16.safetensors", DIFFUSION, true);
        fake.add(BASE_REPO, "text_encoders/encoder-bf16.safetensors", ENCODER, true);
        fake.add(BASE_REPO, "vae/video-vae.safetensors", VIDEO_VAE, true);
        fake.add(BASE_REPO, "vae/audio-vae.safetensors", AUDIO_VAE, true);
        fake.add(BASE_REPO, "latent_upscale_models/upscaler.safetensors", UPSCALER, true);
        base = ModelSet.of("tiny-distilled", Kind.VIDEO, "Tiny Video 1B (recommended)", "stable-diffusion.cpp",
                Part.of("diffusion_model", BASE_REPO, "diffusion_models/video-bf16.safetensors"),
                Part.of("llm", BASE_REPO, "text_encoders/encoder-bf16.safetensors"),
                Part.of("vae", BASE_REPO, "vae/video-vae.safetensors"),
                Part.of("audio_vae", BASE_REPO, "vae/audio-vae.safetensors"),
                Part.of("upscaler", BASE_REPO, "latent_upscale_models/upscaler.safetensors"))
                .withCapabilities(Capability.VIDEO);

        // a community fine-tune in ComfyUI's split/ layout: its diffusion model in three precisions (ComfyUI-GGUF's
        // names, without the prefix; and fp8 with ComfyUI's scales), its text encoder and both VAEs in one folder; no upscaler
        byte[] tuned = gguf(Map.of("general.architecture", "ltxv"), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
        q4 = fake.add(TUNE, "split/diffusion_models/tune-Q4_K_M.gguf", tuned, true);
        q8 = fake.add(TUNE, "split/diffusion_models/tune-Q8_0.gguf", java.util.Arrays.copyOf(tuned, tuned.length + 1), true);
        fp8 = fake.add(TUNE, "split/diffusion_models/tune-fp8_e4m3fn.safetensors", safetensors(
                "model.diffusion_model.blocks.0.w.weight", "F8_E4M3", shape(8, 4),
                "model.diffusion_model.blocks.0.w.weight_scale", "F32", shape(1),
                "model.diffusion_model.blocks.0.w.comfy_quant", "U8", shape(24),
                "model.diffusion_model.blocks.0.w.bias", "BF16", shape(8)), true);
        fake.add(TUNE, "split/text_encoders/tune-encoder-fp8.safetensors", safetensors(
                "model.embed_tokens.weight", "F8_E4M3", shape(32, 16),
                "model.layers.0.mlp.weight", "F8_E4M3", shape(16, 16),
                "model.layers.1.mlp.weight", "F8_E4M3", shape(16, 16)), true);
        // the audio VAE first by name: which is which is told by the headers
        fake.add(TUNE, "split/vae/a-tune-vae.safetensors", AUDIO_VAE, true);
        fake.add(TUNE, "split/vae/b-tune-vae.safetensors", VIDEO_VAE, true);
        fake.add(TUNE, "README.md", "# Tune\n".getBytes(), false);

        // one whose diffusion model is of another width
        badQ8 = fake.add(BAD, "split_files/diffusion_models/bad-Q8_0.gguf",
                gguf(Map.of(), "blocks.0.w.weight", shape(8, 5), "blocks.0.w.bias", shape(8)), true);
        fake.add(BAD, "split_files/vae/bad-vae.safetensors", VIDEO_VAE, true);

        // a flat repo: no ComfyUI folders, so each file's header says what it is; a LoRA beside them is no part
        fake.add(FLAT, "flat-Q8_0.gguf", tuned, true);
        fake.add(FLAT, "flat-video-vae.safetensors", VIDEO_VAE, true);
        fake.add(FLAT, "flat-style-lora.safetensors", safetensors("lora_unet_blocks_0.lora_down.weight", "BF16", shape(2, 4)), true);
    }

    @AfterEach
    void stop() { fake.close(); }

    FornaxHub hub(boolean offline) {
        return FornaxHub.builder().cacheRoot(dir.resolve("hub")).home(dir.resolve("home")).endpoint(fake.endpoint())
                .token((String) null).modelFolders(ModelFolders.none()).reserveBytes(0).retryDelay(Duration.ofMillis(10))
                .catalogue(List.of(base)).offline(offline).build();
    }

    // ---- the reference ----

    @Test void aReferenceNamesTheBaseTheRepoTheRevisionAndTheVariant() {
        var r = FineTuneRef.parse("ltx-2.5-distilled+acme/Tune@v2:Q8_0");
        assertEquals(new FineTuneRef("ltx-2.5-distilled", "acme/Tune", "v2", "q8_0"), r);
        assertEquals("ltx-2.5-distilled+acme/Tune@v2:q8_0", r.toString());
        assertEquals(new FineTuneRef("ltx-2.5-distilled", "acme/Tune", null, null), FineTuneRef.parse("ltx-2.5-distilled+acme/Tune"));
        // a Studio alias is a base too, and the id is written once it is known
        var alias = FineTuneRef.parse("video:ltx-2.5-distilled+acme/Tune:fp8");
        assertEquals("video:ltx-2.5-distilled", alias.base());
        assertEquals("ltx-2.5-distilled+acme/Tune:fp8", alias.withBase("ltx-2.5-distilled").toString());
        // an optional group's set, an org/name reference and a repo of .. are no fine-tunes
        assertFalse(FineTuneRef.looksLike("flux3-klein+pup"));
        assertFalse(FineTuneRef.looksLike("acme/Tune:q8_0"));
        assertFalse(FineTuneRef.looksLike("ltx-2.5-distilled+acme/.."));
        assertThrows(IllegalArgumentException.class, () -> FineTuneRef.parse("ltx-2.5-distilled"));
    }

    @Test void aVariantIsAWordOfTheFileName() {
        assertTrue(Variants.has("split/diffusion_models/Tune-Q8_0.gguf", "q8_0"));
        assertTrue(Variants.has("x/tune_fp8_e4m3fn.safetensors", "fp8"));
        assertTrue(Variants.has("x/tune-int8.safetensors", "INT8"));
        assertFalse(Variants.has("x/tune-bf16.safetensors", "f16"));
        assertFalse(Variants.has("x/tune-uint8.safetensors", "int8"));
        assertEquals("q4_k_m", Variants.of("a/tune-Q4_K_M.gguf").orElseThrow());
        assertEquals("fp8_e4m3fn", Variants.of("a/tune_fp8_e4m3fn.safetensors").orElseThrow());
        assertTrue(Variants.of("a/tune-vae.safetensors").isEmpty());
        // names as repos write them: an underscore before a quant, mixed case, a word after a precision
        assertEquals("q4_k_m", Variants.of("split/diffusion_models/LTX-2.5_Distilled_Q4_K_M.gguf").orElseThrow());
        assertEquals("fp8_e4m3fn", Variants.of("ltx-2.5-22b-distilled-fp8_e4m3fn.safetensors").orElseThrow());
        assertEquals("int8", Variants.of("Tune-INT8-convrot.safetensors").orElseThrow());
        assertEquals("bf16", Variants.of("Tune_BF16.safetensors").orElseThrow());
        assertTrue(Variants.has("Tune-INT8-convrot.safetensors", "int8-convrot"));
        assertTrue(Variants.has("Tune-INT8-convrot.safetensors", "int8"));
        assertFalse(Variants.has("Tune_BF16.safetensors", "fp16"));
        assertTrue(Variants.of("qwen-image-2512.safetensors").isEmpty());
    }

    // ---- matching ----

    @Test void aSplitLayoutsPartsMatchTheirRolesAndTheVariantPicksOne() throws Exception {
        FornaxHub hub = hub(false);
        ModelSet set = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:Q8_0"), List.of());
        String commit = FakeHub.commit(TUNE);
        assertEquals("tiny-distilled+acme/Tune:q8_0", set.id());
        assertEquals("Tiny Video 1B distilled, acme/Tune Q8_0 (fine-tune)", set.title());
        assertEquals(new Source(TUNE, "split/diffusion_models/tune-Q8_0.gguf", commit, q8.etag()), set.part("diffusion_model").orElseThrow().primary());
        assertEquals("split/text_encoders/tune-encoder-fp8.safetensors", set.part("llm").orElseThrow().primary().file());
        // two VAEs in one folder, told apart by their headers, not their names
        assertEquals("split/vae/b-tune-vae.safetensors", set.part("vae").orElseThrow().primary().file());
        assertEquals("split/vae/a-tune-vae.safetensors", set.part("audio_vae").orElseThrow().primary().file());
        // what the repo lacks is the base's
        assertEquals(base.part("upscaler").orElseThrow(), set.part("upscaler").orElseThrow());
        // the base's kind, engine, capabilities; its license note
        assertEquals(Kind.VIDEO, set.kind());
        assertEquals(Set.of(Capability.VIDEO), set.capabilities());
        assertTrue(set.license().contains("acme/Tune's model card"), set.license());
        assertEquals(new FineTune("tiny-distilled", TUNE, null, commit, "q8_0", List.of()), set.fineTune());
        assertNothingDownloaded();

        // the fp8 one, with ComfyUI's scales and config, is the same model
        assertEquals(fp8.path(), hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:fp8"), List.of())
                .part("diffusion_model").orElseThrow().primary().file());
    }

    @Test void severalVariantsAndNoneNamedAreListedAndNothingIsDownloaded() throws Exception {
        var e = assertThrows(IllegalArgumentException.class, () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune"), List.of()));
        String m = e.getMessage();
        assertTrue(m.startsWith("acme/Tune has its diffusion_model in several variants: name one.\nIts parts:"), m);
        assertTrue(m.contains("\n→ fornax pull tiny-distilled+acme/Tune:<variant>\nNothing was downloaded."), m);
        for (String v : List.of("q4_k_m", "q8_0", "fp8_e4m3fn")) assertTrue(m.contains(v), m);
        assertTrue(m.contains(FornaxHub.bytes(q4.content().length)), m);   // with sizes
        assertTrue(m.matches("(?s).*upscaler +from tiny-distilled \\(the base\\).*"), m);
        assertTrue(m.matches("(?s).*llm +from acme/Tune:.*"), m);
        assertTrue(m.contains("Nothing was downloaded"), m);
        assertNothingDownloaded();

        // a variant no part has is said as such
        var none = assertThrows(IllegalArgumentException.class, () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q3_k_s"), List.of()));
        assertTrue(none.getMessage().startsWith("No part of acme/Tune is q3_k_s"), none.getMessage());
    }

    @Test void aPlanListsEachRolesFilesWithWhetherTheyFitAndRefusesSeveralVariantsAsData() throws Exception {
        FineTunePlan plan = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Tune"), List.of());
        assertEquals(FineTunePlan.Refusal.SEVERAL_VARIANTS, plan.refusal().reason());
        assertTrue(plan.refusal().message().contains("Nothing was downloaded"), plan.refusal().message());
        assertNull(plan.set());
        assertEquals("tiny-distilled+acme/Tune", plan.ref().toString());
        assertEquals("Tiny Video 1B distilled, acme/Tune (fine-tune)", plan.title());
        var diffusion = plan.role("diffusion_model").orElseThrow();
        assertNull(diffusion.chosen());
        assertEquals(List.of(new FineTunePlan.Choice(TUNE, "split/diffusion_models/tune-Q4_K_M.gguf", (long) q4.content().length, "Q4_K_M", true, null, "q4_k_m"),
                new FineTunePlan.Choice(TUNE, "split/diffusion_models/tune-Q8_0.gguf", (long) q8.content().length, "Q8_0", true, null, "q8_0"),
                new FineTunePlan.Choice(TUNE, "split/diffusion_models/tune-fp8_e4m3fn.safetensors", (long) fp8.content().length, "fp8_e4m3fn", true, null, "fp8_e4m3fn")),
                diffusion.choices());
        // refused: nothing to pull
        assertNull(plan.reference());
        assertNull(plan.keep());
        // a role settled by its one file is chosen; one the repo hasn't is the base's, with no choices
        assertEquals("split/text_encoders/tune-encoder-fp8.safetensors", plan.role("llm").orElseThrow().chosen());
        assertEquals("split/vae/b-tune-vae.safetensors", plan.role("vae").orElseThrow().chosen());
        assertEquals(List.of(), plan.role("upscaler").orElseThrow().choices());
        assertNull(plan.role("upscaler").orElseThrow().chosen());
        assertNothingDownloaded();

        // with a variant: the set, as fineTune assembles it, and the role kept is the base's
        FineTunePlan q8Plan = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of("llm"));
        assertNull(q8Plan.refusal());
        assertEquals(hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of("llm")), q8Plan.set());
        assertEquals("split/diffusion_models/tune-Q8_0.gguf", q8Plan.role("diffusion_model").orElseThrow().chosen());
        var llm = q8Plan.role("llm").orElseThrow();
        assertTrue(llm.kept());
        assertNull(llm.chosen());
        assertEquals(1, llm.choices().size());   // still listed, to choose instead of the base's
        assertNothingDownloaded();
    }

    /** Each choice's variant, planned again, chooses it: how an app lets the person pick one. */
    @Test void aChoicesVariantPlannedAgainChoosesIt() throws Exception {
        FineTunePlan plan = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Tune"), List.of());
        int checked = 0;
        for (var rc : plan.roles())
            for (var c : rc.choices()) {
                FineTunePlan again = hub(false).planFineTune(plan.ref().withVariant(c.variant()), List.of());
                assertEquals(c.file(), again.role(rc.role()).orElseThrow().chosen(), rc.role() + " " + c);
                checked++;
            }
        assertEquals(6, checked);   // three of the diffusion model, the text encoder, both VAEs
        assertEquals("fp8", plan.role("llm").orElseThrow().choices().get(0).variant());
        // a file named by no precision word has none: the role's one file is chosen whatever the variant
        assertNull(plan.role("vae").orElseThrow().choices().get(0).variant());
        assertNothingDownloaded();
    }

    /**
     * A variant picks the files whose precision it is, exactly: {@code fp8} is a word of {@code fp8_e4m3fn}'s name too,
     * but picks the fp8 file alone, so each file's variant is its own precision. A kept role's files say their variants,
     * but planned again the role stays the base's.
     */
    @Test void aVariantPicksTheFilesOfItsPrecisionExactly() throws Exception {
        fake.add("acme/Fp8", "split/diffusion_models/tune-fp8.safetensors", java.util.Arrays.copyOf(fp8.content(), fp8.content().length + 1), true);
        fake.add("acme/Fp8", "split/diffusion_models/tune-fp8_e4m3fn.safetensors", fp8.content(), true);
        fake.add("acme/Fp8", "split/vae/tune-video-vae-bf16.safetensors", VIDEO_VAE, true);
        FineTunePlan plan = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Fp8"), List.of("vae"));
        assertEquals(FineTunePlan.Refusal.SEVERAL_VARIANTS, plan.refusal().reason());
        var diffusion = plan.role("diffusion_model").orElseThrow().choices();
        assertEquals(List.of("fp8", "fp8_e4m3fn"), diffusion.stream().map(FineTunePlan.Choice::variant).toList());
        assertEquals("split/diffusion_models/tune-fp8.safetensors", hub(false).planFineTune(plan.ref().withVariant("fp8"),
                List.of("vae")).role("diffusion_model").orElseThrow().chosen());
        assertEquals("bf16", plan.role("vae").orElseThrow().choices().get(0).variant());
        FineTunePlan again = hub(false).planFineTune(plan.ref().withVariant("fp8_e4m3fn"), List.of("vae"));
        assertNull(again.refusal());
        assertEquals("split/diffusion_models/tune-fp8_e4m3fn.safetensors", again.role("diffusion_model").orElseThrow().chosen());
        assertEquals(List.of("vae"), again.keep());
        assertEquals(base.part("vae").orElseThrow(), again.set().part("vae").orElseThrow());
        assertEquals(FineTuneRef.parse("tiny-distilled+acme/Fp8@" + FakeHub.commit("acme/Fp8") + ":fp8_e4m3fn"), again.reference());
        assertNothingDownloaded();
    }

    /**
     * A plan's reference is pinned to the commit it read and spells itself, and with its keep it assembles the set the
     * plan chose, file for file.
     */
    @Test void aPlansReferenceAndKeepAssembleWhatItChose() throws Exception {
        FineTunePlan plan = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:Q8_0"), List.of("llm"));
        assertNull(plan.refusal());
        FineTuneRef ref = plan.reference();
        assertEquals("tiny-distilled+acme/Tune@" + FakeHub.commit(TUNE) + ":q8_0", ref.toString());
        assertEquals(ref, FineTuneRef.parse(ref.toString()));
        assertEquals(List.of("llm"), plan.keep());
        ModelSet pulled = hub(false).fineTune(ref, plan.keep());
        for (var rc : plan.roles())
            assertEquals(plan.set().part(rc.role()).orElseThrow().sources(), pulled.part(rc.role()).orElseThrow().sources(), rc.role());
        assertNothingDownloaded();
    }

    /** The repo's licence as its card states it, and whether it is gated, come with the file list: no request more. */
    @Test void aPlanSaysTheReposLicenceAndWhetherItIsGated() throws Exception {
        assertNull(hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of()).license());
        fake.cardData(TUNE, "{\"license\": \"apache-2.0\", \"tags\": [\"video\"]}");
        int listings = fake.listings.size();
        FineTunePlan plan = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of());
        assertEquals("apache-2.0", plan.license());
        assertFalse(plan.gated());
        assertEquals(listings + 1, fake.listings.size(), "one listing, as before");
        fake.cardData(TUNE, "{\"license\": \"other\", \"license_name\": \"acme-community\"}");
        assertEquals("acme-community", hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of()).license());
        fake.cardData(TUNE, "{\"license\": [\"mit\", \"apache-2.0\"]}");
        assertEquals("mit, apache-2.0", hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of()).license());
        fake.cardData(TUNE, "{\"tags\": [\"video\"]}");
        assertNull(hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of()).license());
        // a gated repo, with a token that may read it
        fake.gate(TUNE);
        FornaxHub withToken = FornaxHub.builder().cacheRoot(dir.resolve("hub")).home(dir.resolve("home")).endpoint(fake.endpoint())
                .token(fake.token).modelFolders(ModelFolders.none()).reserveBytes(0).retryDelay(Duration.ofMillis(10))
                .catalogue(List.of(base)).offline(false).build();
        assertTrue(withToken.planFineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of()).gated());
        assertNothingDownloaded();
    }

    @Test void aPlanOfAMisfitSaysWhichAndWhy() throws Exception {
        FineTunePlan plan = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Bad:q8_0"), List.of());
        assertEquals(FineTunePlan.Refusal.MISFIT, plan.refusal().reason());
        assertTrue(plan.refusal().message().startsWith("acme/Bad split_files/diffusion_models/bad-Q8_0.gguf doesn't fit"), plan.refusal().message());
        var c = plan.role("diffusion_model").orElseThrow().choices().get(0);
        assertEquals(false, c.fits());
        assertEquals("blocks.0.w.weight is [8, 5] in it, and [8, 4] in the base", c.why());
        assertEquals(true, plan.role("vae").orElseThrow().choices().get(0).fits());
        assertNothingDownloaded();
        // a role the base hasn't is the caller's mistake, not a refusal
        assertThrows(IllegalArgumentException.class, () -> hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Bad"), List.of("clip")));
    }

    @Test void aKeptRoleIsTheBasesAndAFlatRepoIsMatchedByHeaders() throws Exception {
        ModelSet kept = hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q4_k_m"), List.of("llm", "audio_vae"));
        assertEquals(base.part("llm").orElseThrow(), kept.part("llm").orElseThrow());
        assertEquals(base.part("audio_vae").orElseThrow(), kept.part("audio_vae").orElseThrow());
        assertEquals("split/vae/b-tune-vae.safetensors", kept.part("vae").orElseThrow().primary().file());
        assertEquals(List.of("llm", "audio_vae"), kept.fineTune().kept());
        var unknown = assertThrows(IllegalArgumentException.class, () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of("clip")));
        assertTrue(unknown.getMessage().contains("tiny-distilled has no part clip to keep"), unknown.getMessage());

        ModelSet flat = hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Flat"), List.of());
        assertEquals("flat-Q8_0.gguf", flat.part("diffusion_model").orElseThrow().primary().file());
        assertEquals("flat-video-vae.safetensors", flat.part("vae").orElseThrow().primary().file());
        for (String r : List.of("llm", "audio_vae", "upscaler")) assertEquals(base.part(r).orElseThrow(), flat.part(r).orElseThrow());
    }

    @Test void aPartOfAnotherShapeIsRefusedByNameBeforeAnythingIsDownloaded() throws Exception {
        FornaxHub hub = hub(false);
        var e = assertThrows(IllegalArgumentException.class, () -> hub.fetch("tiny-distilled+acme/Bad:q8_0", PullListener.NONE));
        assertEquals("acme/Bad split_files/diffusion_models/bad-Q8_0.gguf doesn't fit in place of tiny-distilled's diffusion_model.\n"
                + "Its header: blocks.0.w.weight is [8, 5] in it, and [8, 4] in the base.\n"
                + "To use the base's diffusion model instead (results may differ from the fine-tune as published):\n→ fornax pull tiny-distilled+acme/Bad:q8_0 --keep diffusion_model\n"
                + "Nothing was downloaded.", e.getMessage());
        // its header was read with a Range request, and nothing else: no file downloaded, no set kept
        assertTrue(fake.gets(badQ8) >= 1);
        assertNothingDownloaded();
        assertTrue(hub.savedSets().isEmpty());
    }

    @Test void thePullAMisfitNamesKeepsTheRolesAlreadyKept() throws Exception {
        String m = assertThrows(IllegalArgumentException.class, () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Bad:q8_0"),
                List.of("upscaler"))).getMessage();
        assertTrue(m.contains("To use the base's diffusion model instead (results may differ from the fine-tune as published):\n→ fornax pull tiny-distilled+acme/Bad:q8_0 --keep upscaler,diffusion_model\n"), m);
        assertNothingDownloaded();
    }

    @Test void aKeptRoleTakesNoFileSoAMisfitInItsFolderIsPassedOver() throws Exception {
        // a VAE folder whose one file is neither VAE: refused, naming --keep, which then takes the base's both
        fake.add("acme/Odd", "split/diffusion_models/odd-Q8_0.gguf",
                gguf(Map.of(), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8)), true);
        fake.add("acme/Odd", "split/vae/odd-vae.safetensors", UPSCALER, true);
        var e = assertThrows(IllegalArgumentException.class, () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Odd"), List.of()));
        assertTrue(e.getMessage().contains("\n→ fornax pull tiny-distilled+acme/Odd --keep vae,audio_vae\n"), e.getMessage());
        ModelSet kept = hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Odd"), List.of("vae", "audio_vae"));
        assertEquals("split/diffusion_models/odd-Q8_0.gguf", kept.part("diffusion_model").orElseThrow().primary().file());
        assertEquals(base.part("vae").orElseThrow(), kept.part("vae").orElseThrow());
        assertEquals(base.part("audio_vae").orElseThrow(), kept.part("audio_vae").orElseThrow());
        assertNothingDownloaded();
    }

    @Test void aListedPathWithDotDotOrADriveIsNeverAskedFor() throws Exception {
        byte[] tuned = gguf(Map.of(), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
        fake.add("acme/Dots", "split/diffusion_models/tune-Q8_0.gguf", tuned, true);
        FakeHub.File evil = fake.add("acme/Dots", "split/diffusion_models/../diffusion_models/evil-Q8_0.gguf",
                java.util.Arrays.copyOf(tuned, tuned.length + 1), true);   // its own etag, so its requests are its own
        // names git allows that Windows reads as a drive's or its root's: outside the snapshot there too
        FakeHub.File drive = fake.add("acme/Dots", "C:/diffusion_models/drive-Q8_0.gguf",
                java.util.Arrays.copyOf(tuned, tuned.length + 2), true);
        FakeHub.File root = fake.add("acme/Dots", "\\x/diffusion_models/root-Q8_0.gguf",
                java.util.Arrays.copyOf(tuned, tuned.length + 3), true);
        ModelSet set = hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Dots:q8_0"), List.of());
        assertEquals("split/diffusion_models/tune-Q8_0.gguf", set.part("diffusion_model").orElseThrow().primary().file());
        assertEquals(0, fake.gets(evil));
        assertEquals(0, fake.gets(drive));
        assertEquals(0, fake.gets(root));
        assertThrows(IllegalArgumentException.class, () -> new Source("acme/Dots", "C:/x.gguf"));
        assertThrows(IllegalArgumentException.class, () -> new Source("acme/Dots", "a\\b.gguf"));
    }

    /**
     * A header on disk over the cap isn't read, as one from the Hub isn't: a file in the cache is whatever its repo put
     * there, and a header of many MB would otherwise be kept whole. A safetensors header of exactly 64 MiB, whose JSON
     * is well formed, is read, as the Hub's copy would be; one a byte longer isn't, nor one declaring 2^62 bytes, which
     * is refused by its length before anything is kept for it.
     */
    @Test void aHeaderOnDiskOverTheCapIsntRead() throws Exception {
        String json = "{\"a.weight\":{\"dtype\":\"F16\",\"shape\":[2,2],\"data_offsets\":[0,8]}";
        int len = (int) RepoIndex.MAX_TABLE_BYTES;
        byte[] header = new byte[len + 1];
        java.util.Arrays.fill(header, (byte) ' ');
        byte[] start = json.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(start, 0, header, 0, start.length);
        header[len - 1] = '}';
        Path atCap = dir.resolve("at-cap.safetensors");
        try (var out = Files.newOutputStream(atCap)) {
            out.write(java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(len).array());
            out.write(header, 0, len);
            out.write(new byte[8]);
        }
        assertTrue(PartHeader.read(atCap).isPresent());
        header[len - 1] = ' ';
        header[len] = '}';
        Path over = dir.resolve("over.safetensors");
        try (var out = Files.newOutputStream(over)) {
            out.write(java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(len + 1).array());
            out.write(header);
            out.write(new byte[8]);
        }
        assertTrue(PartHeader.read(over).isEmpty());
        Path huge = dir.resolve("huge.safetensors");
        Files.write(huge, java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(1L << 62).array());
        assertTrue(PartHeader.read(huge).isEmpty());
    }

    /**
     * A GGUF's table has no length of its own to refuse, so the cap is all that stops its read: one whose header ends
     * at exactly 64 MiB is read, as the Hub's copy would be, and one a byte longer isn't, nor one cut short. The files
     * are sparse: the header's bulk is a u8 array, which the reader passes over.
     */
    @Test void aGgufHeaderOnDiskOverTheCapOrCutShortIsntRead() throws Exception {
        long cap = RepoIndex.MAX_TABLE_BYTES;
        assertTrue(PartHeader.read(WeightFiles.paddedGguf(dir.resolve("at-cap.gguf"), cap)).isPresent());
        assertTrue(PartHeader.read(WeightFiles.paddedGguf(dir.resolve("over.gguf"), cap + 1)).isEmpty());
        Path cut = WeightFiles.paddedGguf(dir.resolve("cut.gguf"), 1 << 20);
        try (var ch = java.nio.channels.FileChannel.open(cut, java.nio.file.StandardOpenOption.WRITE)) { ch.truncate((1 << 20) - 1); }
        assertTrue(PartHeader.read(cut).isEmpty());
    }

    @Test void aServerThatIgnoresRangeStillGivesTheHeaderAndNoDownload() throws Exception {
        fake.ignoreRange = true;   // it sends the whole file: the read stops at the header, and the rest is dropped
        ModelSet set = hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of());
        assertEquals(q8.path(), set.part("diffusion_model").orElseThrow().primary().file());
        assertNothingDownloaded();
    }

    // ---- a set's part pulled by reference names the fine-tune pull (#898) ----

    /** Why pulling {@code ref} by reference, a part of a ComfyUI set, is refused by {@code hub}. */
    private static String refusal(FornaxHub hub, String ref) {
        return assertThrows(IllegalArgumentException.class, () -> hub.resolve(ModelRef.parse(ref))).getMessage();
    }

    @Test void aPartOfAFineTuneOfACatalogueSetNamesThePullThatRunsItWithItsVariants() throws Exception {
        fake.cardData(TUNE, "{\"base_model\":[\"someone/Other\",\"" + BASE_REPO + "\"]}");
        String m = refusal(hub(false), TUNE + ":Q8_0");
        assertTrue(m.startsWith(TUNE + " split/diffusion_models/tune-Q8_0.gguf is a part of a ComfyUI model set"), m);
        assertTrue(m.contains(" as the sets fornax models lists.\nIt is a fine-tune of " + BASE_REPO
                + ", which runs as a set of its own:\n→ fornax pull tiny-distilled+" + TUNE + ":<variant>\n"), m);
        assertTrue(m.matches("(?s).*\nIts variants: q4_k_m \\(\\d+ B\\), q8_0 \\(\\d+ B\\), fp8_e4m3fn \\(\\d+ B\\)\nNothing was downloaded\\."), m);
        assertNothingDownloaded();
    }

    @Test void aTagMatchingSeveralOfASetsPartsIsRefusedAsThemNotAsAChoice() throws Exception {
        fake.cardData(TUNE, "{\"base_model\":\"" + BASE_REPO + "\"}");
        fake.add(TUNE, "split/text_encoders/gguf/tune-encoder-Q8_0.gguf",
                gguf(Map.of("general.architecture", "gemma3"), "token_embd.weight", shape(16, 32)), true);
        String m = refusal(hub(false), TUNE + ":Q8_0");
        assertTrue(m.contains("is a part of a ComfyUI model set") && m.contains("fornax pull tiny-distilled+" + TUNE + ":<variant>"), m);
        assertFalse(m.contains("matches several"), m);
        assertNothingDownloaded();
    }

    @Test void aBaseTwoSetsShareNamesEach() throws Exception {
        fake.cardData(TUNE, "{\"base_model\":\"" + BASE_REPO + "\"}");
        ModelSet dev = ModelSet.of("tiny-dev", Kind.VIDEO, "Tiny Video 1B dev", "stable-diffusion.cpp", base.parts().toArray(Part[]::new))
                .withCapabilities(Capability.VIDEO);
        FornaxHub both = FornaxHub.builder().cacheRoot(dir.resolve("hub")).home(dir.resolve("home")).endpoint(fake.endpoint())
                .token((String) null).modelFolders(ModelFolders.none()).reserveBytes(0).retryDelay(Duration.ofMillis(10))
                .catalogue(List.of(base, dev)).offline(false).build();
        String m = refusal(both, TUNE + ":Q8_0");
        assertTrue(m.contains("→ fornax pull tiny-distilled+" + TUNE + ":<variant>\n→ fornax pull tiny-dev+" + TUNE + ":<variant>\n"), m);
        assertNothingDownloaded();
    }

    @Test void withoutABaseModelOrOneNotInTheCatalogueTheRefusalIsAsBefore() throws Exception {
        String before = refusal(hub(false), TUNE + ":Q8_0");
        assertFalse(before.contains("fine-tune of"), before);
        assertTrue(before.endsWith("as the sets fornax models lists. Nothing was downloaded."), before);
        fake.cardData(TUNE, "{\"base_model\":\"someone/Elsewhere\"}");
        assertEquals(before, refusal(hub(false), TUNE + ":Q8_0"));
        // the repo of a set no fine-tune can be of (one part) names no pull either
        ModelSet single = ModelSet.of("tiny-one", Kind.VIDEO, "Tiny One", "stable-diffusion.cpp",
                Part.of("diffusion_model", "solo/One", "diffusion_models/one.safetensors")).withCapabilities(Capability.VIDEO);
        FornaxHub one = FornaxHub.builder().cacheRoot(dir.resolve("hub")).home(dir.resolve("home")).endpoint(fake.endpoint())
                .token((String) null).modelFolders(ModelFolders.none()).reserveBytes(0).retryDelay(Duration.ofMillis(10))
                .catalogue(List.of(base, single)).offline(false).build();
        fake.cardData(TUNE, "{\"base_model\":\"solo/One\"}");
        assertEquals(before, refusal(one, TUNE + ":Q8_0"));
        assertNothingDownloaded();
    }

    @Test void aFineTuneWhosePartsNameNoVariantIsNamedWithoutOne() throws Exception {
        fake.add("acme/Plain", "split/diffusion_models/plain.gguf", q8.content(), true);
        fake.cardData("acme/Plain", "{\"base_model\":\"" + BASE_REPO + "\"}");
        String m = refusal(hub(false), "acme/Plain");
        assertTrue(m.contains("\n→ fornax pull tiny-distilled+acme/Plain\nNothing was downloaded."), m);
        assertFalse(m.contains("<variant>") || m.contains("Its variants"), m);
        // as printed, it runs
        assertNull(hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Plain"), List.of()).refusal());
        assertNothingDownloaded();
    }

    @Test void whereTheVariantsCantBeReadTheHintedPullNamesNoneAsThatPullListsThem() throws Exception {
        fake.cardData(TUNE, "{\"base_model\":\"" + BASE_REPO + "\"}");
        RepoIndex.RepoInfo info = new RepoIndex(fake.endpoint(), null).info(TUNE, "main");
        // a hub that reaches no Hub: the plan that reads the variants fails
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hub")).home(dir.resolve("home"))
                .endpoint(java.net.URI.create("http://127.0.0.1:1")).token((String) null).modelFolders(ModelFolders.none())
                .reserveBytes(0).retryDelay(Duration.ofMillis(10)).catalogue(List.of(base)).offline(false).build();
        String m = assertThrows(IllegalArgumentException.class, () -> hub.refuseSetParts(info, null,
                List.of("split/diffusion_models/tune-Q8_0.gguf"))).getMessage();
        assertTrue(m.contains("\n→ fornax pull tiny-distilled+" + TUNE + "\nNothing was downloaded."), m);
        assertFalse(m.contains("<variant>") || m.contains("Its variants"), m);
    }

    @Test void aRevisionNamedIsTheOneThePullNamesAndTheVariantsAreOf() throws Exception {
        fake.cardData(TUNE, "{\"base_model\":\"" + BASE_REPO.toLowerCase(java.util.Locale.ROOT) + "\"}");
        String commit = FakeHub.commit(TUNE);
        String m = refusal(hub(false), TUNE + "@" + commit + ":Q8_0");
        assertTrue(m.contains("→ fornax pull tiny-distilled+" + TUNE + "@" + commit + ":<variant>\n"), m);
        assertTrue(m.contains("\nIts variants: q4_k_m"), m);
        assertEquals(List.of(TUNE + "@" + commit, TUNE + "@" + commit), fake.listings);
        assertNothingDownloaded();
    }

    // ---- several files of a part that the variant doesn't settle (#898) ----

    static final String UP = "acme/Up";
    /** An upscaler of another shape than the base's, as a temporal one is beside a spatial one. */
    static final byte[] TEMPORAL = safetensors("up.weight", "BF16", shape(4, 8));
    /** A text encoder of another width than the base's, as one retrained for another model would be. */
    static final byte[] MISFIT_ENCODER = safetensors("model.embed_tokens.weight", "BF16", shape(32, 24),
            "model.layers.0.mlp.weight", "BF16", shape(24, 24));

    /** acme/Up: its diffusion model at Q8_0 (and Q4_K_M too, where {@code q4}), and these upscalers, all bf16. */
    private List<FakeHub.File> up(boolean q4, byte[]... upscalers) {
        fake.add(UP, "split/diffusion_models/up-Q8_0.gguf", q8.content(), true);
        if (q4) fake.add(UP, "split/diffusion_models/up-Q4_K_M.gguf", this.q4.content(), true);
        List<FakeHub.File> out = new java.util.ArrayList<>();
        for (int i = 0; i < upscalers.length; i++)
            out.add(fake.add(UP, "split/latent_upscale_models/up-" + (char) ('a' + i) + "-x2-bf16.safetensors", upscalers[i], true));
        return out;
    }

    // ---- the variants offered to choose from (#931) ----

    /**
     * An offer lists each variant of the diffusion model with its whole set's size and fit; the recommended one is the
     * largest that fits, else the largest with little room; a variant too large, or whose part doesn't load, is marked
     * no and never recommended.
     */
    @Test void anOfferListsEachVariantAndRecommendsTheLargestThatFits() throws Exception {
        FineTuneRef ref = FineTuneRef.parse("tiny-distilled+acme/Tune");
        FineTuneOffer all = hub(false).offerFineTune(ref, List.of(), b -> org.fornax4j.MemoryCheck.Fit.FITS);
        assertTrue(all.asks());
        assertEquals("diffusion_model", all.role());
        assertEquals(List.of("q4_k_m", "q8_0", "fp8_e4m3fn"), all.options().stream().map(FineTuneOffer.Option::variant).toList());
        var q8 = all.option("q8_0").orElseThrow();
        assertSame(q8, all.option("Q8_0").orElseThrow(), "in any case, as a reference takes it");
        assertNull(q8.plan().refusal());
        assertEquals("split/diffusion_models/tune-Q8_0.gguf", q8.plan().role("diffusion_model").orElseThrow().chosen());
        assertTrue(q8.setBytes() > q8.partBytes("diffusion_model"), "the whole set, not the part alone");
        assertFalse(q8.downloaded());
        var largest = all.options().stream().filter(o -> o.mark() != FineTuneOffer.Mark.NO)
                .max(java.util.Comparator.comparingLong(FineTuneOffer.Option::setBytes)).orElseThrow();
        assertSame(largest, all.recommended().orElseThrow());

        // what is larger than q8_0's set doesn't fit: q8_0 is recommended, the larger marked no
        long limit = q8.setBytes();
        FineTuneOffer some = hub(false).offerFineTune(ref, List.of(),
                b -> b > limit ? org.fornax4j.MemoryCheck.Fit.TOO_LARGE : org.fornax4j.MemoryCheck.Fit.FITS);
        assertEquals("q8_0", some.recommended().orElseThrow().variant());
        some.options().stream().filter(o -> o.setBytes() > limit)
                .forEach(o -> assertEquals(FineTuneOffer.Mark.NO, o.mark(), o.variant()));

        // little room only: the largest of those
        FineTuneOffer tight = hub(false).offerFineTune(ref, List.of(), b -> org.fornax4j.MemoryCheck.Fit.LITTLE_ROOM);
        assertEquals(FineTuneOffer.Mark.LITTLE_ROOM, tight.recommended().orElseThrow().mark());
        assertEquals("fits, little room left", tight.recommended().orElseThrow().why());
        // none fits: none recommended
        assertTrue(hub(false).offerFineTune(ref, List.of(), b -> org.fornax4j.MemoryCheck.Fit.TOO_LARGE).recommended().isEmpty());
        assertNothingDownloaded();
    }

    /** A variant named, or a refusal that isn't for several variants: nothing to choose. */
    @Test void anOfferWithAVariantNamedHasOneOptionAndAMisfitNone() throws Exception {
        FineTuneOffer named = hub(false).offerFineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of(),
                b -> org.fornax4j.MemoryCheck.Fit.FITS);
        assertFalse(named.asks());
        assertNull(named.role());
        assertEquals(List.of("q8_0"), named.options().stream().map(FineTuneOffer.Option::variant).toList());
        FineTuneOffer bad = hub(false).offerFineTune(FineTuneRef.parse("tiny-distilled+acme/Bad"), List.of(),
                b -> org.fornax4j.MemoryCheck.Fit.FITS);
        assertTrue(bad.options().isEmpty());
        assertEquals(FineTunePlan.Refusal.MISFIT, bad.plan().refusal().reason());
        assertNothingDownloaded();
    }

    /**
     * Every offer says, before the download is asked, which licences to check, the fine-tune's card's beside its
     * base's ("not stated" where a card names none), and what a community fine-tune of its kind may do.
     */
    @Test void anOfferNotesBothLicencesAndWhatAFineTuneOfItsKindMayDo() throws Exception {
        FineTuneRef ref = FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0");
        FineTuneOffer none = hub(false).offerFineTune(ref, List.of(), b -> org.fornax4j.MemoryCheck.Fit.FITS);
        assertEquals(List.of("Check the licence: a fine-tune can carry different terms from its base (for example, no "
                        + "commercial use). acme/Tune: not stated; " + BASE_REPO + " (its base): not stated.",
                        "Community fine-tunes can make content the original wouldn't."), none.notes());

        fake.cardData(TUNE, "{\"license\": \"other\", \"license_name\": \"acme-community\"}");
        fake.cardData(BASE_REPO, "{\"license\": \"apache-2.0\"}");
        String both = hub(false).offerFineTune(ref, List.of(), b -> org.fornax4j.MemoryCheck.Fit.FITS).licenseNote();
        assertTrue(both.endsWith("acme/Tune: acme-community; " + BASE_REPO + " (its base): apache-2.0."), both);
        // a refused offer notes them too, for an app that shows the refusal with its plan
        assertEquals(2, hub(false).offerFineTune(FineTuneRef.parse("tiny-distilled+acme/Bad"), List.of(),
                b -> org.fornax4j.MemoryCheck.Fit.FITS).notes().size());

        // the catalogue's word for the base's licence is taken before its card's
        base = base.withLicense("Tiny Licence (no commercial use)");
        assertTrue(hub(false).offerFineTune(ref, List.of(), b -> org.fornax4j.MemoryCheck.Fit.FITS).licenseNote()
                .endsWith("(its base): Tiny Licence (no commercial use)."));
        assertNothingDownloaded();
    }

    @Test void aBaseWhoseCardCantBeReadIsSaidSo() throws Exception {
        fake.unlist(BASE_REPO);   // its files are read, its card can't be: the offer still stands
        FineTuneOffer offer = hub(false).offerFineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of(),
                b -> org.fornax4j.MemoryCheck.Fit.FITS);
        assertEquals(1, offer.options().size());
        assertTrue(offer.licenseNote().endsWith(BASE_REPO + " (its base): " + FineTuneOffer.UNREAD + "."), offer.licenseNote());
    }

    /**
     * A repo named alone is a fine-tune where its files are a set's parts and its card names the set's model, among
     * others too; not without a base_model, nor with another's, nor where its files aren't in a set's folders.
     */
    @Test void aRepoNamedAloneIsAFineTuneByItsCardsBaseModel() throws Exception {
        RepoIndex index = new RepoIndex(fake.endpoint(), null);
        assertTrue(hub(false).fineTuneOf(index.info(TUNE, "main"), null, null).isEmpty(), "no base_model");
        fake.cardData(TUNE, "{\"base_model\":\"someone/Elsewhere\"}");
        assertTrue(hub(false).fineTuneOf(index.info(TUNE, "main"), null, null).isEmpty(), "another's");
        fake.cardData(TUNE, "{\"base_model\":[\"someone/Other\",\"" + BASE_REPO + "\"]}");
        assertEquals(java.util.Optional.of(new FineTuneRef("tiny-distilled", TUNE, "v2", "q8_0")),
                hub(false).fineTuneOf(index.info(TUNE, "main"), "v2", "Q8_0"));
        fake.cardData(FLAT, "{\"base_model\":\"" + BASE_REPO + "\"}");
        assertTrue(hub(false).fineTuneOf(index.info(FLAT, "main"), null, null).isEmpty(), "files in no set's folders");
        assertNothingDownloaded();
    }

    /** One line by kind: a language model's, an image, video or sound model's; none for a kind neither is true of. */
    @Test void theRiskNoteIsByKind() {
        assertTrue(FineTuneOffer.riskNote(Kind.CHAT).startsWith("Community fine-tunes can follow instructions hidden in web pages"));
        assertEquals(FineTuneOffer.riskNote(Kind.CHAT), FineTuneOffer.riskNote(Kind.VISION));
        for (Kind k : List.of(Kind.IMAGE, Kind.VIDEO, Kind.SONG, Kind.SPEECH))
            assertEquals("Community fine-tunes can make content the original wouldn't.", FineTuneOffer.riskNote(k), k.name());
        for (Kind k : List.of(Kind.EMBEDDING, Kind.RERANK, Kind.TRANSCRIPTION, Kind.DETECTION, Kind.SEGMENTATION, Kind.VAD))
            assertNull(FineTuneOffer.riskNote(k), k.name());
    }

    /**
     * A variant whose own text encoder (or upscaler) doesn't load for the base is refused, never given the base's
     * unasked: the fine-tune may have retrained it (#898). The pull that takes the base's for every such part is
     * offered, with what that means, and it settles the variant. One whose own diffusion model doesn't load is offered
     * nothing: the base's would be no fine-tune.
     */
    @Test void aVariantWhosePartsDontLoadIsOfferedTheBasesNeverGivenThem() throws Exception {
        String repo = "acme/Enc";
        byte[] tuned = gguf(Map.of("general.architecture", "ltxv"), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
        fake.add(repo, "split/diffusion_models/enc-Q4_K_M.gguf", tuned, true);
        fake.add(repo, "split/diffusion_models/enc-Q8_0.gguf", java.util.Arrays.copyOf(tuned, tuned.length + 1), true);
        fake.add(repo, "split/diffusion_models/enc-BF16.gguf", gguf(Map.of(), "blocks.0.w.weight", shape(8, 5), "blocks.0.w.bias", shape(8)), true);
        fake.add(repo, "split/text_encoders/enc-encoder.safetensors", safetensors("model.embed_tokens.weight", "BF16", shape(32, 24),
                "model.layers.0.mlp.weight", "BF16", shape(24, 24)), true);
        fake.add(repo, "split/latent_upscale_models/enc-up.safetensors", TEMPORAL, true);
        FineTuneOffer offer = hub(false).offerFineTune(FineTuneRef.parse("tiny-distilled+acme/Enc"), List.of(),
                b -> org.fornax4j.MemoryCheck.Fit.FITS);
        assertEquals(List.of("bf16", "q4_k_m", "q8_0"), offer.options().stream().map(FineTuneOffer.Option::variant).toList());
        for (var o : offer.options()) assertEquals(FineTuneOffer.Mark.NO, o.mark(), o.variant());
        assertTrue(offer.recommended().isEmpty(), "never taken unasked");
        assertNull(offer.option("bf16").orElseThrow().keepInstead(), "its own diffusion model doesn't load");

        var q8 = offer.option("q8_0").orElseThrow();
        assertEquals("its text encoder doesn't fit this model", q8.why());
        assertEquals("fornax pull tiny-distilled+acme/Enc:q8_0 --keep llm,upscaler", q8.keepInstead());
        assertEquals("text encoder and upscaler", q8.keptInsteadWords());
        assertEquals(List.of("llm", "upscaler"), q8.plan().refusal().keep());
        String m = q8.plan().refusal().message();
        assertTrue(m.contains("enc-encoder.safetensors doesn't fit in place of tiny-distilled's llm.\n"), m);
        assertTrue(m.contains("enc-up.safetensors doesn't fit in place of tiny-distilled's upscaler.\n"), m);
        assertTrue(m.endsWith("To use the base's text encoder and upscaler instead (" + FineTunes.MAY_DIFFER + "):\n→ "
                + q8.keepInstead() + "\nNothing was downloaded."), m);

        // the pull offered settles it, and keeping one part already names only the other
        FineTuneOffer kept = hub(false).offerFineTune(FineTuneRef.parse("tiny-distilled+acme/Enc:q8_0"), List.of("llm", "upscaler"),
                b -> org.fornax4j.MemoryCheck.Fit.FITS);
        assertNull(kept.options().get(0).plan().refusal());
        assertNull(kept.options().get(0).keepInstead());
        var some = hub(false).offerFineTune(FineTuneRef.parse("tiny-distilled+acme/Enc"), List.of("llm"),
                b -> org.fornax4j.MemoryCheck.Fit.FITS).option("q8_0").orElseThrow();
        assertEquals("fornax pull tiny-distilled+acme/Enc:q8_0 --keep llm,upscaler", some.keepInstead());
        assertEquals("upscaler", some.keptInsteadWords());
        assertNothingDownloaded();
    }

    /**
     * A part none of whose files fits is said with a chosen part that doesn't fit, in one refusal whose one pull takes
     * the base's for both: not one pull per refusal, each refused for the next part (#898).
     */
    @Test void aPartNoneOfWhoseFilesFitsIsRefusedWithTheOthersThatDont() throws Exception {
        up(false, TEMPORAL, another(TEMPORAL, 1));
        fake.add(UP, "split/text_encoders/up-encoder-bf16.safetensors", MISFIT_ENCODER, true);
        FineTunePlan.Refusal r = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Up:q8_0"), List.of()).refusal();
        assertEquals(FineTunePlan.Refusal.MISFIT, r.reason());
        assertEquals(List.of("llm", "upscaler"), r.keep());
        assertTrue(r.message().startsWith("acme/Up split/text_encoders/up-encoder-bf16.safetensors doesn't fit in place of "
                + "tiny-distilled's llm.\n"), r.message());
        assertTrue(r.message().contains("\nacme/Up split/latent_upscale_models/up-a-x2-bf16.safetensors doesn't fit in place of "
                + "tiny-distilled's upscaler.\n"), r.message());
        assertTrue(r.message().endsWith("To use the base's text encoder and upscaler instead (" + FineTunes.MAY_DIFFER + "):\n"
                + "→ fornax pull tiny-distilled+acme/Up:q8_0 --keep llm,upscaler\nNothing was downloaded."), r.message());
        assertNull(hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Up:q8_0"), r.keep()).refusal());
        assertNothingDownloaded();
    }

    /**
     * A VAE file in the folder both VAE roles share that fits neither no longer refuses the repo before its variants
     * are offered: each variant says it with the rest that doesn't fit, and one pull takes the base's for all of them.
     */
    @Test void aVaeThatFitsNeitherRoleIsSaidWithTheRestThatDont() throws Exception {
        String repo = "acme/Lt";
        byte[] tuned = gguf(Map.of("general.architecture", "ltxv"), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
        fake.add(repo, "split/diffusion_models/lt-Q4_K_M.gguf", tuned, true);
        fake.add(repo, "split/diffusion_models/lt-Q8_0.gguf", java.util.Arrays.copyOf(tuned, tuned.length + 1), true);
        fake.add(repo, "split/text_encoders/lt-encoder.safetensors", MISFIT_ENCODER, true);
        fake.add(repo, "split/vae/lt-vae.safetensors", safetensors("first_stage_model.conv.weight", "BF16", shape(4, 4)), true);
        FineTuneOffer offer = hub(false).offerFineTune(FineTuneRef.parse("tiny-distilled+acme/Lt"), List.of(),
                b -> org.fornax4j.MemoryCheck.Fit.FITS);
        assertEquals(List.of("q4_k_m", "q8_0"), offer.options().stream().map(FineTuneOffer.Option::variant).toList());
        var q8 = offer.option("q8_0").orElseThrow();
        assertEquals("fornax pull tiny-distilled+acme/Lt:q8_0 --keep llm,vae,audio_vae", q8.keepInstead());
        assertEquals("text encoder, VAE and audio VAE", q8.keptInsteadWords());
        String m = q8.plan().refusal().message();
        assertTrue(m.contains("lt-encoder.safetensors doesn't fit in place of tiny-distilled's llm.\n"), m);
        assertTrue(m.contains("lt-vae.safetensors fits none of tiny-distilled's vae, audio_vae.\n"), m);
        // it settles in one step
        assertNull(hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Lt:q8_0"), List.of("llm", "vae", "audio_vae"))
                .refusal());
        // a variant to name, or one the repo hasn't, is asked for first, so that the pull it names says them all
        assertEquals(FineTunePlan.Refusal.SEVERAL_VARIANTS, hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Lt"),
                List.of()).refusal().reason());
        assertEquals(FineTunePlan.Refusal.NO_VARIANT, hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Lt:iq2_xs"),
                List.of()).refusal().reason());
        assertNothingDownloaded();
    }

    /**
     * A VAE that fits neither VAE role, a part none of whose files fits and a chosen part that doesn't are said in one
     * refusal, in the base's order; where one of the VAE's roles is kept already, the pull keeps it too and its words
     * name only the parts it adds.
     */
    @Test void aVaeThatFitsNeitherRoleIsSaidInTheBasesOrderWithEveryOtherKind() throws Exception {
        up(false, TEMPORAL, another(TEMPORAL, 1));
        fake.add(UP, "split/text_encoders/up-encoder-bf16.safetensors", MISFIT_ENCODER, true);
        fake.add(UP, "split/vae/up-vae.safetensors", UPSCALER, true);
        FineTuneRef ref = FineTuneRef.parse("tiny-distilled+acme/Up:q8_0");
        FineTunePlan.Refusal r = hub(false).planFineTune(ref, List.of()).refusal();
        assertEquals(FineTunePlan.Refusal.MISFIT, r.reason());
        assertEquals(List.of("llm", "vae", "audio_vae", "upscaler"), r.keep());
        String m = r.message();
        int encoder = m.indexOf("up-encoder-bf16.safetensors doesn't fit"), vae = m.indexOf("up-vae.safetensors fits none of"),
                upscaler = m.indexOf("up-a-x2-bf16.safetensors doesn't fit");
        assertTrue(m.startsWith("acme/Up split/text_encoders/") && encoder < vae && vae < upscaler, m);
        assertTrue(m.endsWith("To use the base's text encoder, VAE, audio VAE and upscaler instead (" + FineTunes.MAY_DIFFER
                + "):\n→ fornax pull tiny-distilled+acme/Up:q8_0 --keep llm,vae,audio_vae,upscaler\nNothing was downloaded."), m);
        assertNull(hub(false).planFineTune(ref, r.keep()).refusal());

        FineTunePlan.Refusal kept = hub(false).planFineTune(ref, List.of("vae")).refusal();
        assertEquals(List.of("vae", "llm", "audio_vae", "upscaler"), kept.keep());
        assertTrue(kept.message().endsWith("To use the base's text encoder, audio VAE and upscaler instead (" + FineTunes.MAY_DIFFER
                + "):\n→ fornax pull tiny-distilled+acme/Up:q8_0 --keep vae,llm,audio_vae,upscaler\nNothing was downloaded."),
                kept.message());
        assertNull(hub(false).planFineTune(ref, kept.keep()).refusal());
        assertNothingDownloaded();
    }

    @Test void aRoleIsSaidInWords() {
        assertEquals("text encoder", FineTunes.roleNoun("llm"));
        assertEquals("text encoder", FineTunes.roleNoun("text_encoder"));
        assertEquals("VAE", FineTunes.roleNoun("vae"));
        assertEquals("audio VAE", FineTunes.roleNoun("audio_vae"));
        assertEquals("diffusion model", FineTunes.roleNoun("diffusion_model"));
        assertEquals("upscaler", FineTunes.roleNoun("upscaler"));
        assertEquals("", FineTunes.roleNouns(List.of()));
        assertEquals("upscaler", FineTunes.roleNouns(List.of("upscaler")));
        assertEquals("VAE and text encoder", FineTunes.roleNouns(List.of("vae", "llm")));
        assertEquals("text encoder, VAE and audio VAE", FineTunes.roleNouns(List.of("llm", "vae", "audio_vae")));
        // the words a refusal and an offer say alike: those not kept already, in the order given
        assertEquals("VAE and audio VAE", FineTunes.insteadWords(List.of("vae", "audio_vae"), List.of()));
        assertEquals("audio VAE", FineTunes.insteadWords(List.of("vae", "audio_vae"), List.of("vae", "llm")));
        assertEquals("", FineTunes.insteadWords(List.of("vae", "audio_vae"), List.of("audio_vae", "vae")));
        assertEquals("upscaler and text encoder", FineTunes.insteadWords(List.of("upscaler", "vae", "llm"), List.of("vae")));
    }

    // ---- every command a refusal suggests settles what it was refused for (#898) ----

    /**
     * The invariant the refusals are built to: each command a refusal suggests ({@code → fornax pull ...}, its
     * {@code <variant>} as each variant the refusal lists), run, resolves, or is refused with commands of its own that
     * do in turn, and never comes back to a command already run. Over every shape of repo these tests make.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"tune", "tune-keep-vae", "tune-bad-variant", "up-two-same",
            "up-spatial-temporal", "up-none-fit", "up-named-other", "fp8-word", "mix", "mix2", "bad", "two-parts", "two-parts-q8",
            "two-parts-shared", "plain-bad-variant", "two-parts-up", "single-two-fit", "single-misfit", "single-vae-misfit",
            "parts-misfit", "parts-misfit-none-fit", "vae-unfit-and-encoder", "vae-unfit-none-fit"})
    void everySuggestedCommandSettlesThePart(String shape) throws Exception {
        String start = repoShape(shape);
        List<String> keep = shape.equals("tune-keep-vae") ? List.of("vae") : List.of();
        java.util.Set<String> ran = new java.util.HashSet<>();
        int settled = settle(hub(false), start, keep, ran, 0);
        // a repo of one part that can't run here ends at a refusal that says so, with nothing to run
        assertTrue(settled > 0 || shape.startsWith("single-"), shape + ": no command it suggests resolves");
        assertNothingDownloaded();
    }

    /**
     * The same invariant for the other source of suggested commands: a pull of the repo by its name alone, refused as a
     * set's part, with the pulls its card's base_model names ({@link FornaxHub#refuseSetParts}), over every shape.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"tune", "tune-bad-variant", "up-two-same",
            "up-spatial-temporal", "up-none-fit", "up-named-other", "fp8-word", "mix", "mix2", "bad", "two-parts", "two-parts-q8",
            "two-parts-shared", "plain-bad-variant", "two-parts-up", "single-two-fit", "single-misfit", "single-vae-misfit",
            "parts-misfit", "parts-misfit-none-fit", "vae-unfit-and-encoder", "vae-unfit-none-fit"})
    void everyHintedCommandSettlesThePart(String shape) throws Exception {
        String repo = FineTuneRef.parse(repoShape(shape)).repo();
        fake.cardData(repo, "{\"base_model\": \"" + BASE_REPO + "\"}");
        FornaxHub hub = hub(false);
        RepoIndex.RepoInfo info = new RepoIndex(fake.endpoint(), null).info(repo, "main");
        String m = assertThrows(IllegalArgumentException.class, () -> hub.refuseSetParts(info, null,
                info.files().stream().map(RepoIndex.RepoFile::path).toList())).getMessage();
        java.util.Set<String> ran = new java.util.HashSet<>();
        assertTrue(walk(hub, "pull " + repo, m, ran, 0) > 0 || shape.startsWith("single-"),
                shape + ": no command the hint suggests resolves:\n" + m);
        assertNothingDownloaded();
    }

    /** The repo a shape is, set up on the fake Hub, and the reference its test starts from. */
    private String repoShape(String shape) {
        return switch (shape) {
            case "tune", "tune-keep-vae" -> "tiny-distilled+acme/Tune";
            case "tune-bad-variant" -> "tiny-distilled+acme/Tune:iq2_xs";
            case "up-two-same" -> { up(true, UPSCALER, another(UPSCALER, 1)); yield "tiny-distilled+acme/Up"; }
            case "up-spatial-temporal" -> { up(true, UPSCALER, TEMPORAL); yield "tiny-distilled+acme/Up"; }
            case "up-none-fit" -> { up(false, TEMPORAL, another(TEMPORAL, 1)); yield "tiny-distilled+acme/Up:q8_0"; }
            case "up-named-other" -> { up(true, UPSCALER); yield "tiny-distilled+acme/Up:bf16"; }
            case "fp8-word" -> {
                fake.add("acme/Fp8", "split/diffusion_models/tune-fp8.safetensors", java.util.Arrays.copyOf(fp8.content(), fp8.content().length + 1), true);
                fake.add("acme/Fp8", "split/diffusion_models/tune-fp8_e4m3fn.safetensors", fp8.content(), true);
                yield "tiny-distilled+acme/Fp8";
            }
            case "mix", "mix2" -> {
                byte[] dm = gguf(Map.of(), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
                for (String f : shape.equals("mix") ? List.of("mix-Q8_0.gguf", "mix-fp8.gguf", "mix-fp8_scaled.gguf")
                        : List.of("mix-fp8_e4m3fn.gguf", "mix-fp8_scaled.gguf"))
                    fake.add("acme/M", "split/diffusion_models/" + f, dm, true);
                yield shape.equals("mix") ? "tiny-distilled+acme/M" : "tiny-distilled+acme/M:fp8";
            }
            case "bad" -> "tiny-distilled+acme/Bad";
            case "two-parts-up" -> {
                // the diffusion model and the text encoder in precisions none of which they share, beside two upscalers
                // no variant tells apart
                up(true, UPSCALER, another(UPSCALER, 1));
                fake.add(UP, "split/text_encoders/up-encoder-bf16.safetensors", ENCODER, true);
                fake.add(UP, "split/text_encoders/up-encoder-fp8.safetensors", another(ENCODER, 1), true);
                yield "tiny-distilled+acme/Up";
            }
            case "plain-bad-variant" -> {
                // no file names a precision: a variant named is none of them, and the pull to run names none
                fake.add("acme/Plain", "split/diffusion_models/tune.safetensors", fp8.content(), true);
                yield "tiny-distilled+acme/Plain:q8_0";
            }
            // repos of one part (#951 pass 9): taking the base's for it would leave nothing of the repo
            case "single-two-fit" -> {   // two diffusion models of one precision, both fitting: no variant tells them apart
                byte[] dm = gguf(Map.of(), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
                fake.add("acme/One", "split/diffusion_models/one-a-Q8_0.gguf", dm, true);
                fake.add("acme/One", "split/diffusion_models/one-b-Q8_0.gguf", another(dm, 1), true);
                yield "tiny-distilled+acme/One";
            }
            case "single-misfit" -> {   // one diffusion model, of another width
                fake.add("acme/One", "split/diffusion_models/one-Q8_0.gguf",
                        gguf(Map.of(), "blocks.0.w.weight", shape(8, 5), "blocks.0.w.bias", shape(8)), true);
                yield "tiny-distilled+acme/One";
            }
            case "single-vae-misfit" -> {   // one file in vae/ that fits neither VAE
                fake.add("acme/One", "split/vae/one-vae-bf16.safetensors", UPSCALER, true);
                yield "tiny-distilled+acme/One";
            }
            // several parts that don't load (#898): one pull, its --keep naming them all, settles every one
            case "parts-misfit" -> {   // a text encoder and an upscaler, each of another shape
                fake.add("acme/Enc", "split/diffusion_models/enc-Q8_0.gguf", q8.content(), true);
                fake.add("acme/Enc", "split/text_encoders/enc-encoder.safetensors", MISFIT_ENCODER, true);
                fake.add("acme/Enc", "split/latent_upscale_models/enc-up.safetensors", TEMPORAL, true);
                yield "tiny-distilled+acme/Enc";
            }
            case "vae-unfit-and-encoder" -> {   // diffusion models that fit, a text encoder of another shape, and a VAE
                // file in the folder both VAE roles share that fits neither
                byte[] tuned = gguf(Map.of("general.architecture", "ltxv"), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
                fake.add("acme/Lt", "split/diffusion_models/lt-Q4_K_M.gguf", tuned, true);
                fake.add("acme/Lt", "split/diffusion_models/lt-Q8_0.gguf", java.util.Arrays.copyOf(tuned, tuned.length + 1), true);
                fake.add("acme/Lt", "split/text_encoders/lt-encoder.safetensors", MISFIT_ENCODER, true);
                fake.add("acme/Lt", "split/vae/lt-vae.safetensors", safetensors("first_stage_model.conv.weight", "BF16", shape(4, 4)), true);
                yield "tiny-distilled+acme/Lt";
            }
            case "vae-unfit-none-fit" -> {   // a VAE file that fits neither VAE role, a text encoder of another shape, and
                // two upscalers neither of which fits
                up(false, TEMPORAL, another(TEMPORAL, 1));
                fake.add(UP, "split/text_encoders/up-encoder-bf16.safetensors", MISFIT_ENCODER, true);
                fake.add(UP, "split/vae/up-vae.safetensors", UPSCALER, true);
                yield "tiny-distilled+acme/Up";
            }
            case "parts-misfit-none-fit" -> {   // a text encoder of another shape, and two upscalers neither of which fits
                up(false, TEMPORAL, another(TEMPORAL, 1));
                fake.add(UP, "split/text_encoders/up-encoder-bf16.safetensors", MISFIT_ENCODER, true);
                yield "tiny-distilled+acme/Up";
            }
            case "two-parts", "two-parts-q8", "two-parts-shared" -> {
                // the diffusion model and the text encoder each in several precisions: q8_0 and q4_k_m (or fp8) against
                // fp8 and bf16, so no one variant (or only fp8) is both's
                byte[] dm = gguf(Map.of(), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
                fake.add("acme/Two", "split/diffusion_models/two-Q8_0.gguf", dm, true);
                fake.add("acme/Two", "split/diffusion_models/two-" + (shape.equals("two-parts-shared") ? "fp8" : "Q4_K_M") + ".gguf", dm, true);
                fake.add("acme/Two", "split/text_encoders/two-encoder-bf16.safetensors", ENCODER, true);
                fake.add("acme/Two", "split/text_encoders/two-encoder-fp8.safetensors", safetensors(
                        "model.embed_tokens.weight", "F8_E4M3", shape(32, 16),
                        "model.layers.0.mlp.weight", "F8_E4M3", shape(16, 16),
                        "model.layers.1.mlp.weight", "F8_E4M3", shape(16, 16)), true);
                yield shape.equals("two-parts-q8") ? "tiny-distilled+acme/Two:q8_0" : "tiny-distilled+acme/Two";
            }
            default -> throw new IllegalArgumentException(shape);
        };
    }

    /** {@link #everySuggestedCommandSettlesThePart}'s walk: how many of the commands followed from it resolve. */
    private int settle(FornaxHub hub, String ref, List<String> keep, java.util.Set<String> ran, int depth) throws Exception {
        // ran: the commands on the way here, which a refusal must never lead back to; one reached by two ways isn't a loop
        String command = ref + (keep.isEmpty() ? "" : " --keep " + String.join(",", keep));
        assertTrue(ran.add(command), "a refusal led back to " + command);
        try {
            assertTrue(depth < 4, "no end to the commands after " + command);
            String m;
            try {
                hub.fineTune(FineTuneRef.parse(ref), keep);
                return 1;
            } catch (IllegalArgumentException e) {
                m = e.getMessage();
            }
            return walk(hub, command, m, ran, depth);
        } finally {
            ran.remove(command);
        }
    }

    /** Each command refusal {@code m} of {@code command} suggests, followed by {@link #settle}. */
    private int walk(FornaxHub hub, String command, String m, java.util.Set<String> ran, int depth) throws Exception {
        List<String> suggested = m.lines().filter(l -> l.startsWith(FineTuneResolver.ARROW + "fornax pull "))
                .map(l -> l.substring((FineTuneResolver.ARROW + "fornax pull ").length())).toList();
        // nothing to run only where the refusal says why: the base's for every part would leave nothing of the repo
        if (suggested.isEmpty() && m.contains(" instead would leave nothing of ")) return 0;
        assertFalse(suggested.isEmpty(), command + " is refused with nothing to run:\n" + m);
        // a refusal's "  Variants: a, b", or a hint's "Its variants: a (22 GB), b (14 GB)"
        List<String> variants = m.lines().filter(l -> l.startsWith("  Variants: ") || l.startsWith("Its variants: ")).findFirst()
                .map(l -> java.util.Arrays.stream(l.substring(l.indexOf(": ") + 2).split(", "))
                        .map(v -> v.replaceAll(" \\(.*\\)$", "")).toList()).orElse(List.of());
        int settled = 0;
        for (String s : suggested) {
            String[] words = s.split(" --keep ");
            List<String> k = words.length > 1 ? List.of(words[1].split(",")) : List.of();
            if (!words[0].contains("<variant>")) { settled += settle(hub, words[0], k, ran, depth + 1); continue; }
            assertFalse(variants.isEmpty(), command + " asks for a variant and lists none:\n" + m);
            for (String v : variants) {
                // a variant listed is one of the repo's: else its pull would only be refused as none, then led on
                String ref = words[0].replace("<variant>", v);
                FineTunePlan.Refusal r = hub.planFineTune(FineTuneRef.parse(ref), k).refusal();
                assertFalse(r != null && r.reason().equals(FineTunePlan.Refusal.NO_VARIANT), command + " lists " + v
                        + ", which no part of the repo is:\n" + m);
                settled += settle(hub, ref, k, ran, depth + 1);
            }
        }
        return settled;
    }

    /** {@code b} with {@code n} bytes more past its header: the same header, another file. */
    private static byte[] another(byte[] b, int n) { return java.util.Arrays.copyOf(b, b.length + n); }

    /**
     * A repo whose only part is refused (two diffusion models of one precision that both fit, one that doesn't, a VAE
     * that fits neither VAE): taking the base's instead would leave nothing of the repo, which is refused as having no
     * part, so no such pull is suggested, and the refusal says why.
     */
    @Test void aPullThatWouldTakeTheBasesForEveryPartTheRepoHasIsNeverSuggested() throws Exception {
        fake.add("acme/Two", "split/diffusion_models/two-a-Q8_0.gguf", q8.content(), true);
        fake.add("acme/Two", "split/diffusion_models/two-b-Q8_0.gguf", another(q8.content(), 1), true);
        fake.add("acme/Misfit", "split/diffusion_models/misfit-Q8_0.gguf", badQ8.content(), true);
        fake.add("acme/Vae", "split/vae/odd-vae.safetensors", TEMPORAL, true);
        for (String repo : List.of("acme/Two", "acme/Misfit", "acme/Vae")) {
            FineTunePlan.Refusal r = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+" + repo), List.of()).refusal();
            assertNotNull(r, repo);
            for (String l : r.message().lines().filter(l -> l.startsWith(FineTuneResolver.ARROW)).toList()) {
                String[] words = l.substring((FineTuneResolver.ARROW + "fornax pull ").length()).split(" --keep ");
                FineTunePlan.Refusal next = hub(false).planFineTune(FineTuneRef.parse(words[0]),
                        words.length > 1 ? List.of(words[1].split(",")) : List.of()).refusal();
                assertFalse(next != null && next.reason().equals(FineTunePlan.Refusal.NO_PARTS), repo + " suggests " + l
                        + ", which leaves no part of it:\n" + r.message() + "\n" + next.message());
            }
            assertTrue(r.message().contains("would leave nothing of " + repo + " to run.\n"), r.message());
        }
        // the VAE kept already, the VAE that fits neither is still refused alone, its words naming only the audio VAE
        FineTunePlan.Refusal kept = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Vae"), List.of("vae")).refusal();
        assertEquals(FineTunePlan.Refusal.MISFIT, kept.reason());
        assertEquals(List.of(), kept.keep());
        assertTrue(kept.message().endsWith("Taking the base's audio VAE instead would leave nothing of acme/Vae to run.\n"
                + "Nothing was downloaded."), kept.message());
        assertNothingDownloaded();
    }

    @Test void ofTwoFilesOfAPartInOnePrecisionTheOneThatFitsTheBasesIsTaken() throws Exception {
        up(false, TEMPORAL, UPSCALER);
        for (String ref : List.of("tiny-distilled+acme/Up:q8_0", "tiny-distilled+acme/Up")) {
            FineTunePlan plan = hub(false).planFineTune(FineTuneRef.parse(ref), List.of());
            assertNull(plan.refusal(), ref);
            var up = plan.role("upscaler").orElseThrow();
            assertEquals("split/latent_upscale_models/up-b-x2-bf16.safetensors", up.chosen(), ref);
            assertEquals(List.of(false, true), up.choices().stream().map(FineTunePlan.Choice::fits).toList(), ref);
            assertEquals("split/latent_upscale_models/up-b-x2-bf16.safetensors",
                    hub(false).fineTune(FineTuneRef.parse(ref), List.of()).part("upscaler").orElseThrow().primary().file(), ref);
        }
        assertNothingDownloaded();
    }

    @Test void twoFilesOfAPartThatBothFitAreNamedWithTheirPrecisionAndThePullThatKeepsTheBases() throws Exception {
        up(false, UPSCALER, another(UPSCALER, 1));
        var e = assertThrows(IllegalArgumentException.class, () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Up:q8_0"), List.of()));
        assertEquals("acme/Up has 2 upscaler files, all bf16, and none is q8_0 alone:\n"
                + "  split/latent_upscale_models/up-a-x2-bf16.safetensors\n  split/latent_upscale_models/up-b-x2-bf16.safetensors\n"
                + "To use the base's upscaler instead (results may differ from the fine-tune as published):\n→ fornax pull tiny-distilled+acme/Up:q8_0 --keep upscaler\n"
                + "Nothing was downloaded.", e.getMessage());
        // with no variant named, naming one wouldn't settle it, so the refusal says so rather than to name one
        var none = assertThrows(IllegalArgumentException.class, () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Up"), List.of()));
        assertEquals("acme/Up has 2 upscaler files, all bf16, which no variant tells apart:\n"
                + "  split/latent_upscale_models/up-a-x2-bf16.safetensors\n  split/latent_upscale_models/up-b-x2-bf16.safetensors\n"
                + "To use the base's upscaler instead (results may differ from the fine-tune as published):\n→ fornax pull tiny-distilled+acme/Up --keep upscaler\n"
                + "Nothing was downloaded.", none.getMessage());
        // as it says, the base's is taken
        assertEquals(base.part("upscaler").orElseThrow(), hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Up:q8_0"),
                List.of("upscaler")).part("upscaler").orElseThrow());
        assertNothingDownloaded();
    }

    /** Files of one precision that none fits: the part doesn't fit, and the base's is offered; each choice says why. */
    @Test void twoFilesOfAPartThatNeitherFitsAreRefusedAsAMisfitEachSayingWhy() throws Exception {
        up(false, TEMPORAL, another(TEMPORAL, 1));
        FineTunePlan plan = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Up:q8_0"), List.of());
        assertEquals(FineTunePlan.Refusal.MISFIT, plan.refusal().reason());
        assertTrue(plan.refusal().message().contains(" doesn't fit in place of tiny-distilled's upscaler.\n"), plan.refusal().message());
        assertTrue(plan.refusal().message().contains("\n→ fornax pull tiny-distilled+acme/Up:q8_0 --keep upscaler\n"), plan.refusal().message());
        var up = plan.role("upscaler").orElseThrow();
        assertNull(up.chosen());
        assertEquals(List.of(false, false), up.choices().stream().map(FineTunePlan.Choice::fits).toList());
        assertNothingDownloaded();
    }

    @Test void aPartAVariantWouldSettleAndOneItWouldntAreEachSaidWithThePullForBoth() throws Exception {
        up(true, UPSCALER, another(UPSCALER, 1));
        String m = assertThrows(IllegalArgumentException.class,
                () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Up"), List.of())).getMessage();
        assertTrue(m.startsWith("acme/Up has its diffusion_model in several variants: name one.\nIts parts:"), m);
        assertTrue(m.contains("\nacme/Up has 2 upscaler files, all bf16, which no variant tells apart:\n"), m);
        assertTrue(m.endsWith("\n→ fornax pull tiny-distilled+acme/Up:<variant> --keep upscaler\nNothing was downloaded."), m);
        assertNothingDownloaded();
    }

    @Test void thePullsASeveralRefusalNamesKeepTheRolesAlreadyKept() throws Exception {
        String m = assertThrows(IllegalArgumentException.class,
                () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune"), List.of("vae"))).getMessage();
        assertTrue(m.contains("\n→ fornax pull tiny-distilled+acme/Tune:<variant> --keep vae\nNothing was downloaded."), m);
        up(true, UPSCALER, another(UPSCALER, 1));
        m = assertThrows(IllegalArgumentException.class,
                () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Up"), List.of("vae"))).getMessage();
        assertTrue(m.endsWith("\n→ fornax pull tiny-distilled+acme/Up:<variant> --keep vae,upscaler\nNothing was downloaded."), m);
        assertNothingDownloaded();
    }

    /**
     * A fine-tune's diffusion models in several precisions, two of them fp8 (fp8 and fp8_scaled), as a real repo ships
     * them: with no variant named, the refusal asks for one, and never offers the base's own diffusion model, which would
     * drop the fine-tune.
     */
    @Test void precisionsTwoFilesShareStillAskForAVariantNotForTheBasesPart() throws Exception {
        byte[] dm = gguf(Map.of(), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
        for (String f : List.of("mix-Q4_K_M.gguf", "mix-Q8_0.gguf", "mix-fp8.gguf", "mix-fp8_scaled.gguf"))
            fake.add("acme/Mix", "split/diffusion_models/" + f, dm, true);
        var e = assertThrows(IllegalArgumentException.class,
                () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Mix"), List.of()));
        String m = e.getMessage();
        assertTrue(m.startsWith("acme/Mix has its diffusion_model in several variants: name one."), m);
        assertTrue(m.contains("\n→ fornax pull tiny-distilled+acme/Mix:<variant>\n"), m);
        assertFalse(m.contains("--keep diffusion_model") || m.contains("which no variant tells apart"), m);
        assertNothingDownloaded();
        // a variant one file has settles it
        ModelSet q8 = hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Mix:q8_0"), List.of());
        assertEquals("split/diffusion_models/mix-Q8_0.gguf", q8.part("diffusion_model").orElseThrow().primary().file());
    }

    /**
     * fp8 is a word of fp8_scaled's name too, but as a variant it picks the fp8 file alone, and fp8_scaled is a variant
     * of its own: each the refusal lists settles the part, and none offers the base's diffusion model, which would drop
     * the fine-tune. Where no file is fp8 exactly, fp8 picks those with it in their names, and asks for one of theirs.
     */
    @Test void aVariantTwoPrecisionsShareAsksForOneThatTellsThemApartNotForTheBasesPart() throws Exception {
        byte[] dm = gguf(Map.of(), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
        for (String f : List.of("mix-Q8_0.gguf", "mix-fp8.gguf", "mix-fp8_scaled.gguf"))
            fake.add("acme/Mix", "split/diffusion_models/" + f, dm, true);
        String m = assertThrows(IllegalArgumentException.class,
                () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Mix"), List.of())).getMessage();
        assertTrue(m.contains("\n  Variants: q8_0, fp8, fp8_scaled\n→ fornax pull tiny-distilled+acme/Mix:<variant>\n"), m);
        assertFalse(m.contains("--keep"), m);
        // as listed, each settles it
        for (String v : List.of("q8_0", "fp8", "fp8_scaled"))
            assertEquals("split/diffusion_models/mix-" + (v.equals("q8_0") ? "Q8_0" : v) + ".gguf", hub(false)
                    .fineTune(FineTuneRef.parse("tiny-distilled+acme/Mix:" + v), List.of()).part("diffusion_model").orElseThrow().primary().file());
        // no file fp8 exactly: fp8 picks the two with it in their names, and asks for one of those
        byte[] dm2 = gguf(Map.of(), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
        for (String f : List.of("mix-fp8_e4m3fn.gguf", "mix-fp8_scaled.gguf"))
            fake.add("acme/Mix2", "split/diffusion_models/" + f, dm2, true);
        m = assertThrows(IllegalArgumentException.class,
                () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Mix2:fp8"), List.of())).getMessage();
        assertTrue(m.startsWith("acme/Mix2 has its diffusion_model in several variants, more than one of them fp8: name one."), m);
        assertFalse(m.contains("--keep"), m);
        assertNothingDownloaded();
    }

    /**
     * The diffusion model at q8_0 and q4_k_m, the text encoder at fp8 and bf16: no one variant settles both, so the
     * refusal names the diffusion model's and takes the base's text encoder, rather than a variant that unsettles the other.
     */
    @Test void partsInVariantsNoneOfWhichTheyShareNameTheFirstsAndTakeTheBasesOfTheRest() throws Exception {
        byte[] dm = gguf(Map.of(), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
        fake.add("acme/Two", "split/diffusion_models/two-Q8_0.gguf", dm, true);
        fake.add("acme/Two", "split/diffusion_models/two-Q4_K_M.gguf", dm, true);
        fake.add("acme/Two", "split/text_encoders/two-encoder-bf16.safetensors", ENCODER, true);
        fake.add("acme/Two", "split/text_encoders/two-encoder-fp8.safetensors", ENCODER, true);
        for (String ref : List.of("tiny-distilled+acme/Two", "tiny-distilled+acme/Two:q8_0", "tiny-distilled+acme/Two:iq2_xs")) {
            String m = assertThrows(IllegalArgumentException.class, () -> hub(false).fineTune(FineTuneRef.parse(ref), List.of())).getMessage();
            assertTrue(m.contains("\n  Variants: q4_k_m, q8_0\nNo one variant is its diffusion_model's and its llm's: name its diffusion_model's.\n"
                    + "To use the base's text encoder instead (results may differ from the fine-tune as published):\n→ fornax pull tiny-distilled+acme/Two:<variant> --keep llm\nNothing was downloaded."), m);
        }
        assertEquals("split/diffusion_models/two-Q4_K_M.gguf", hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Two:q4_k_m"),
                List.of("llm")).part("diffusion_model").orElseThrow().primary().file());
        assertNothingDownloaded();
    }

    @Test void aVariantNamedThatAPartHasntAsksForOneOfItsOwnNotForTheBasesPart() throws Exception {
        up(true, UPSCALER);   // the upscaler is bf16 alone; the diffusion model q8_0 and q4_k_m
        String m = assertThrows(IllegalArgumentException.class,
                () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Up:bf16"), List.of())).getMessage();
        assertTrue(m.startsWith("acme/Up has its diffusion_model in several variants, none of them bf16: name one.\nIts parts:"), m);
        assertTrue(m.endsWith("\n→ fornax pull tiny-distilled+acme/Up:<variant>\nNothing was downloaded."), m);
        assertFalse(m.contains("--keep"), m);
        assertNothingDownloaded();
    }

    @Test void aVariantNamedThatAPartHasntIsNotSettledByWhichOfItsPrecisionsFits() throws Exception {
        // the diffusion model at q8_0, which fits, and q4_k_m, which doesn't: bf16 names neither, so neither is taken
        fake.add(UP, "split/diffusion_models/up-Q8_0.gguf", q8.content(), true);
        fake.add(UP, "split/diffusion_models/up-Q4_K_M.gguf", badQ8.content(), true);
        fake.add(UP, "split/latent_upscale_models/up-x2-bf16.safetensors", UPSCALER, true);
        FineTunePlan plan = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Up:bf16"), List.of());
        assertEquals(FineTunePlan.Refusal.SEVERAL_VARIANTS, plan.refusal() == null ? null : plan.refusal().reason());
        assertTrue(plan.refusal().message().startsWith("acme/Up has its diffusion_model in several variants, none of them bf16"),
                plan.refusal().message());
        assertNull(plan.role("diffusion_model").orElseThrow().chosen());
        assertNothingDownloaded();
    }

    @Test void manyFilesOfAPartAreNotEachReadToChooseOne() throws Exception {
        byte[][] many = new byte[PartFiles.MAX_FITTING + 1][];
        for (int i = 0; i < many.length; i++) many[i] = another(UPSCALER, i);
        List<FakeHub.File> files = up(false, many);
        var e = assertThrows(IllegalArgumentException.class, () -> hub(false).fineTune(FineTuneRef.parse("tiny-distilled+acme/Up:q8_0"), List.of()));
        assertTrue(e.getMessage().startsWith("acme/Up has " + many.length + " upscaler files, all bf16"), e.getMessage());
        for (FakeHub.File f : files) assertEquals(0, fake.gets(f), f.path());
        assertNothingDownloaded();
    }

    @Test void aProjectorBesideATextEncoderIsNoTextEncoder() throws Exception {
        fake.add("acme/Enc", "split/diffusion_models/enc-Q8_0.gguf", q8.content(), true);
        fake.add("acme/Enc", "split/text_encoders/enc-fp8.safetensors", safetensors(
                "model.embed_tokens.weight", "F8_E4M3", shape(32, 16),
                "model.layers.0.mlp.weight", "F8_E4M3", shape(16, 16),
                "model.layers.1.mlp.weight", "F8_E4M3", shape(16, 16)), true);
        fake.add("acme/Enc", "split/text_encoders/mmproj-enc-F16.gguf", gguf(Map.of("general.architecture", "clip"), "v.w", shape(4, 4)), true);
        FineTunePlan plan = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Enc"), List.of());
        assertNull(plan.refusal(), () -> plan.refusal().message());
        var llm = plan.role("llm").orElseThrow();
        assertEquals("split/text_encoders/enc-fp8.safetensors", llm.chosen());
        assertEquals(List.of("split/text_encoders/enc-fp8.safetensors"), llm.choices().stream().map(FineTunePlan.Choice::file).toList());
        assertNothingDownloaded();
    }

    /**
     * A GGUF text encoder that names its tensors as the base's safetensors file does, not as llama.cpp does, and whose
     * metadata gives no shape (as some ComfyUI fine-tunes ship theirs) is held to the base's by the shape its tensors
     * give: one of the base's width and layers is the fine-tune's own, one of another is refused (#968).
     */
    @Test void aGgufTextEncoderNamedAsSafetensorsIsHeldToTheBaseByItsTensors() throws Exception {
        fake.add("acme/Enc", "split/diffusion_models/enc-Q8_0.gguf", q8.content(), true);
        fake.add("acme/Enc", "split/text_encoders/gguf/enc-Q8_0.gguf", gguf(Map.of("general.architecture", "gemma4"),
                "model.embed_tokens.weight", shape(32, 16),
                "model.layers.0.mlp.weight", shape(16, 16),
                "model.layers.1.mlp.weight", shape(16, 16)), true);
        FineTunePlan plan = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Enc:q8_0"), List.of());
        assertNull(plan.refusal(), () -> plan.refusal().message());
        assertEquals("split/text_encoders/gguf/enc-Q8_0.gguf", plan.role("llm").orElseThrow().chosen());

        fake.add("acme/Odd", "split/diffusion_models/odd-Q8_0.gguf", q8.content(), true);
        fake.add("acme/Odd", "split/text_encoders/gguf/odd-Q8_0.gguf", gguf(Map.of("general.architecture", "gemma4"),
                "model.embed_tokens.weight", shape(32, 16),
                "model.layers.0.mlp.weight", shape(16, 16),
                "model.layers.1.mlp.weight", shape(16, 16),
                "model.layers.2.mlp.weight", shape(16, 16)), true);
        FineTunePlan.Refusal r = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Odd:q8_0"), List.of()).refusal();
        assertEquals(FineTunePlan.Refusal.MISFIT, r.reason());
        assertEquals(List.of("llm"), r.keep());
        assertTrue(r.message().contains("it is a text encoder of 16 wide, 3 layers, and the base's is of 16 wide, 2 layers"), r.message());
        assertNothingDownloaded();
    }

    /**
     * An int8 file whose weights have no {@code .comfy_quant} config is refused, as stable-diffusion.cpp would read
     * them without their scales, though its names and shapes are the base's; with the config it is the fine-tune's own.
     */
    @Test void anInt8FileWithoutItsComfyQuantConfigIsRefused() throws Exception {
        fake.add("acme/Int", "split/diffusion_models/int-Q8_0.gguf", q8.content(), true);
        fake.add("acme/Int", "split/text_encoders/int-encoder-int8.safetensors", safetensors(
                "model.embed_tokens.weight", "I8", shape(32, 16),
                "model.embed_tokens.weight_scale", "F32", shape(1),
                "model.layers.0.mlp.weight", "I8", shape(16, 16),
                "model.layers.0.mlp.weight_scale", "F32", shape(1),
                "model.layers.1.mlp.weight", "I8", shape(16, 16),
                "model.layers.1.mlp.weight_scale", "F32", shape(1)), true);
        FineTunePlan.Refusal r = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Int:q8_0"), List.of()).refusal();
        assertEquals(FineTunePlan.Refusal.MISFIT, r.reason());
        assertEquals(List.of("llm"), r.keep());
        assertTrue(r.message().contains("its int8 weight model.embed_tokens.weight has no .comfy_quant config"), r.message());

        fake.add("acme/Conf", "split/diffusion_models/conf-Q8_0.gguf", q8.content(), true);
        fake.add("acme/Conf", "split/text_encoders/conf-encoder-int8.safetensors", safetensors(
                "model.embed_tokens.weight", "BF16", shape(32, 16),
                "model.layers.0.mlp.weight", "I8", shape(16, 16),
                "model.layers.0.mlp.weight_scale", "F32", shape(16, 1),
                "model.layers.0.mlp.comfy_quant", "U8", shape(24),
                "model.layers.1.mlp.weight", "I8", shape(16, 16),
                "model.layers.1.mlp.weight_scale", "F32", shape(16, 1),
                "model.layers.1.mlp.comfy_quant", "U8", shape(24)), true);
        FineTunePlan plan = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Conf:q8_0"), List.of());
        assertNull(plan.refusal(), () -> plan.refusal().message());
        assertEquals("split/text_encoders/conf-encoder-int8.safetensors", plan.role("llm").orElseThrow().chosen());
        assertNothingDownloaded();
    }

    /**
     * One int8 weight without its config among configured ones is refused, and the refusal names the first such weight
     * by name, not by the header's order, so it says the same whichever order the file lists them in.
     */
    @Test void anInt8FileMissingOneConfigIsRefusedNamingTheFirstByName() throws Exception {
        fake.add("acme/Mix", "split/diffusion_models/mix-Q8_0.gguf", q8.content(), true);
        fake.add("acme/Mix", "split/text_encoders/mix-encoder-int8.safetensors", safetensors(
                "model.embed_tokens.weight", "BF16", shape(32, 16),
                "model.layers.1.mlp.weight", "I8", shape(16, 16),
                "model.layers.1.mlp.weight_scale", "F32", shape(16, 1),
                "model.layers.0.mlp.weight", "I8", shape(16, 16),
                "model.layers.0.mlp.weight_scale", "F32", shape(16, 1),
                "model.layers.0.attn.weight", "I8", shape(16, 16),
                "model.layers.0.attn.weight_scale", "F32", shape(16, 1),
                "model.layers.0.attn.comfy_quant", "U8", shape(24)), true);
        FineTunePlan.Refusal r = hub(false).planFineTune(FineTuneRef.parse("tiny-distilled+acme/Mix:q8_0"), List.of()).refusal();
        assertEquals(FineTunePlan.Refusal.MISFIT, r.reason());
        assertEquals(List.of("llm"), r.keep());
        assertTrue(r.message().contains("its int8 weight model.layers.0.mlp.weight has no .comfy_quant config"), r.message());
        assertNothingDownloaded();
    }

    // ---- untrusted headers ----

    @Test void aShapeOfDimensionsThatArentCountsFitsNoBase() throws Exception {
        PartHeader gguf = PartHeader.of(GgufHeader.table(new java.io.ByteArrayInputStream(
                gguf(Map.of(), "w.weight", shape(32)))).orElseThrow());
        // the same count of values, from dimensions that aren't counts: negative, fractional, too big for a long
        PartHeader negative = PartHeader.safetensors(new java.io.ByteArrayInputStream(safetensors("w.weight", "BF16", shape(-4, -8))))
                .map(PartHeader::of).orElseThrow();
        assertTrue(negative.mismatch(gguf, false).orElseThrow().contains("w.weight is [-1, -1] in it"));
        PartHeader fractional = PartHeader.of(Map.<String, Object>of("w.weight", Map.of("dtype", "BF16", "shape", List.of(4.0, 8.0))));
        assertTrue(fractional.mismatch(gguf, false).isPresent());
        PartHeader huge = PartHeader.of(Map.<String, Object>of("w.weight", Map.of("dtype", "BF16", "shape", List.of(1e30, 2L))));
        assertTrue(huge.mismatch(gguf, false).isPresent());
        // the same tensors, of counts, fit
        PartHeader fits = PartHeader.of(Map.<String, Object>of("w.weight", Map.of("dtype", "BF16", "shape", List.of(4L, 8L))));
        assertTrue(fits.mismatch(gguf, false).isEmpty());
    }

    /** A hub whose catalogue is a set like {@link #base}, on {@code engine}, whose diffusion model's one tensor is {@code name}. */
    private FornaxHub longNames(String engine, String name) {
        fake.add("base/Long", "diffusion_models/long-bf16.safetensors",
                safetensors("model.diffusion_model." + name, "BF16", shape(8, 4)), true);
        ModelSet longBase = ModelSet.of("long-distilled", Kind.VIDEO, "Long", engine,
                Part.of("diffusion_model", "base/Long", "diffusion_models/long-bf16.safetensors"),
                Part.of("vae", BASE_REPO, "vae/video-vae.safetensors"))
                .withCapabilities(Capability.VIDEO);
        return FornaxHub.builder().cacheRoot(dir.resolve("hub")).home(dir.resolve("home")).endpoint(fake.endpoint())
                .token((String) null).modelFolders(ModelFolders.none()).reserveBytes(0).retryDelay(Duration.ofMillis(10))
                .catalogue(List.of(longBase)).offline(false).build();
    }

    @Test void aNameLongerThanGgmlsDefaultFitsAnEngineBuiltForLongerOnes() throws Exception {
        // LTX-2.5's longest, 78 bytes: past ggml's default of 64, within stable-diffusion.cpp's 160 (#930)
        String name = "video_embeddings_connector.transformer_1d_blocks.0.attn1.to_gate_logits.weight";
        assertTrue(name.length() >= 64 && name.length() < 160, name.length() + "");
        fake.add("acme/Long", "split/diffusion_models/long-Q8_0.gguf", gguf(Map.of(), name, shape(8, 4)), true);
        FineTunePlan plan = longNames("stable-diffusion.cpp", name).planFineTune(FineTuneRef.parse("long-distilled+acme/Long"), List.of());
        assertNull(plan.refusal(), () -> plan.refusal().message());
        assertEquals(true, plan.role("diffusion_model").orElseThrow().choices().get(0).fits());
        assertNothingDownloaded();
    }

    @Test void aNameTooLongForTheSetsEngineIsSaidSoNotCalledUnreadable() throws Exception {
        String name = "blocks." + "x".repeat(70) + ".weight";
        fake.add("acme/Long", "split/diffusion_models/long-Q8_0.gguf", gguf(Map.of(), name, shape(8, 4)), true);
        FineTunePlan plan = longNames("llama.cpp", name).planFineTune(FineTuneRef.parse("long-distilled+acme/Long"), List.of());
        assertEquals(FineTunePlan.Refusal.MISFIT, plan.refusal().reason());
        assertEquals("a tensor name of " + name.length() + " bytes, longer than llama.cpp takes (63 at most)",
                plan.role("diffusion_model").orElseThrow().choices().get(0).why());
        assertNothingDownloaded();
    }

    @Test void aNameTooLongForStableDiffusionCppIsSaidSo() throws Exception {
        String name = "blocks." + "x".repeat(160) + ".weight";
        fake.add("acme/Long", "split/diffusion_models/long-Q8_0.gguf", gguf(Map.of(), name, shape(8, 4)), true);
        FineTunePlan plan = longNames("stable-diffusion.cpp", name).planFineTune(FineTuneRef.parse("long-distilled+acme/Long"), List.of());
        assertEquals("a tensor name of " + name.length() + " bytes, longer than stable-diffusion.cpp takes (159 at most)",
                plan.role("diffusion_model").orElseThrow().choices().get(0).why());
    }

    @Test void aGgufTableOfTwoTensorsOfOneNameOrTooManyDimensionsIsNoHeader() {
        assertTrue(GgufHeader.table(new java.io.ByteArrayInputStream(gguf(Map.of(), "w", shape(4), "w", shape(8)))).isEmpty());
        assertTrue(GgufHeader.table(new java.io.ByteArrayInputStream(gguf(Map.of(), "w", shape(1, 1, 1, 1, 4)))).isEmpty());
        byte[] cut = gguf(Map.of(), "w", shape(4), "v", shape(8));
        assertTrue(GgufHeader.table(new java.io.ByteArrayInputStream(java.util.Arrays.copyOf(cut, 60))).isEmpty());
        assertEquals(2, GgufHeader.table(new java.io.ByteArrayInputStream(cut)).orElseThrow().shapes().size());
    }

    // ---- pinning and the manifest ----

    @Test void aDamagedOrHandEditedManifestIsPassedOverAndTheOthersAreStillFound() throws Exception {
        String commit = "0123456789abcdef0123456789abcdef01234567";
        ModelSet tuned = FineTunes.assemble(base, new FineTune(base.id(), TUNE, null, commit, "q8_0", List.of()),
                Map.of("diffusion_model", new Source(TUNE, "split/diffusion_models/t-Q8_0.gguf", commit)));
        FineTunes kept = new FineTunes(dir.resolve("sets"));
        kept.save(tuned, Map.of());
        Path good = kept.manifest(tuned.fineTune().reference());
        String json = Files.readString(good);
        // each names another reference (a revision), so none is the good one's file
        Files.writeString(kept.dir().resolve("garbage.json"), "{\"base\": [[[");
        Files.writeString(kept.dir().resolve("dots.json"), json.replace("\"revision\": null", "\"revision\": \"v1\"")
                .replace("split/diffusion_models/t-Q8_0.gguf", "../../../etc/passwd"));
        Files.writeString(kept.dir().resolve("absolute.json"), json.replace("\"revision\": null", "\"revision\": \"v2\"")
                .replace("split/diffusion_models/t-Q8_0.gguf", "/etc/passwd"));
        Files.writeString(kept.dir().resolve("control.json"), json.replace("\"revision\": null", "\"revision\": \"v3\"")
                .replace("split/diffusion_models/t-Q8_0.gguf", "split/\\u001b[2Jt.gguf"));
        Files.writeString(kept.dir().resolve("commit.json"), json.replace("\"revision\": null", "\"revision\": \"v4\"")
                .replace("\"commit\": \"" + commit, "\"commit\": \"../" + commit));
        Files.writeString(kept.dir().resolve("sha.json"), json.replace("\"revision\": null", "\"revision\": \"v5\"")
                .replace("\"sha256\": null", "\"sha256\": \"../x\""));
        Files.writeString(kept.dir().resolve("revision.json"), json.replace("\"revision\": null", "\"revision\": \"v\\u0007\""));
        assertEquals(List.of(tuned), kept.saved(List.of(base)));
        assertEquals(tuned, kept.saved(tuned.id(), List.of(base)).orElseThrow());
    }

    @Test void aManifestOfAnEarlierBaseTakesThePartsTheBaseGainedSinceFromTheBase() throws Exception {
        // kept when the base had no upscaler; a later release's base has one: the fine-tune has none of its own, so the base's
        String commit = "0123456789abcdef0123456789abcdef01234567";
        ModelSet earlier = ModelSet.of(base.id(), Kind.VIDEO, base.title(), base.engine(),
                base.parts().stream().filter(p -> !p.role().equals("upscaler")).toArray(Part[]::new));
        FineTune ft = new FineTune(base.id(), TUNE, null, commit, "q8_0", List.of());
        Map<String, Source> own = Map.of("diffusion_model", new Source(TUNE, "split/diffusion_models/t-Q8_0.gguf", commit));
        FineTunes kept = new FineTunes(dir.resolve("sets"));
        kept.save(FineTunes.assemble(earlier, ft, own), Map.of());
        ModelSet now = kept.saved(ft.reference().toString(), List.of(base)).orElseThrow();
        assertEquals(FineTunes.assemble(base, ft, own), now);
        assertEquals(base.part("upscaler").orElseThrow(), now.part("upscaler").orElseThrow());
    }


    @Test void aPullPinsTheSetAndKeepsItSoItsReferenceNamesItOffline() throws Exception {
        FornaxHub hub = hub(false);
        Map<String, Path> files = hub.fetch("tiny-distilled+acme/Tune:q8_0", PullListener.NONE);
        assertArrayEquals(q8.content(), Files.readAllBytes(files.get("diffusion_model")));
        assertArrayEquals(UPSCALER, Files.readAllBytes(files.get("upscaler")));

        Path manifest;
        try (Stream<Path> l = Files.list(dir.resolve("home/sets"))) { manifest = l.filter(f -> f.toString().endsWith(".json")).findFirst().orElseThrow(); }
        Object json = Json.parse(Files.readString(manifest));
        String commit = FakeHub.commit(TUNE);
        assertEquals("tiny-distilled+acme/Tune:q8_0", Json.get(json, "reference"));
        assertEquals("tiny-distilled", Json.get(json, "base"));
        assertEquals(TUNE, Json.get(json, "repo"));
        assertEquals(commit, Json.get(json, "commit"));
        assertEquals("q8_0", Json.get(json, "variant"));
        assertEquals(List.of(), Json.get(json, "kept"));
        assertEquals(Map.of("repo", TUNE, "path", q8.path(), "revision", commit, "sha256", q8.etag()),
                Json.get(json, "parts", "diffusion_model"));
        assertEquals(BASE_REPO, Json.get(json, "parts", "upscaler", "repo"));

        // offline, a new hub finds it by its reference, alone: a listing, the files, and a fetch with no request
        int listings = fake.listings.size();
        FornaxHub offline = hub(true);
        ModelSet saved = offline.named("tiny-distilled+acme/Tune:Q8_0").orElseThrow();
        assertEquals("Tiny Video 1B distilled, acme/Tune Q8_0 (fine-tune)", saved.title());
        assertTrue(saved.part("diffusion_model").orElseThrow().primary().pinned());
        assertEquals(base.part("upscaler").orElseThrow(), saved.part("upscaler").orElseThrow());
        assertEquals(List.of(saved), offline.savedSets());
        assertTrue(offline.status(saved).available());
        assertEquals(files, offline.fetch("tiny-distilled+acme/Tune:q8_0", PullListener.NONE));
        assertEquals(listings, fake.listings.size());

        // rm: its files go, the base's it uses too (the base has none of its own here), and so does its manifest
        offline.evict(saved);
        assertTrue(offline.named("tiny-distilled+acme/Tune:q8_0").isEmpty());
        assertTrue(offline.savedSets().isEmpty());
        assertFalse(Files.exists(files.get("diffusion_model")));
    }

    @Test void aServersDownloadTakesAFineTuneNotYetPulledByItsReference() throws Exception {
        // what POST /v1/models/{id}/download asks: the set fornax pull would pull, assembled and checked, nothing downloaded
        var models = new org.fornax4j.LocalModels(hub(false), new org.fornax4j.ModelPool(1L << 30, null), List.of(), true,
                Map.of(), Map.of(), PullListener.NONE, s -> {}, org.fornax4j.LocalModels.Wording.IN_PROCESS);
        ModelSet set = models.downloadable("tiny-distilled+acme/Tune:Q8_0");
        assertEquals("tiny-distilled+acme/Tune:q8_0", set.id());
        assertEquals(q8.path(), set.part("diffusion_model").orElseThrow().primary().file());
        assertNothingDownloaded();
        // several variants and none named: refused, listing them, as fornax pull refuses
        var e = assertThrows(IllegalArgumentException.class, () -> models.downloadable("tiny-distilled+acme/Tune"));
        assertTrue(e.getMessage().contains("q4_k_m"), e.getMessage());
        assertThrows(org.fornax4j.UnknownModelException.class, () -> models.downloadable("tiny-distilled+acme/Missing:q8_0"));
    }

    /** A short name: made from the repo's, as a name may be; a pull's later save keeps it; another revision is numbered. */
    @Test void aFineTuneIsNamedFromItsRepoAndKeepsItsName() throws Exception {
        java.util.function.Function<String, String> derived = repo -> FineTunes.derived(
                new ModelSet.FineTune("tiny-distilled", repo, null, "0".repeat(40), null, List.of()));
        assertEquals("ltx-2.5_fine-tune", derived.apply("Some-Org/LTX 2.5_Fine+Tune"));
        assertEquals("fine-tune", derived.apply("acme/---"));
        assertEquals(64, derived.apply("acme/" + "x".repeat(90)).length());

        FornaxHub hub = hub(false);
        hub.fetch("tiny-distilled+acme/Tune:q8_0", PullListener.NONE);   // a run keeps it, unnamed
        ModelSet q8 = hub.named("tiny-distilled+acme/Tune:q8_0").orElseThrow();
        assertTrue(hub.fineTuneName(q8).isEmpty());
        assertEquals("tune", hub.nameFineTune(q8, null));
        assertEquals("tune", hub.nameFineTune(q8, null), "the name it has");
        hub.pull(q8, PullListener.NONE);   // saved again: the name stays
        assertEquals(java.util.Optional.of("tune"), hub.fineTuneName(q8));
        assertEquals(q8.id(), hub.named("TUNE").orElseThrow().id());

        // another set of the same repo (another revision): named with its variant
        ModelSet atMain = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune@main:q8_0"), List.of());
        hub.pull(atMain, PullListener.NONE);
        assertEquals("tune-q8_0", hub.nameFineTune(atMain, null));
        ModelSet q4 = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune@main:q4_k_m"), List.of());
        hub.pull(q4, PullListener.NONE);
        assertEquals("tune-q4_k_m", hub.nameFineTune(q4, null));

        // asked names: refused for the shape, the catalogue's, another's; never one that isn't kept
        assertThrows(IllegalArgumentException.class, () -> hub.nameFineTune(q4, "tune"));
        assertThrows(IllegalArgumentException.class, () -> hub.nameFineTune(q4, "tiny-distilled"));
        assertThrows(IllegalArgumentException.class, () -> hub.nameFineTune(q4, "a/b"));
        assertNull(hub.fineTuneNameRefusal("tune", FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0")), "its own");
        ModelSet notKept = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:fp8_e4m3fn"), List.of());
        assertThrows(java.io.IOException.class, () -> hub.nameFineTune(notKept, "fp"));
        ModelSet base = hub.named("tiny-distilled").orElseThrow();   // a catalogue set has no short name to give
        assertThrows(IllegalArgumentException.class, () -> hub.nameFineTune(base, null));
        assertTrue(hub.fineTuneName(base).isEmpty());

        // evicted, its name goes with it
        hub.evict(q8);
        assertTrue(hub.named("tune").isEmpty());
    }

    /** Its name and its name with the variant both another's: numbered. */
    @Test void aFineTuneWhoseNameAndVariantAreTakenIsNumbered() throws Exception {
        FornaxHub hub = hub(false);
        ModelSet q8 = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of());
        hub.pull(q8, PullListener.NONE);
        assertEquals("tune", hub.nameFineTune(q8, null));
        ModelSet q4 = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q4_k_m"), List.of());
        hub.pull(q4, PullListener.NONE);
        assertEquals("tune-q8_0", hub.nameFineTune(q4, "tune-q8_0"));
        ModelSet atMain = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune@main:q8_0"), List.of());
        hub.pull(atMain, PullListener.NONE);
        assertEquals("tune-q8_0-2", hub.nameFineTune(atMain, null));
        assertEquals(atMain.id(), hub.named("tune-q8_0-2").orElseThrow().id());
    }

    /** A set named already needs nothing written, so a home that can't be written still says its name. */
    @Test void aNamedFineTuneIsNamedAgainInAHomeThatCantBeWritten() throws Exception {
        FornaxHub hub = hub(false);
        ModelSet q8 = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of());
        hub.pull(q8, PullListener.NONE);
        assertEquals("tune", hub.nameFineTune(q8, null));
        Path sets = hub.setsFolder();
        Files.delete(sets.resolve(".names.lock"));
        assertTrue(sets.toFile().setWritable(false));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(sets), "a user who can write anywhere");
            assertEquals("tune", hub.nameFineTune(q8, null));
            assertEquals("tune", hub.nameFineTune(q8, "tune"));
        } finally {
            sets.toFile().setWritable(true);
        }
    }

    /** A name made unique stays a name: 64 at most with its suffix, from a letter or digit, a --variant's space a '-'. */
    @Test void aNameMadeUniqueStaysAName() {
        String long64 = "x".repeat(64);
        String n = FineTunes.unique(long64, "q8_0", "r", Map.of(long64, "other"), List.of(base));
        assertEquals("x".repeat(59) + "-q8_0", n);
        String dots = "a" + ".".repeat(63);
        n = FineTunes.unique(dots, "q8_0", "r", Map.of(dots, "other"), List.of(base));
        assertTrue(FineTunes.NAME.matcher(n).matches(), n);
        assertEquals("tune-v-2", FineTunes.unique("tune", "V 2", "r", Map.of("tune", "other"), List.of(base)));
    }

    /** No name names nothing, as before names were looked up in the manifests. */
    @Test void noNameNamesNoFineTune() {
        assertTrue(new FineTunes(dir.resolve("sets")).saved(null, List.of(base)).isEmpty());
        assertTrue(ModelCatalog.byName(null).isEmpty());
    }

    /** A manifest an older Fornax4j wrote has no name, and one whose name is no name's shape names nothing: named afresh. */
    @Test void aManifestWithNoNameOrABadOneIsNamedAfresh() throws Exception {
        FornaxHub hub = hub(false);
        ModelSet q8 = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of());
        hub.pull(q8, PullListener.NONE);
        Path manifest = new FineTunes(hub.setsFolder()).manifest(q8.fineTune().reference());
        String unnamed = Files.readString(manifest);
        assertFalse(unnamed.contains("\"name\""), unnamed);   // as an older Fornax4j wrote it
        assertTrue(hub.fineTuneName(q8).isEmpty());
        assertTrue(hub.named("tune").isEmpty());
        for (String bad : List.of("\"Tune Den\"", "\"a/b\"", "42", "null")) {
            Files.writeString(manifest, unnamed.replaceFirst("\\{\n", "{\n  \"name\": " + bad + ",\n"));
            assertEquals(q8.id(), hub.named(q8.id()).orElseThrow().id(), bad + ": still the set by its reference");
            assertTrue(hub.fineTuneName(q8).isEmpty(), bad);
            assertTrue(hub.named("tune den").isEmpty() && hub.named("a/b").isEmpty() && hub.named("42").isEmpty(), bad);
            assertEquals("tune", hub.nameFineTune(q8, null), bad);
            assertEquals(q8.id(), hub.named("tune").orElseThrow().id(), bad);
        }
    }

    /**
     * Two manifests claiming one name (written by hand, or by an older race): the first in order has it, in a lookup, in
     * what the set's name is said to be (a listing's, rm's) and in what a name is refused for; the other is named anew.
     */
    @Test void aNameTwoManifestsClaimIsTheFirstsAlone() throws Exception {
        FornaxHub hub = hub(false);
        ModelSet q4 = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q4_k_m"), List.of());
        ModelSet q8 = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of());
        hub.pull(q4, PullListener.NONE);
        hub.pull(q8, PullListener.NONE);
        assertEquals("tune", hub.nameFineTune(q4, null));
        Path manifest = new FineTunes(hub.setsFolder()).manifest(q8.fineTune().reference());
        Files.writeString(manifest, Files.readString(manifest).replaceFirst("\\{\n", "{\n  \"name\": \"tune\",\n"));

        assertEquals(q4.id(), hub.named("tune").orElseThrow().id());
        assertEquals(java.util.Optional.of("tune"), hub.fineTuneName(q4));
        assertTrue(hub.fineTuneName(q8).isEmpty(), "not the name of the set it doesn't find");
        assertThrows(IllegalArgumentException.class, () -> hub.nameFineTune(q8, "tune"));
        assertEquals("tune-q8_0", hub.nameFineTune(q8, null));
        assertEquals(q8.id(), hub.named("tune-q8_0").orElseThrow().id());
        assertEquals(q4.id(), hub.named("tune").orElseThrow().id());
    }

    /**
     * A manifest no set can be read from (its base gone from the catalogue, say) holds no name: what no lookup, listing
     * or rm can find doesn't keep a name from another set.
     */
    @Test void aManifestNoSetIsReadFromHoldsNoName() throws Exception {
        FornaxHub hub = hub(false);
        ModelSet q4 = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q4_k_m"), List.of());
        ModelSet q8 = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q8_0"), List.of());
        hub.pull(q4, PullListener.NONE);
        hub.pull(q8, PullListener.NONE);
        assertEquals("tune", hub.nameFineTune(q4, null));
        Path manifest = new FineTunes(hub.setsFolder()).manifest(q4.fineTune().reference());
        Files.writeString(manifest, Files.readString(manifest).replace("\"base\": \"tiny-distilled\"", "\"base\": \"gone\""));

        assertTrue(hub.named("tune").isEmpty());
        assertNull(hub.fineTuneNameRefusal("tune", q8.fineTune().reference()));
        assertEquals("tune", hub.nameFineTune(q8, null));
        assertEquals(q8.id(), hub.named("tune").orElseThrow().id());
    }

    /**
     * The one rule for who a short name names, held over every shape of manifests a home can have (a name claimed
     * twice, claimed by one no set is read from, malformed, a catalogue set's, missing): each set listed has at most one
     * name; the name a set is listed with finds that set and no other; every name a lookup finds is the one its set is
     * listed with; and naming any set gives a name that finds it.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"plain", "claimed-twice", "claimed-by-unreadable", "malformed",
            "a-catalogue-name", "none"})
    void aNameNamesTheSetItIsListedWithAndNoOther(String shape) throws Exception {
        FornaxHub hub = hub(false);
        List<ModelSet> sets = new java.util.ArrayList<>();
        for (String v : List.of("q4_k_m", "q8_0", "fp8_e4m3fn")) {
            ModelSet m = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:" + v), List.of());
            hub.pull(m, PullListener.NONE);
            sets.add(m);
        }
        FineTunes kept = new FineTunes(hub.setsFolder());
        java.util.function.BiConsumer<ModelSet, String> claim = (m, json) -> {
            try {
                Path f = kept.manifest(m.fineTune().reference());
                Files.writeString(f, Files.readString(f).replaceFirst("\\{\n", "{\n  \"name\": " + json + ",\n"));
            } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        };
        switch (shape) {
            case "plain" -> { for (ModelSet m : sets) hub.nameFineTune(m, null); }
            case "claimed-twice" -> { claim.accept(sets.get(0), "\"tune\""); claim.accept(sets.get(1), "\"tune\""); }
            case "claimed-by-unreadable" -> {
                claim.accept(sets.get(0), "\"tune\"");
                Path f = kept.manifest(sets.get(0).fineTune().reference());
                Files.writeString(f, Files.readString(f).replace("\"base\": \"tiny-distilled\"", "\"base\": \"gone\""));
                claim.accept(sets.get(1), "\"tune\"");
            }
            case "malformed" -> { claim.accept(sets.get(0), "\"Tune Den\""); claim.accept(sets.get(1), "42"); }
            // a catalogue set's name (given by hand, or a set a later release added): the catalogue's set has it
            case "a-catalogue-name" -> claim.accept(sets.get(0), "\"tiny-distilled\"");
            default -> { }
        }
        java.util.function.Consumer<String> holds = when -> {
            Map<String, String> listed = new java.util.HashMap<>();
            for (ModelSet m : hub.savedSets()) {
                java.util.Optional<String> n = hub.fineTuneName(m);
                if (n.isEmpty()) continue;
                assertNull(listed.put(n.get(), m.id()), when + ": " + n.get() + " is listed with two sets");
                assertEquals(m.id(), hub.named(n.get()).orElseThrow().id(), when + ": " + n.get());
            }
            for (String n : List.of("tune", "tune-q4_k_m", "tune-q8_0", "tune-fp8_e4m3fn", "tune-den"))
                hub.named(n).ifPresent(m -> assertEquals(m.id(), listed.get(n), when + ": " + n + " finds " + m.id() + " but isn't listed with it"));
        };
        holds.accept(shape);
        for (ModelSet m : sets) {
            if (hub.named(m.id()).isEmpty()) continue;   // its manifest no longer reads as a set: pulled again first
            String n = hub.nameFineTune(m, null);
            assertEquals(m.id(), hub.named(n).orElseThrow().id(), shape + ": naming " + m.id());
        }
        holds.accept(shape + ", each named");
    }

    @Test void evictingTheBaseKeepsWhatAFineTuneOnDiskUses() throws Exception {
        FornaxHub hub = hub(false);
        hub.pull(base, PullListener.NONE);
        Map<String, Path> tune = hub.fetch("tiny-distilled+acme/Tune:q8_0", PullListener.NONE);
        var plan = hub.planEviction(base);
        assertTrue(plan.kept().contains(base.part("upscaler").orElseThrow()), plan.kept().toString());
        hub.evict(base);
        assertTrue(Files.exists(tune.get("upscaler")));
        assertTrue(hub.status(hub.named("tiny-distilled+acme/Tune:q8_0").orElseThrow()).available());
    }

    @Test void evictingOneFineTuneKeepsWhatAnotherOnDiskUses() throws Exception {
        FornaxHub hub = hub(false);
        Map<String, Path> q8Files = hub.fetch("tiny-distilled+acme/Tune:q8_0", PullListener.NONE);
        Map<String, Path> q4Files = hub.fetch("tiny-distilled+acme/Tune:q4_k_m", PullListener.NONE);
        assertEquals(q8Files.get("vae"), q4Files.get("vae"));   // one repo's VAE, text encoder: the two share them
        ModelSet q8set = hub.named("tiny-distilled+acme/Tune:q8_0").orElseThrow();
        assertTrue(hub.planEviction(q8set).breaks().isEmpty());
        hub.evict(q8set);
        assertFalse(Files.exists(q8Files.get("diffusion_model")));
        assertTrue(hub.status(hub.named("tiny-distilled+acme/Tune:q4_k_m").orElseThrow()).available());
        assertEquals(List.of("tiny-distilled+acme/Tune:q4_k_m"), hub.savedSets().stream().map(ModelSet::id).toList());
    }

    @Test void aPullThatFailsPartWayKeepsNoSet() throws Exception {
        // the header reads whole, so the set is assembled; its download is corrupt, past the header
        byte[] tuned = gguf(Map.of(), "blocks.0.w.weight", shape(8, 4), "blocks.0.w.bias", shape(8));
        fake.corrupt(fake.add("acme/Broken", "split/diffusion_models/broken-Q8_0.gguf", java.util.Arrays.copyOf(tuned, tuned.length * 4), true));
        fake.add("acme/Broken", "split/vae/broken-vae.safetensors", VIDEO_VAE, true);
        FornaxHub hub = hub(false);
        assertThrows(java.io.IOException.class, () -> hub.fetch("tiny-distilled+acme/Broken", PullListener.NONE));
        assertTrue(hub.savedSets().isEmpty());
        assertTrue(hub.named("tiny-distilled+acme/Broken").isEmpty());
    }

    @Test void aPullThatCantSaveItsSetSaysWhereAndARunOfAKeptOneNeedsNoWrite() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "permissions apply on POSIX file systems");
        FornaxHub hub = hub(false);
        Map<String, Path> q8Files = hub.fetch("tiny-distilled+acme/Tune:q8_0", PullListener.NONE);
        Path sets = dir.resolve("home/sets");
        var perms = Files.getPosixFilePermissions(sets);
        Files.setPosixFilePermissions(sets, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(sets), "running as root");
            // a pull that can't keep its set fails, saying where, though its files are downloaded
            ModelSet q4set = hub.fineTune(FineTuneRef.parse("tiny-distilled+acme/Tune:q4_k_m"), List.of());
            var e = assertThrows(HubException.class, () -> hub.pull(q4set, PullListener.NONE));
            assertEquals(HubException.Reason.CACHE_NOT_WRITABLE, e.reason());
            assertTrue(e.getMessage().startsWith("tiny-distilled+acme/Tune:q4_k_m couldn't be saved under " + sets + " ("),
                    e.getMessage());
            assertTrue(hub.named("tiny-distilled+acme/Tune:q4_k_m").isEmpty());
            // a kept one runs, online or not: its manifest is as it would be written, so nothing is written
            assertEquals(q8Files, hub.fetch("tiny-distilled+acme/Tune:q8_0", PullListener.NONE));
            assertEquals(q8Files, hub(true).fetch("tiny-distilled+acme/Tune:q8_0", PullListener.NONE));
            assertEquals(q8Files, hub.pull(hub.named("tiny-distilled+acme/Tune:q8_0").orElseThrow(), PullListener.NONE));
            // and one whose files are all here, unkept, runs as assembled (the write that fails is only logged)
            assertTrue(hub.status(hub.set("tiny-distilled+acme/Tune:q4_k_m").orElseThrow()).available());
            assertEquals(q4set.parts().size(), hub.fetch("tiny-distilled+acme/Tune:q4_k_m", PullListener.NONE).size());
            assertEquals(List.of("tiny-distilled+acme/Tune:q8_0"), hub.savedSets().stream().map(ModelSet::id).toList());
        } finally {
            Files.setPosixFilePermissions(sets, perms);
        }
    }

    @Test void twoPullsOfOneReferenceAtOnceEachKeepAWholeManifest() throws Exception {
        String commit = "0123456789abcdef0123456789abcdef01234567";
        ModelSet tuned = FineTunes.assemble(base, new FineTune(base.id(), TUNE, null, commit, "q8_0", List.of("llm")),
                Map.of("diffusion_model", new Source(TUNE, "split/diffusion_models/t-Q8_0.gguf", commit)));
        FineTunes kept = new FineTunes(dir.resolve("sets"));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<?>> saves = new java.util.ArrayList<>();
            for (int i = 0; i < 200; i++) saves.add(pool.submit(() -> { kept.save(tuned, Map.of()); return null; }));
            for (var f : saves) f.get();   // none failed: no save moved another's half-written file, or found it gone
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of(tuned), kept.saved(List.of(base)));
        try (Stream<Path> l = Files.list(kept.dir())) {   // the manifest, and the names' lock its writers took
            assertEquals(List.of(".names.lock", kept.manifest(tuned.fineTune().reference()).getFileName().toString()),
                    l.map(f -> f.getFileName().toString()).sorted().toList(), "no temporary file is left");
        }
        // a missing part's message names the pull that brings the set back as it was kept
        var e = assertThrows(IllegalStateException.class, () -> hub(true).require(tuned));
        assertTrue(e.getMessage().contains("`fornax pull tiny-distilled+acme/Tune:q8_0 --keep llm`"), e.getMessage());
    }

    // ---- base behaviour ----

    @Test void aFineTuneBehavesAsItsBaseWhereverTheCatalogueKeysOnASet() {
        ModelSet turbo = ModelCatalog.require("z-image-turbo"), klein = ModelCatalog.require("flux3-klein");
        String commit = "0123456789abcdef0123456789abcdef01234567";
        ModelSet tunedTurbo = FineTunes.assemble(turbo, new FineTune(turbo.id(), TUNE, null, commit, "q8_0", List.of()),
                Map.of("diffusion_model", new Source(TUNE, "split/diffusion_models/t-Q8_0.gguf", commit)));
        ModelSet tunedKlein = FineTunes.assemble(klein, new FineTune(klein.id(), TUNE, null, commit, null, List.of()),
                Map.of("diffusion_model", new Source(TUNE, "t.gguf", commit)));
        assertSame(turbo, ModelCatalog.base(tunedTurbo));
        assertEquals(8, ModelCatalog.imageSteps(tunedTurbo));
        assertEquals(1.0, ModelCatalog.imageCfg(tunedTurbo));
        assertEquals(16, ModelCatalog.imageSteps(tunedKlein));
        assertEquals(10, ModelCatalog.maxRefImages(tunedKlein));
        assertEquals(ModelCatalog.textEncoderShape(turbo), ModelCatalog.textEncoderShape(tunedTurbo));
        assertEquals(ModelCatalog.declared(turbo), ModelCatalog.declared(tunedTurbo));
        assertFalse(ModelCatalog.declared(tunedTurbo).isEmpty());
        // a set of the same id that is no fine-tune is itself, as before
        ModelSet impostor = ModelSet.of("z-image-turbo", Kind.IMAGE, "x", "stable-diffusion.cpp", turbo.parts().get(0));
        assertSame(impostor, ModelCatalog.base(impostor));
        assertEquals(Set.of(), ModelCatalog.declared(impostor));
    }

    // ---- browsing the Hub for a set's fine-tunes ----

    @Test void aSetsFineTunesAreAskedOfTheHubByItsDiffusionModelsRepoLorasAndItsOwnReposPassedOver() throws Exception {
        fake.searchAnswer = "[{\"id\":\"acme/Tune\",\"downloads\":9,\"likes\":1,\"gated\":false},"
                + "{\"id\":\"acme/style-lora\",\"downloads\":8,\"tags\":[\"base_model:adapter:" + BASE_REPO + "\"]},"
                + "{\"id\":\"" + BASE_REPO.toUpperCase(java.util.Locale.ROOT) + "\",\"downloads\":7},"
                + "{\"id\":\"acme/Other\",\"downloads\":6,\"gated\":\"auto\",\"cardData\":{\"license\":\"mit\"}}]";
        var found = hub(false).fineTunesOf("tiny-distilled", "tune", 5);
        assertEquals(List.of("acme/Tune", "acme/Other"), found.stream().map(RepoIndex.Derived::repo).toList());
        assertTrue(found.get(1).gated());
        assertEquals("mit", found.get(1).license());
        assertTrue(fake.searches.get(0).contains("filter=base_model:" + BASE_REPO), fake.searches.get(0));
        assertTrue(fake.searches.get(0).contains("search=tune"), fake.searches.get(0));
        assertEquals(1, hub(false).fineTunesOf("tiny-distilled", null, 1).size());
    }

    @Test void onlyACatalogueSetThatTakesAFineTunesPartsIsBrowsed() {
        var none = assertThrows(IllegalArgumentException.class, () -> hub(false).fineTunesOf("no-such-set", null, 5));
        assertTrue(none.getMessage().contains("tiny-distilled"), none.getMessage());
        assertTrue(fake.searches.isEmpty());
        assertEquals(HubException.Reason.OFFLINE,
                assertThrows(HubException.class, () -> hub(true).fineTunesOf("tiny-distilled", null, 5)).reason());
    }

    @Test void theCataloguesLookupFindsAKeptFineTuneByItsReference() throws Exception {
        ModelSet turbo = ModelCatalog.require("z-image-turbo");
        String commit = "0123456789abcdef0123456789abcdef01234567";
        ModelSet tuned = FineTunes.assemble(turbo, new FineTune(turbo.id(), TUNE, null, commit, "q8_0", List.of()),
                Map.of("diffusion_model", new Source(TUNE, "split/diffusion_models/t-Q8_0.gguf", commit, "a".repeat(64))));
        String before = System.getProperty(FornaxHome.PROPERTY);
        System.setProperty(FornaxHome.PROPERTY, dir.resolve("home").toString());
        try {
            assertTrue(ModelCatalog.byName("image:z-image-turbo+acme/Tune:q8_0").isEmpty());
            new FineTunes(FornaxHome.sets()).save(tuned, Map.of());
            // by its reference, the base by id or alias, the variant in any case
            assertEquals(tuned, ModelCatalog.byName("z-image-turbo+acme/Tune:Q8_0").orElseThrow());
            assertEquals(tuned, ModelCatalog.byName("image:z-image-turbo+acme/Tune:q8_0").orElseThrow());
            assertTrue(ModelCatalog.byName("z-image-turbo+acme/Tune:fp8").isEmpty());
            assertEquals(tuned, ModelCatalog.withSaved().get(ModelCatalog.withSaved().size() - 1));
            assertEquals(ModelCatalog.all().size() + 1, ModelCatalog.withSaved().size());
        } finally {
            if (before == null) System.clearProperty(FornaxHome.PROPERTY); else System.setProperty(FornaxHome.PROPERTY, before);
        }
    }

    @Test void fornaxHomeIsTheInstallersFolder() {
        Map<String, String> env = new java.util.HashMap<>();
        assertEquals(Path.of("/home/u/.local/share/fornax"), FornaxHome.root(null, env::get, "/home/u"));
        env.put("XDG_DATA_HOME", "/data");
        assertEquals(Path.of("/data/fornax"), FornaxHome.root(null, env::get, "/home/u"));
        env.put("FORNAX_HOME", "/opt/fornax");
        assertEquals(Path.of("/opt/fornax"), FornaxHome.root(null, env::get, "/home/u"));
        assertEquals(Path.of("/tmp/f"), FornaxHome.root("/tmp/f", env::get, "/home/u"));
    }

    /**
     * No weights file was downloaded: the cache has no blobs, and each request for a file's bytes was a header's, a
     * Range with an end (a download asks for all of it, or from where it stopped to the end).
     */
    private void assertNothingDownloaded() throws Exception {
        Path hub = dir.resolve("hub");
        if (Files.exists(hub)) try (Stream<Path> w = Files.walk(hub)) {
            assertEquals(List.of(), w.filter(p -> p.getParent() != null && p.getParent().getFileName().toString().equals("blobs")).toList());
        }
        for (String r : fake.ranges) assertTrue(r.matches("[0-9a-f]+ bytes=0-\\d+"), r);
        int gets = fake.gets.values().stream().mapToInt(java.util.concurrent.atomic.AtomicInteger::get).sum();
        assertEquals(fake.ranges.size(), gets, "every GET was a header's");
    }
}
