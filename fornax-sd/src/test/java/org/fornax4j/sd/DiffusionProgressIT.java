package org.fornax4j.sd;

import org.fornax4j.Models;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.fornax4j.HfCache;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The progress sink hears every sampling step, once and in order, on the image path (FLUX.2 [klein] 4B, and FLUX 3
 * Image Klein, the smallest catalogue image set, which the basic GPU set draws with) and the video path (LTX-2.5
 * distilled), each when its files are in the Hugging Face cache; skipped otherwise. Progress is
 * registered per context since stable-diffusion.cpp's #2531, so this checks that each model's context reports.
 */
class DiffusionProgressIT {

    record Step(int step, int steps) {}

    final List<Step> heard = new CopyOnWriteArrayList<>();

    boolean listening;

    /** Only after a test set the sink: a skipped one (no model, or no natives on CI) must not load the library. */
    @AfterEach
    void quiet() { if (listening) DiffusionModel.onProgress((s, n, t) -> {}); }

    void listen() {
        listening = true;
        DiffusionModel.onProgress((step, steps, seconds) -> {
            assertTrue(seconds >= 0, "a step took " + seconds + " s");
            heard.add(new Step(step, steps));
        });
    }

    /** Steps 1 to {@code steps}, each once and in order, as one pass of a sampler reports them. */
    static List<Step> everyStep(int steps) {
        return java.util.stream.IntStream.rangeClosed(1, steps).mapToObj(i -> new Step(i, steps)).toList();
    }

    @Test
    @Models("flux2-klein")
    void anImageReportsEachStep() {
        var dit = HfCache.find("black-forest-labs/FLUX.2-klein-base-4b-fp8", "flux-2-klein-base-4b-fp8.safetensors");
        var vae = HfCache.find("Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors");
        var llm = HfCache.find("Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors");
        assumeTrue(dit.isPresent() && vae.isPresent() && llm.isPresent(), "FLUX.2 klein not downloaded");
        try (var model = new DiffusionModel(DiffusionModel.Config.builder()
                .diffusionModel(dit.get().toString()).vae(vae.get().toString()).llm(llm.get().toString()).build())) {
            listen();
            model.generate(new DiffusionModel.Request("a fornax at dusk", 256, 256, 4, 4.0, 7));
        }
        assertEquals(everyStep(4), heard);
    }

    /**
     * A small image from FLUX 3 Image Klein, by its catalogue name: the catalogue's smallest image set (10 GB at peak),
     * so the basic GPU set draws with it on a 16 GB card (#1335). 256 × 256 in 4 steps, at the set's guidance of 1.
     */
    @Test
    @Models("flux3-klein")
    @Tag("basic")
    void aSmallFlux3KleinImageReportsEachStep() {
        assumeTrue(FornaxHub.standard().status(ModelCatalog.require("flux3-klein")).available(),
                "flux3-klein not downloaded: fornax pull flux3-klein");
        try (var model = new DiffusionModel(DiffusionModel.Config.builder().model("flux3-klein").build())) {
            listen();
            var images = model.generate(new DiffusionModel.Request("a fornax at dusk", 256, 256, 4, 1.0, 7));
            assertEquals(1, images.size());
            assertEquals(256, images.get(0).getWidth());
            assertEquals(256, images.get(0).getHeight());
        }
        assertEquals(everyStep(4), heard);
    }

    /** A run's own sink hears its steps as the process-wide one does, and is let go of when the run is done. */
    @Test
    @Models("flux2-klein")
    void anImageRunsOwnSinkHearsEachStep() {
        var dit = HfCache.find("black-forest-labs/FLUX.2-klein-base-4b-fp8", "flux-2-klein-base-4b-fp8.safetensors");
        var vae = HfCache.find("Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors");
        var llm = HfCache.find("Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors");
        assumeTrue(dit.isPresent() && vae.isPresent() && llm.isPresent(), "FLUX.2 klein not downloaded");
        List<Step> own = new CopyOnWriteArrayList<>();
        try (var model = new DiffusionModel(DiffusionModel.Config.builder()
                .diffusionModel(dit.get().toString()).vae(vae.get().toString()).llm(llm.get().toString()).build())) {
            listen();
            model.generateAsync(new DiffusionModel.Request("a fornax at dusk", 256, 256, 3, 4.0, 7),
                    (step, steps, seconds) -> own.add(new Step(step, steps))).join();
            model.generate(new DiffusionModel.Request("a fornax at dawn", 256, 256, 2, 4.0, 7));
        }
        assertEquals(everyStep(3), own, "the second run, without a sink of its own, told it nothing");
        var both = new java.util.ArrayList<>(everyStep(3));
        both.addAll(everyStep(2));
        assertEquals(both, heard);
    }

    @Test
    @Models("ltx-2.5-distilled")
    void aVideoReportsEachStep() {
        String ltx = "Lightricks/LTX-2.5";
        var dit = HfCache.find(ltx, "diffusion_models/ltx-2.5-22b-distilled-transformer-comfy-int8-convrot.safetensors");
        var llm = HfCache.find(ltx, "text_encoders/gemma4-12b-with-proj-ltx-2.5-comfy-int8-convrot.safetensors");
        var vae = HfCache.find(ltx, "vae/ltx-2.5-video-vae-conv-bf16.safetensors");
        assumeTrue(dit.isPresent() && llm.isPresent() && vae.isPresent(), "LTX-2.5 not downloaded");
        try (var model = new DiffusionModel(DiffusionModel.Config.builder()
                .diffusionModel(dit.get().toString()).llm(llm.get().toString()).vae(vae.get().toString())
                .set("audio_vae_path", "").build())) {
            listen();
            var video = model.generateVideo(new DiffusionModel.VideoRequest("a fornax at dusk", 256, 256, 9, 24, 3, 1.0, 7)
                    .withExtra(Map.of("sample.method", "euler", "sample.scheduler", "ltx2")));
            assertFalse(video.frames().isEmpty());
        }
        assertEquals(everyStep(3), heard);
    }
}
