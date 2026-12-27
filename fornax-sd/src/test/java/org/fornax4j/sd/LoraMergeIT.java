package org.fornax4j.sd;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.HfCache;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A LoRA merged into FLUX.2 [klein] 4B's fp8 weights, when its files are in the Hugging Face cache; skipped otherwise.
 * Vulkan can't write F32 back to fp8, and asking for the merge ({@code lora_apply_mode=merge}, "immediately" before
 * sd.cpp's #2559) aborted the process.
 */
@Models("flux2-klein")
class LoraMergeIT {
    @TempDir Path dir;

    /** A rank-1 LoRA of zeros for one of klein's fp8 layers (some, like proj, are BF16, which merge): it changes nothing, but is merged like any other. */
    private Path lora() throws Exception {
        String pre = "diffusion_model.double_blocks.0.img_attn.qkv.lora_";
        String header = "{\"" + pre + "A.weight\":{\"dtype\":\"F32\",\"shape\":[1,3072],\"data_offsets\":[0,12288]},"
                + "\"" + pre + "B.weight\":{\"dtype\":\"F32\",\"shape\":[9216,1],\"data_offsets\":[12288,49152]}}";
        byte[] h = header.getBytes(StandardCharsets.UTF_8);
        ByteBuffer b = ByteBuffer.allocate(8 + h.length + 49152).order(ByteOrder.LITTLE_ENDIAN).putLong(h.length).put(h);
        return Files.write(dir.resolve("zero.safetensors"), b.array());
    }

    @Test
    void aMergeTheBackendCantWriteBackIsRefused() throws Exception {
        var dit = HfCache.find("black-forest-labs/FLUX.2-klein-base-4b-fp8", "flux-2-klein-base-4b-fp8.safetensors");
        var vae = HfCache.find("Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors");
        var llm = HfCache.find("Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors");
        assumeTrue(dit.isPresent() && vae.isPresent() && llm.isPresent(), "FLUX.2 klein not downloaded");
        try (var model = new DiffusionModel(DiffusionModel.Config.builder().diffusionModel(dit.get().toString())
                .vae(vae.get().toString()).llm(llm.get().toString()).set("lora_apply_mode", "merge").build())) {
            var request = new DiffusionModel.Request("a fornax at dusk", 256, 256, 1, 1.0, 7);
            try {
                assertEquals(1, model.generate(request.withLoras(new DiffusionModel.Lora(lora()))).size());   // a backend that can
                System.out.println("merged");
            } catch (Sd.SdException e) {
                System.out.println(e.getMessage());
                assertTrue(e.getMessage().contains("'merge' is unsupported"), e.getMessage());
            }
            assertEquals(1, model.generate(request).size());
        }
    }
}
