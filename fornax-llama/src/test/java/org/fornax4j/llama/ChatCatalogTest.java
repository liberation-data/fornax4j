package org.fornax4j.llama;

import org.junit.jupiter.api.Test;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.llama.LlamaModel.Weights;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The catalogue's chat and vision sets are the files LlamaModel.Weights names, so fornax pull fetches what LlamaModel loads. */
class ChatCatalogTest {
    @Test void eachChatAndVisionSetHasItsWeightsFiles() {
        Map<String, Weights> sets = Map.ofEntries(Map.entry("qwen3-4b", Weights.QWEN3_4B), Map.entry("gpt-oss-120b", Weights.GPT_OSS_120B),
                Map.entry("gpt-oss-20b", Weights.GPT_OSS_20B),
                Map.entry("qwen3-coder-30b", Weights.QWEN3_CODER_30B),
                Map.entry("deepseek-r1-8b", Weights.DEEPSEEK_R1_8B), Map.entry("deepseek-r1-14b", Weights.DEEPSEEK_R1_14B),
                Map.entry("deepseek-r1-32b", Weights.DEEPSEEK_R1_32B), Map.entry("granite-4.2-8b", Weights.GRANITE_4_2_8B),
                Map.entry("hy-mt3-1.8b", Weights.HY_MT3_1_8B), Map.entry("hy-mt3-7b", Weights.HY_MT3_7B),
                Map.entry("qwen3-vl-4b", Weights.QWEN3_VL_4B), Map.entry("paddleocr-vl", Weights.PADDLEOCR_VL),
                Map.entry("glm-ocr", Weights.GLM_OCR), Map.entry("lightonocr-2-1b", Weights.LIGHTONOCR_2_1B),
                Map.entry("medgemma-4b", Weights.MEDGEMMA_4B), Map.entry("ocria-1", Weights.OCRIA_1),
                Map.entry("qwen3.5-4b", Weights.QWEN3_5_4B), Map.entry("qwen3.5-9b", Weights.QWEN3_5_9B),
                Map.entry("gemma4-e4b", Weights.GEMMA4_E4B), Map.entry("gemma4-26b", Weights.GEMMA4_26B),
                Map.entry("qwen3.8-27b", Weights.QWEN3_8_27B), Map.entry("inkling-2-mini", Weights.INKLING_2_MINI),
                Map.entry("qwen4-35b", Weights.QWEN4_35B));
        sets.forEach((id, w) -> {
            ModelSet m = ModelCatalog.require(id);
            assertEquals(w.vision() ? ModelSet.Kind.VISION : ModelSet.Kind.CHAT, m.kind(), id);
            var gguf = m.part("gguf").orElseThrow().primary();
            assertEquals(List.of(w.repo, w.modelFile), List.of(gguf.repo(), gguf.file()), id);
            var mmproj = m.part("mmproj").map(p -> List.of(p.primary().repo(), p.primary().file())).orElse(null);
            assertEquals(w.mmprojFile == null ? null : List.of(w.repo, w.mmprojFile), mmproj, id);
        });
        // and every vision Weights is one of them
        assertTrue(sets.values().containsAll(Arrays.stream(Weights.values()).filter(Weights::vision).toList()));
    }
}
