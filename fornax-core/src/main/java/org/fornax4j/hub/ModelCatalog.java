package org.fornax4j.hub;

import org.fornax4j.api.Capability;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.fornax4j.api.Capability.*;

/**
 * The models Fornax's examples, CLI and Studio use, as {@link ModelSet}s. One list, so that what {@code fornax pull} fetches
 * is what Studio offers and what the examples load. The repos and file names match the {@code Weights} enums in the
 * engine modules and the files the examples read.
 *
 * <p>Ids are short names ({@code "qwen3-4b"}, {@code "flux2-klein"}); Fornax Studio's ids ({@code "image:flux2-klein"})
 * are aliases, so either finds the set.
 */
public final class ModelCatalog {
    private ModelCatalog() {}

    /**
     * FLUX 3 Image Klein's license, Black Forest Labs' FLUX Kommunity License v1.0: non-commercial use, except that a
     * Qualifying User (under US$5M gross annual revenue, with affiliates) may use what it makes commercially.
     */
    public static final String FLUX_KOMMUNITY_LICENSE = "FLUX Kommunity License v1.0 (not open source): non-commercial use "
            + "only, except that an organisation under US$5M in annual revenue may use the images it makes commercially";

    /** YuE2's weights' license, as Fornax's README and website say it. */
    public static final String YUE2_LICENSE = "CC BY-NC 4.0: no commercial use of the weights or of what they make";

    /** MedGemma's terms: not research-only, but use in diagnosis or treatment may need a regulator's authorization (HAI-DEF terms, 3.1). */
    public static final String MEDGEMMA_LICENSE =
            "Health AI Developer Foundations terms: diagnosing or treating patients with it may need a health regulator's authorization";

    /** OCRia-1's license (Attachment A): not open source, and closed to larger organisations and to competing services. */
    public static final String OCRIA_LICENSE = "OCRia-1 license, a modified OpenRAIL-M (not open source): only personal or research use "
            + "if your organisation had more than US$2M revenue last year or has raised more than US$2M, and no use in a service "
            + "that competes with LlamaParse or LlamaCloud";

    /**
     * LFM3-Audio's license, the LFM Open License v1.0: terms modelled on Apache-2.0's, but (section 5) no commercial use
     * by an organisation with US$10M or more in annual revenue.
     */
    public static final String LFM3_LICENSE = "LFM Open License v1.0 (not open source): no commercial use by an organisation "
            + "with US$10M or more in annual revenue";

    /**
     * Each repo at the commit its files are pinned to, so a pull is the same files every time: a repo that changes a file
     * later doesn't change the model. Bumping one: the new commit, and each file's sha256 at it (the Hub's file list,
     * {@code /api/models/<repo>/revision/<commit>?blobs=true}, gives both).
     */
    private static final At ACE = new At("Serveurperso/ACE-Step-1.5-GGUF", "666ac70204440867d8c01ba4b119cc79c95b370a");
    private static final At YUE2 = new At("Serveurperso/YuE2-GGUF", "e630f2b8f6aedf8254c3186438633c1b5eeaf80a");
    private static final At LTX = new At("Lightricks/LTX-2.5", "69ecadd4932572caf956135d41cbcdbd697aa442");
    private static final At QWEN_IMAGE = new At("Comfy-Org/Qwen-Image_ComfyUI", "1f12b17be14c89b026c51a91d67c32f84bb047bc");
    private static final At HUNYUAN_VIDEO = new At("Comfy-Org/HunyuanVideo_1.5_repackaged", "1405a2b738c29b890cf6d03fc038d8d3e92eeed7");
    private static final At QWEN3_0_6B = new At("Qwen/Qwen3-0.6B-GGUF", "23749fefcc72300e3a2ad315e1317431b06b590a");
    private static final At QWEN3_4B = new At("unsloth/Qwen3-4B-Instruct-2507-GGUF", "a06e946bb6b655725eafa393f4a9745d460374c9");
    private static final At QWEN3_VL = new At("Qwen/Qwen3-VL-4B-Instruct-GGUF", "1cd86afb9a95c410a6038ab3b40d8b578c892266");
    private static final At PADDLE_OCR = new At("PaddlePaddle/PaddleOCR-VL-1.6-GGUF", "511b09642bb324401f15f97cc23bc67e8f0a291d");
    private static final At GLM_OCR = new At("ggml-org/GLM-OCR-GGUF", "65a42de1148dbed2297e922b5dbc7d9b70c36578");
    private static final At LIGHTON_OCR = new At("ggml-org/LightOnOCR-2-1B-GGUF", "7d4daf70c2856a155b1413def00f4ae59843a9cf");
    private static final At MEDGEMMA = new At("unsloth/medgemma-1.5-4b-it-GGUF", "3855f948626b7ae42bccd082757f15078c53e758");
    private static final At OCRIA = new At("llamaindex/OCRia-1-GGUF", "95798d024f7142f49de8ac9806cf7610b1d41c75");
    private static final At ALL_MINILM =
            new At("leliuga/all-MiniLM-L6-v2-GGUF", "ddf2e25d5b8530422e7b14aa39f33a657ff9aec0");
    private static final At BGE_SMALL =
            new At("ggml-org/bge-small-en-v1.5-Q8_0-GGUF", "f2068edd9b54f2a369549ccc71f70ed273a2a801");
    private static final At NOMIC_EMBED = new At("nomic-ai/nomic-embed-text-v1.5-GGUF", "0188c9bf409793f810680a5a431e7b899c46104c");
    private static final At QWEN3_EMBEDDING = new At("Qwen/Qwen3-Embedding-0.6B-GGUF", "370f27d7550e0def9b39c1f16d3fbaa13aa67728");
    private static final At BGE_M3 = new At("ggml-org/bge-m3-Q8_0-GGUF", "9eba04c5d75ba5a1595e45de734d36bef4e5cb98");
    private static final At QWEN3_RERANKER = new At("ggml-org/Qwen3-Reranker-0.6B-Q8_0-GGUF", "a02f48bb4f057028298c21fa033da2b30d7742d5");
    private static final At KOKORO = new At("ggml-org/Kokoro-82M-GGUF", "ed4a98eab16351c7d803ff011e88267a5b036666");
    private static final At ZONOS3 = new At("ggml-org/ZONOS3-Mini-GGUF", "932e429e3c75b5eda8325bf9c21f6c3d2b3059e2");
    private static final At VOXCPM2 = new At("ggml-org/VoxCPM2-GGUF", "7ea3060b0878d56dc14325b24daadd18de7a943c");
    private static final At LFM3_AUDIO = new At("LiquidAI/LFM3-Audio-2B-GGUF", "39670cb5c42e9c4bfe046519ba7ffbe47f9552ad");
    private static final At WHISPER_VAD = new At("ggml-org/whisper-vad", "9ffd54a1e1ee413ddf265af9913beaf518d1639b");
    private static final At WHISPER = new At("ggerganov/whisper.cpp", "5359861c739e955e79d9a303bcbc70fb988958b1");
    private static final At QWEN3_ASR_0_6B = new At("ggml-org/Qwen3-ASR-0.6B-GGUF", "b98bf4381df3b400b929dcaff0dc83b6dafe221b");
    private static final At QWEN3_ASR_1_7B = new At("ggml-org/Qwen3-ASR-1.7B-GGUF", "3b2c29585c2180452ccb14d3b6b58127f352400d");
    private static final At GPT_OSS_20B = new At("ggml-org/gpt-oss-20b-GGUF", "41e8a94d15d62070b36cf4553a0250717ecf46b8");
    private static final At QWEN3_CODER_30B = new At("ggml-org/Qwen3-Coder-30B-A3B-Instruct-GGUF", "ef85c7f175f00be8af4e1de0c14e59ce7e5d0db3");
    private static final At HY_MT3_1_8B = new At("tencent/Hy-MT3-1.8B-GGUF", "02969629feae5b30a9c084179517a5de188f8862");
    private static final At HY_MT3_7B = new At("tencent/Hy-MT3-7B-GGUF", "4447cb3fa166b0a9b7219fe942a7fa979ac46423");
    private static final At DEEPSEEK_R1_8B = new At("unsloth/DeepSeek-R1-0528-Qwen3-8B-GGUF", "eb48357c179d34dbf515983f798dfb8752a0f261");
    private static final At GRANITE_4_2_8B = new At("ibm-granite/granite-4.2-8b-GGUF", "40810e10af3567962da08f06a982d795f4238bd5");
    private static final At DEEPSEEK_R1_14B = new At("unsloth/DeepSeek-R1-Distill-Qwen-14B-GGUF", "7b05b58b41f623e66fc74cd27b35475267b2f3e3");
    private static final At DEEPSEEK_R1_32B = new At("unsloth/DeepSeek-R1-Distill-Qwen-32B-GGUF", "1938d05cc893a60f37be1dc16e7465038f4fca63");
    private static final At GPT_OSS_120B = new At("ggml-org/gpt-oss-120b-GGUF", "f59990363fbbb67f01bce03e5e7bf0929e3e320b");
    private static final At QWEN3_5_4B = new At("unsloth/Qwen3.5-4B-GGUF", "e87f176479d0855a907a41277aca2f8ee7a09523");
    private static final At QWEN3_5_9B = new At("unsloth/Qwen3.5-9B-GGUF", "3885219b6810b007914f3a7950a8d1b469d598a5");
    private static final At GEMMA4_26B = new At("unsloth/gemma-4-26B-A4B-it-GGUF", "c099eb48e663fd284577b04978a94ffccb261841");
    private static final At GEMMA4_E4B = new At("ggml-org/gemma-4-E4B-it-GGUF", "8903cb408c7df39cde2ed15fac397e6d7be92951");
    private static final At QWEN3_8_27B = new At("ggml-org/Qwen3.8-27B-GGUF", "04022f64f79dd60cc01a1916a0021683f6bf5a06");
    private static final At INKLING_2_MINI = new At("ggml-org/Inkling-2-Mini-GGUF", "0bdc580634ceac4c4d921f452777bf44228de9af");
    private static final At QWEN4_35B = new At("ggml-org/Qwen4-35B-A3B-GGUF", "3491e7cd686ae33d406931faf76db98fc6cb9c06");
    private static final At GROUNDING_DINO_TINY = new At("onnx-community/grounding-dino-tiny-ONNX", "ff690b0a8050566c290287545bd059350f3e9096");
    private static final At SAM2_1_TINY = new At("onnx-community/sam2.1-hiera-tiny-ONNX", "b9034919d2d898944252ac8984061e0efa48ed21");
    private static final At SAM2_1_SMALL = new At("onnx-community/sam2.1-hiera-small-ONNX", "e0218acf80c8609ba2c7e53ef9666927653193fa");
    private static final At FLORENCE_2_BASE = new At("onnx-community/Florence-2-base", "d59e079711c57174f29265539fb4cc9f0f335916");

    /**
     * The ONNX vision models' license: Apache-2.0, as onnx-community's conversions state on their model cards at the
     * pinned commits, and the original models' too (IDEA-Research's Grounding DINO, Meta's SAM 2.1).
     */
    public static final String ONNX_COMMUNITY_LICENSE = "Apache-2.0 (onnx-community's ONNX conversion, as its model card states)";
    /** Florence-2's license: MIT, as Microsoft released it, and onnx-community's conversion of it. */
    public static final String FLORENCE_2_LICENSE = "MIT (Microsoft's Florence-2, and onnx-community's ONNX conversion of it)";
    private static final At FLUX2_KLEIN = new At("black-forest-labs/FLUX.2-klein-base-4b-fp8", "103db268c10d4d3921101b46057671f9ac460da6");
    private static final At FLUX3_KLEIN = new At("leejet/flux-3-image-klein-GGUF", "57dfa91df2284f4985a4107c399d05d12e0f9b63");
    /** Black Forest Labs' prompt upsampler for FLUX 3 Image Klein: its card and system prompts (its weights are safetensors). */
    private static final At PUP = new At("black-forest-labs/flux-3-image-klein-pup", "a57899549f8f6f64c6c4d88db30827d496ff76d0");
    /** The upsampler quantised to GGUF, with its vision projector, for llama.cpp. */
    private static final At PUP_GGUF = new At("unsloth/flux-3-image-klein-pup-GGUF", "3dc3ad42e7ad7491e4b18ee350caba0afb9bdd9d");
    private static final At FLUX2_DEV = new At("Comfy-Org/flux2-dev", "9630c1b4b6e690497ae0c19bb6b1b35d4ebedcb7");
    private static final At Z_IMAGE = new At("Comfy-Org/z_image_turbo", "6fc90a3b1b653e935a0d175e260736de25b84df5");
    private static final At QWEN_IMAGE_EDIT = new At("Comfy-Org/Qwen-Image-Edit_ComfyUI", "f68ace85e60b4a02a323e394253731947657b7d2");
    private static final At ERNIE = new At("unsloth/ERNIE-Image-Turbo-GGUF", "a38270280633a5d318a9f51c18ef95eefb07c423");
    private static final At MINISTRAL = new At("unsloth/Ministral-3-3B-Instruct-2512-GGUF", "7564922f37fa5bbb62b87f09a55c12f1f91d7a6a");

    /**
     * The name of FLUX 3 Image Klein's optional prompt upsampler group ({@code fornax pull flux3-klein --with pup}), and
     * its parts' roles: the model, its vision projector, and the system prompts it was trained with.
     */
    public static final String UPSAMPLER = "pup";
    public static final String UPSAMPLER_MODEL = "pup", UPSAMPLER_MMPROJ = "pup-mmproj", UPSAMPLER_PROMPTS = "pup-prompts";

    /**
     * The command that pulls the set {@code set} with its optional groups {@code groups}, for a message or a page to
     * show: {@code fornax pull flux3-klein --with pup}.
     */
    public static String pullCommand(String set, List<String> groups) {
        return "fornax pull " + set + " --with " + String.join(",", groups);
    }

    // The upsampler's quantisation, from unsloth's GGUF repo: Q8_0 (9,527,501,824 bytes), close to the bf16 original, or
    // Q4_K_M (5,629,109,248 bytes) for less memory. UPSAMPLER_QUANT picks one; the mmproj (F16, 918,165,984 bytes) is
    // the same for both.
    private static final Part PUP_Q8_0 = PUP_GGUF.part(UPSAMPLER_MODEL, "flux-3-image-klein-pup-Q8_0.gguf",
            "3dc80d0b5405a0f95b216a1de13487a3929a3abdf3ed7048c82e3b31d937225a");
    private static final Part PUP_Q4_K_M = PUP_GGUF.part(UPSAMPLER_MODEL, "flux-3-image-klein-pup-Q4_K_M.gguf",
            "929918a0708a5181dd863f522911a2ff665accc758d46d8a34509ceea2e6f1c5");
    private static final Part UPSAMPLER_QUANT = PUP_Q8_0;

    /**
     * FLUX 3 Image Klein's prompt upsampler (#773): Black Forest Labs' {@code flux-3-image-klein-pup}, a Qwen3.5-9B
     * vision-language fine-tune, Apache-2.0, quantised to GGUF in unsloth's repo. It rewrites a short request into the
     * detailed caption the image model was trained on, so its card asks for it with every prompt; but it is larger than
     * the image model's own files, so the set doesn't need it, and it is pulled only when asked for.
     * {@code system_prompts.json} (12,602 bytes; sha256 b5da3ed8bc04ab59dbdb747930f7dbff847e868903fed8028f85ee1a4ac82fb4)
     * is pinned by its commit alone: the Hub names a small file kept in git by its git sha1, which the pull checks, and
     * refuses a sha256 for it ({@link Source}).
     */
    private static final ModelSet.OptionalGroup FLUX3_UPSAMPLER = new ModelSet.OptionalGroup(UPSAMPLER,
            "FLUX 3 Image Klein prompt upsampler", Kind.VISION, "llama.cpp",
            "Apache-2.0 (Black Forest Labs' flux-3-image-klein-pup, quantised to GGUF by unsloth)", List.of(
            UPSAMPLER_QUANT,
            PUP_GGUF.part(UPSAMPLER_MMPROJ, "mmproj-F16.gguf", "c7693f84d0896a38af84b5483b3bf68dda09ec21a20a8cca238c6b744e5b85b3"),
            new Part(UPSAMPLER_PROMPTS, List.of(new Source(PUP.repo(), "system_prompts.json", PUP.commit())))));

    /** A repo at a commit, and its files there by sha256. */
    private record At(String repo, String commit) {
        Source file(String path, String sha256) { return new Source(repo, path, commit, sha256); }

        Part part(String role, String path, String sha256) { return new Part(role, List.of(file(path, sha256))); }
    }

    /** A vision set the CLI's chat also takes as its own: its model and its image projector. */
    private record ChatAndImages(String id, String title, Part gguf, Part mmproj) {}

    private static final String QWEN_VL_FILE = "split_files/text_encoders/qwen_2.5_vl_7b_fp8_scaled.safetensors";
    private static final Part QWEN_VL = Part.anyOf("llm",
            QWEN_IMAGE.file(QWEN_VL_FILE, "cb5636d852a0ea6a9075ab1bef496c0db7aef13c02350571e388aea959c5c0b4"),
            HUNYUAN_VIDEO.file(QWEN_VL_FILE, "cb5636d852a0ea6a9075ab1bef496c0db7aef13c02350571e388aea959c5c0b4"));
    /** LFM3-Audio's model and its audio mmproj (in and out), which its speech and transcription sets share. */
    private static final Part LFM3_GGUF = LFM3_AUDIO.part("gguf", "LFM3-Audio-2B-Q8_0.gguf", "d4e36902ba8f0ee7b333596030a59d650f88ac76660b4d9ba5ff77c3c2258fc0");
    private static final Part LFM3_MMPROJ = LFM3_AUDIO.part("mmproj", "mmproj-LFM3-Audio-2B-F16.gguf", "bd0fce0670c96e405a753f996701dee6568bc6a1318a80091d74fb58f7510d79");
    private static final Part QWEN_IMAGE_VAE = QWEN_IMAGE.part("vae", "split_files/vae/qwen_image_vae.safetensors", "a70580f0213e67967ee9c95f05bb400e8fb08307e017a924bf3441223e023d1f");

    /** What llama.cpp reads from a chat template. */
    private static final Set<Capability> TEMPLATE_TRAITS = EnumSet.of(TOOLS, GENERIC_TOOLS, THINKING);

    /**
     * Each set's {@link ModelSet#capabilities}, by id: what {@link #declared} gives. A chat model's are what its template
     * gives less what the model hasn't got, so a request it can't take is refused before it downloads; checked against
     * the GGUFs by {@code CatalogueTraitsIT}. A transcription set times its words ({@code WORD_TIMES}) where whisper.cpp
     * runs it, as {@code LocalModels.traits} says too, and takes a language ({@code LANGUAGE}) where whisper.cpp runs
     * it or its llama.cpp prompt names one (LFM3-Audio's; Qwen3-ASR detects it itself), checked against the engine's
     * recogniser by {@code SpeechRecognitionTest}. A voice activity detector has none, as nothing asks one by name.
     */
    private static final Map<String, Set<Capability>> CAPABILITIES = Map.ofEntries(
            Map.entry("qwen3-0.6b", EnumSet.of(CHAT, TOOLS, THINKING)),
            Map.entry("qwen3-4b", EnumSet.of(CHAT, TOOLS)),   // its template takes thinking; the model never thinks
            Map.entry("gpt-oss-20b", EnumSet.of(CHAT, TOOLS, THINKING)),
            Map.entry("qwen3-coder-30b", EnumSet.of(CHAT, TOOLS)),
            // their templates have no switch: they reason whatever enable_thinking says
            Map.entry("deepseek-r1-8b", EnumSet.of(CHAT, TOOLS, THINKING)),
            Map.entry("deepseek-r1-14b", EnumSet.of(CHAT, TOOLS, GENERIC_TOOLS, THINKING)),
            Map.entry("deepseek-r1-32b", EnumSet.of(CHAT, TOOLS, GENERIC_TOOLS, THINKING)),
            // its template switches reasoning off (enable_thinking) and shortens it (reasoning_effort "low")
            Map.entry("granite-4.2-8b", EnumSet.of(CHAT, TOOLS, THINKING)),
            Map.entry("hy-mt3-1.8b", EnumSet.of(CHAT, TOOLS, GENERIC_TOOLS, TRANSLATION)),
            Map.entry("hy-mt3-7b", EnumSet.of(CHAT, TOOLS, GENERIC_TOOLS, TRANSLATION)),
            Map.entry("gpt-oss-120b", EnumSet.of(CHAT, TOOLS, THINKING)),
            Map.entry("gemma4-e4b-q4", EnumSet.of(CHAT, TOOLS, THINKING)),   // gemma4-e4b's, less its mmproj's (#1403)
            Map.entry("qwen3-vl-4b", EnumSet.of(CHAT, VISION, TOOLS)),
            Map.entry("paddleocr-vl", EnumSet.of(CHAT, VISION, TOOLS, GENERIC_TOOLS, OCR)),
            Map.entry("glm-ocr", EnumSet.of(CHAT, VISION, TOOLS, GENERIC_TOOLS, OCR)),
            Map.entry("lightonocr-2-1b", EnumSet.of(CHAT, VISION, TOOLS, GENERIC_TOOLS, OCR)),
            Map.entry("medgemma-4b", EnumSet.of(CHAT, VISION, TOOLS, GENERIC_TOOLS)),
            Map.entry("ocria-1", EnumSet.of(CHAT, VISION, TOOLS, THINKING, OCR)),
            Map.entry("qwen3.5-4b", EnumSet.of(CHAT, VISION, TOOLS, THINKING)),
            Map.entry("qwen3.5-9b", EnumSet.of(CHAT, VISION, TOOLS, THINKING)),
            Map.entry("gemma4-e4b", EnumSet.of(CHAT, VISION, AUDIO_INPUT, TOOLS, THINKING)),
            Map.entry("gemma4-26b", EnumSet.of(CHAT, VISION, TOOLS, THINKING)),
            Map.entry("qwen3.8-27b", EnumSet.of(CHAT, VISION, TOOLS, THINKING)),
            Map.entry("inkling-2-mini", EnumSet.of(CHAT, VISION, TOOLS, THINKING)),
            Map.entry("qwen4-35b", EnumSet.of(CHAT, VISION, TOOLS, THINKING)),
            Map.entry("all-minilm-l6-v2", EnumSet.of(EMBEDDING)),
            Map.entry("bge-small-en-v1.5", EnumSet.of(EMBEDDING)),
            Map.entry("nomic-embed-text-v1.5", EnumSet.of(EMBEDDING)),
            Map.entry("qwen3-embedding-0.6b", EnumSet.of(EMBEDDING)),
            Map.entry("bge-m3", EnumSet.of(EMBEDDING)),
            Map.entry("qwen3-reranker-0.6b", EnumSet.of(RERANK)),
            Map.entry("kokoro", EnumSet.of(SPEECH)),
            Map.entry("zonos3-mini", EnumSet.of(SPEECH)),
            Map.entry("voxcpm2", EnumSet.of(SPEECH)),
            Map.entry("lfm3-audio", EnumSet.of(SPEECH)),
            Map.entry("whisper-large-v3-turbo", EnumSet.of(TRANSCRIPTION, WORD_TIMES, LANGUAGE)),
            Map.entry("whisper-base.en", EnumSet.of(TRANSCRIPTION, WORD_TIMES, LANGUAGE)),
            Map.entry("qwen3-asr-0.6b", EnumSet.of(TRANSCRIPTION)),
            Map.entry("qwen3-asr-1.7b", EnumSet.of(TRANSCRIPTION)),
            Map.entry("lfm3-audio-asr", EnumSet.of(TRANSCRIPTION, LANGUAGE)),
            Map.entry("flux2-klein", EnumSet.of(IMAGE, IMAGE_EDIT)),
            Map.entry("flux3-klein", EnumSet.of(IMAGE, IMAGE_EDIT)),
            Map.entry("qwen-image", EnumSet.of(IMAGE)),
            Map.entry("qwen-image-edit", EnumSet.of(IMAGE_EDIT)),
            Map.entry("z-image-turbo", EnumSet.of(IMAGE)),
            Map.entry("ernie-image-turbo", EnumSet.of(IMAGE)),
            Map.entry("ace-step-turbo", EnumSet.of(SONG)),
            Map.entry("ace-step", EnumSet.of(SONG)),
            Map.entry("ace-step-xl-turbo", EnumSet.of(SONG)),
            Map.entry("ace-step-xl", EnumSet.of(SONG)),
            Map.entry("yue2", EnumSet.of(SONG)),
            Map.entry("ltx-2.5-distilled", EnumSet.of(VIDEO)),
            Map.entry("ltx-2.5-dev", EnumSet.of(VIDEO)),
            Map.entry("grounding-dino-tiny", EnumSet.of(DETECTION)),
            Map.entry("sam2.1-tiny", EnumSet.of(SEGMENTATION)),
            Map.entry("sam2.1-small", EnumSet.of(SEGMENTATION)),
            Map.entry("florence-2-base", EnumSet.of(DETECTION)),
            Map.entry("silero-vad", EnumSet.noneOf(Capability.class)));

    private static final List<ModelSet> ALL = build();

    /** Every set, in a stable order: by kind, then as listed here. */
    public static List<ModelSet> all() { return ALL; }

    /** The sets of one kind. */
    public static List<ModelSet> of(Kind kind) { return ALL.stream().filter(m -> m.kind() == kind).toList(); }

    /**
     * The set with this id or alias, ignoring case; else the fine-tune of a catalogue set this reference names, if a pull
     * has kept it in the account's sets ({@link FineTunes#standard()}), by its reference or the short name its pull
     * gave it: read from its manifest, never the Hub, so that whatever takes a catalogue set's name takes a fine-tune's
     * ({@code ltx-2.5-distilled+owner/repo:q8_0}, {@code ltx-2.5-finetune}) too.
     */
    public static Optional<ModelSet> byName(String name) {
        Optional<ModelSet> own = ALL.stream().filter(m -> m.isNamed(name)).findFirst();
        return own.isPresent() ? own : FineTunes.standard().saved(name, ALL);
    }

    /**
     * The catalogue's sets, then the fine-tunes pulls have kept ({@link FineTunes#standard()}): what a listing of the
     * models Fornax4j knows by name shows, a fine-tune beside the catalogue's.
     */
    public static List<ModelSet> withSaved() {
        List<ModelSet> saved = FineTunes.standard().saved(ALL);
        if (saved.isEmpty()) return ALL;
        List<ModelSet> all = new ArrayList<>(ALL);
        all.addAll(saved);
        return List.copyOf(all);
    }

    /**
     * The catalogue set whose behaviour {@code m} has: {@code m} itself, or for a fine-tune ({@link ModelSet#fineTune})
     * its base, so that its steps, guidance, reference images, text encoder's shape, capabilities and video recipe are
     * the base's, as its parts are the base's model's. Any other set is itself, by its id, as before there were
     * fine-tunes. The one place behaviour keyed on a set's id looks it up.
     */
    public static ModelSet base(ModelSet m) {
        if (m.fineTune() == null) return m;
        return ALL.stream().filter(s -> s.id().equals(m.fineTune().base())).findFirst().orElse(m);
    }

    /**
     * The catalogue's source for {@code file} of {@code repo}, pinned to its commit and sha256, when a set uses it:
     * what {@link org.fornax4j.HfCache#find} looks for, so an engine loads the file the catalogue names.
     */
    public static Optional<Source> source(String repo, String file) {
        return ALL.stream().flatMap(m -> m.allParts().stream()).flatMap(p -> p.sources().stream())
                .filter(s -> s.repo().equals(repo) && s.file().equals(file)).findFirst();
    }

    /**
     * The set whose pull downloads every one of {@code files}, each the first source of one of its parts at the same
     * revision, so {@code fornax pull <its id>} fetches them: of several (a VAE or text encoder two image sets share),
     * the one with the fewest parts, then the first listed. Empty when no set does, as for a file outside the catalogue,
     * at another revision, or only another repo's copy of a part.
     */
    public static Optional<ModelSet> pulling(List<Source> files) {
        if (files.isEmpty()) return Optional.empty();
        return ALL.stream()
                .filter(m -> files.stream().allMatch(f -> m.parts().stream().map(Part::primary).anyMatch(s ->
                        s.repo().equals(f.repo()) && s.file().equals(f.file()) && s.revision().equals(f.revision()))))
                .min(Comparator.comparingInt((ModelSet m) -> m.parts().size()));
    }

    /**
     * The set one of whose optional groups has {@code repo}'s {@code file}: a listing of the cache names such a file as
     * that set's, not as a model of its own to run by reference (the prompt upsampler's GGUF is a chat model's, but
     * only for rewriting FLUX 3 Image Klein's prompts).
     */
    public static Optional<ModelSet> withOptionalFile(String repo, String file) {
        return ALL.stream().filter(m -> m.optional().stream().flatMap(g -> g.parts().stream()).anyMatch(p -> p.uses(repo, file)))
                .findFirst();
    }

    /** The sets that have an optional group of this name, in the catalogue's order. */
    public static List<ModelSet> withGroup(String name) {
        return ALL.stream().filter(m -> m.optionalGroup(name).isPresent()).toList();
    }

    /** Like {@link #byName}, but fails with the names there are. */
    public static ModelSet require(String name) {
        return byName(name).orElseThrow(() -> new IllegalArgumentException("No model set named " + name + ". Known: "
                + ALL.stream().map(ModelSet::id).collect(Collectors.joining(", "))));
    }

    /**
     * The guidance scale an image set is tuned for, where a request doesn't say: Qwen-Image 2.5, FLUX.2 [klein] 4.0,
     * Z-Image Turbo, ERNIE-Image-Turbo and FLUX 3 Image Klein 1.0 (they are distilled to run without guidance).
     */
    public static double imageCfg(ModelSet m) {
        String id = base(m).id();
        return distilled(m) || id.equals("flux3-klein") ? 1.0 : id.startsWith("qwen") ? 2.5 : 4.0;
    }

    /**
     * The steps an image set takes, where a request doesn't say: 20; 8 for the distilled Turbos; 16 for FLUX 3 Image
     * Klein, as Black Forest Labs distilled it to take.
     */
    public static int imageSteps(ModelSet m) { return distilled(m) ? 8 : base(m).id().equals("flux3-klein") ? 16 : 20; }

    /**
     * Whether an image set edits a picture rather than drawing one from nothing, so a request without a reference image
     * is refused: Qwen-Image-Edit.
     */
    public static boolean needsRefImage(ModelSet m) { return base(m).id().equals("qwen-image-edit"); }

    /**
     * Each image set's own text encoder's shape ({@link TextEncoders#shape}), as its file's header gives it, recorded so
     * that a replacement encoder pulled by reference can be named for the sets it fits before any of theirs is
     * downloaded (#758). Width and layers are read from the catalogue's files: Qwen3-VL 4B's GGUF, Comfy-Org's Qwen3 4B and
     * Qwen2.5-VL 7B safetensors, and Ministral 3 3B's GGUF. The architecture is each model's GGUF name (qwen3vl, qwen3,
     * qwen2vl, mistral3), recorded for the two safetensors as well, which name none: so a pulled GGUF is named only for
     * the sets of its own model, never for another of the same width and depth (a Qwen3-VL fine-tune isn't FLUX.2's
     * Qwen3). {@code ModelCatalogTest} checks each against its file where the cache has it.
     */
    private static final Map<String, TextEncoders.Shape> TEXT_ENCODER_SHAPES = Map.of(
            "flux2-klein", new TextEncoders.Shape("qwen3", 2560, 36),
            "flux3-klein", new TextEncoders.Shape("qwen3vl", 2560, 36),
            "qwen-image", new TextEncoders.Shape("qwen2vl", 3584, 28),
            "qwen-image-edit", new TextEncoders.Shape("qwen2vl", 3584, 28),
            "z-image-turbo", new TextEncoders.Shape("qwen3", 2560, 36),
            "ernie-image-turbo", new TextEncoders.Shape("mistral3", 3072, 26));

    /** The shape of an image set's own text encoder ({@link #TEXT_ENCODER_SHAPES}); empty for a set of another kind. */
    public static Optional<TextEncoders.Shape> textEncoderShape(ModelSet m) {
        ModelSet b = base(m);
        return ALL.contains(b) ? Optional.ofNullable(TEXT_ENCODER_SHAPES.get(b.id())) : Optional.empty();
    }

    /**
     * Whether an image set takes reference images ({@code DiffusionModel.Request.withRefImages}): one it edits or composes
     * from. Qwen-Image-Edit needs one ({@link #needsRefImage}); FLUX.2 [klein] and FLUX 3 Image Klein may have them. Others draw from the prompt alone.
     */
    public static boolean takesRefImages(ModelSet m) { return maxRefImages(m) > 0; }

    /**
     * The most reference images an image set takes in one request; 0 for a set that draws from the prompt alone. Each
     * is as its model was trained to take them: Qwen-Image-Edit 2511 edits from 1 to 3 images (its model card's
     * multi-image editing), FLUX.2 [klein] composes from up to 4 (Black Forest Labs' limit for it), and FLUX 3 Image Klein
     * from up to 10 (its model card's). Each one is
     * encoded and attended to at every step, so more cost time and memory the model wasn't made to repay.
     */
    public static int maxRefImages(ModelSet m) {
        return switch (base(m).id()) {
            case "qwen-image-edit" -> 3;
            case "flux2-klein" -> 4;
            case "flux3-klein" -> 10;
            default -> 0;
        };
    }

    /**
     * Whether fornax server's OpenAI-compatible API has an endpoint for this kind (chat, embeddings, reranking, images,
     * speech, transcriptions, and Fornax4j's own songs, video jobs and detections). Segmentation has none, so the server
     * neither lists nor loads it, and {@code fornax server} refuses one before downloading it; it runs from Java. Nor has
     * a voice activity detector, which a transcription uses rather than a request naming it.
     */
    public static boolean hasServerEndpoint(Kind kind) {
        return switch (kind) {
            case CHAT, VISION, EMBEDDING, RERANK, SPEECH, TRANSCRIPTION, IMAGE, SONG, VIDEO, DETECTION -> true;
            case SEGMENTATION, VAD -> false;
        };
    }

    private static boolean distilled(ModelSet m) {
        String id = base(m).id();
        return id.equals("z-image-turbo") || id.equals("ernie-image-turbo");
    }

    /**
     * Whether a model's thinking is better off by default, where the CLI and Studio ask it: OCRia-1 writes the page
     * twice with it on, and Qwen3.5 can reason until it runs out of tokens. id is a set's id or alias; null is false.
     */
    public static boolean thinksTooLong(String id) {
        return byName(id == null ? "" : id).map(m -> THINKS_TOO_LONG.contains(m.id())).orElse(false);
    }

    private static final Set<String> THINKS_TOO_LONG = Set.of("ocria-1", "qwen3.5-4b", "qwen3.5-9b");

    /**
     * MedGemma 1.5 4B's frequency penalty, for free text ({@link ModelSet.ChatDefaults}): 0.1 already stopped its
     * review on Vulkan, 0.2 on the CPU (#832).
     */
    public static final double MEDGEMMA_FREQUENCY_PENALTY = 0.3;

    /**
     * What a chat with the model by this name (a set's id or alias, or a kept fine-tune's reference) is asked with where
     * its request sets none ({@link ModelSet#chatDefaults}): its catalogue set's, a fine-tune's base's
     * ({@link #base}); {@link ModelSet.ChatDefaults#NONE} for a set without them, any other name (a GGUF by path or
     * reference, which may be anyone's) and null.
     */
    public static ModelSet.ChatDefaults chatDefaults(String name) {
        if (name == null) return ModelSet.ChatDefaults.NONE;
        return byName(name).map(ModelCatalog::base).filter(ALL::contains).map(ModelSet::chatDefaults)
                .orElse(ModelSet.ChatDefaults.NONE);
    }

    /**
     * What Fornax4j's catalogue says a set's model can do ({@link ModelSet#capabilities}), known before anything is
     * downloaded: for a chat model, what its chat template gives once read ({@code TOOLS}, {@code GENERIC_TOOLS},
     * {@code THINKING}, kept equal to it by {@code CatalogueTraitsIT} against the real GGUFs) less what the model hasn't
     * got, and what no file says ({@code OCR}, {@code TRANSLATION}, {@code AUDIO_INPUT}). Only the catalogue's own sets,
     * as it knows their weights, and a fine-tune of one ({@link #base}), whose parts were checked to be its model's; a
     * GGUF from anywhere else, even a set with the same id, has none declared, and is listed by what is read from it.
     */
    public static Set<Capability> declared(ModelSet m) {
        ModelSet b = base(m);
        return ALL.contains(b) ? b.capabilities() : Set.of();
    }

    /**
     * The traits llama.cpp can read from a catalogue chat model's template ({@code TOOLS}, {@code GENERIC_TOOLS},
     * {@code THINKING}) that the catalogue doesn't declare for it ({@link #declared}), which {@code LocalModels.traits}
     * takes away. llama.cpp says what the template accepts, not what the model was trained to do: Qwen3 4B Instruct
     * 2507's template handles {@code <think>} blocks, as Qwen3's do, so llama.cpp says it can be told to think, but the
     * model never does, and a router choosing a model that thinks mustn't choose it. Empty for a set the catalogue
     * declares nothing for.
     */
    public static Set<Capability> withoutTraits(ModelSet m) {
        Set<Capability> declared = declared(m);
        if (declared.isEmpty()) return Set.of();
        EnumSet<Capability> without = EnumSet.copyOf(TEMPLATE_TRAITS);
        without.removeAll(declared);
        return Collections.unmodifiableSet(without);
    }

    private static List<ModelSet> build() {
        List<ModelSet> l = new ArrayList<>();

        // chat (llama.cpp)
        l.add(ModelSet.of("qwen3-0.6b", Kind.CHAT, "Qwen3 0.6B", "llama.cpp",
                QWEN3_0_6B.part("gguf", "Qwen3-0.6B-Q8_0.gguf", "9465e63a22add5354d9bb4b99e90117043c7124007664907259bd16d043bb031")));
        l.add(ModelSet.of("qwen3-4b", Kind.CHAT, "Qwen3 4B Instruct 2507", "llama.cpp",
                QWEN3_4B.part("gguf", "Qwen3-4B-Instruct-2507-Q4_K_M.gguf", "3605803b982cb64aead44f6c1b2ae36e3acdb41d8e46c8a94c6533bc4c67e597")));
        // gpt-oss-20b: 12 GB, for 16 to 24 GB machines; calls tools, and reasons first as gpt-oss-120b does
        l.add(ModelSet.of("gpt-oss-20b", Kind.CHAT, "gpt-oss-20b", "llama.cpp",
                GPT_OSS_20B.part("gguf", "gpt-oss-20b-MXFP4.gguf", "27cd6c432c7672cb812a92f611cf3ba7bbc35928262bb1e1253ff4ee6ae35901")));
        // Qwen3-Coder 30B-A3B: 18 GB, for 32 GB machines; a coding model that calls tools, and answers without reasoning
        l.add(ModelSet.of("qwen3-coder-30b", Kind.CHAT, "Qwen3-Coder 30B-A3B Instruct", "llama.cpp",
                QWEN3_CODER_30B.part("gguf", "Qwen3-Coder-30B-A3B-Instruct-Q4_K_M.gguf", "f6050b4da22869aa3fb9d94bb3314e9fc5a027d4741c1f97761c387d6b2b2335")));
        // translation (chat models asked to translate): Tencent's Hy-MT3, 102 languages; 1.8B for any laptop, 7B for 16 GB
        l.add(ModelSet.of("hy-mt3-1.8b", Kind.CHAT, "Hy-MT3 1.8B (translation)", "llama.cpp",
                HY_MT3_1_8B.part("gguf", "Hy-MT3-1.8B-Q4_K_M.gguf", "bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942")));
        l.add(ModelSet.of("hy-mt3-7b", Kind.CHAT, "Hy-MT3 7B (translation)", "llama.cpp",
                HY_MT3_7B.part("gguf", "Hy-MT3-7B-Q4_K_M.gguf", "e08a5098918c6615e1a84fbe714637237bfdc832e17761bdde4bb65878eb17c9")));
        // DeepSeek-R1's distills (MIT, from Apache-2.0 Qwen bases): reasoning models that think before every answer.
        // 8B is R1-0528 distilled into Qwen3 8B, for 16 GB machines; 14B and 32B are R1 distilled into Qwen2.5, for 16
        // and 32 GB machines
        l.add(ModelSet.of("deepseek-r1-8b", Kind.CHAT, "DeepSeek-R1-0528-Qwen3-8B", "llama.cpp",
                DEEPSEEK_R1_8B.part("gguf", "DeepSeek-R1-0528-Qwen3-8B-Q4_K_M.gguf", "a86349a4180c4e6bb43f874c29c404fa2be3f90b15509bd6d86f697dba724ec1")));
        l.add(ModelSet.of("deepseek-r1-14b", Kind.CHAT, "DeepSeek-R1-Distill-Qwen-14B", "llama.cpp",
                DEEPSEEK_R1_14B.part("gguf", "DeepSeek-R1-Distill-Qwen-14B-Q4_K_M.gguf", "67a7933cf2ad596a393c8e13b30bc4da2d50b283e250b78554aed18817eca31c")));
        l.add(ModelSet.of("deepseek-r1-32b", Kind.CHAT, "DeepSeek-R1-Distill-Qwen-32B", "llama.cpp",
                DEEPSEEK_R1_32B.part("gguf", "DeepSeek-R1-Distill-Qwen-32B-Q4_K_M.gguf", "ca171ca03554ee20cf67ad6b540610ae7eabb95af00c0abd36bb73542e140fb5")));
        // IBM's Granite 4.2 8B (Apache-2.0): dense, text only, a 128K-token context, for 16 GB machines; reasons first by
        // default, which thinking off skips, and calls tools in Qwen3-Coder's XML format
        l.add(ModelSet.of("granite-4.2-8b", Kind.CHAT, "Granite 4.2 8B", "llama.cpp",
                GRANITE_4_2_8B.part("gguf", "granite-4.2-8b-Q4_K_M.gguf", "16a9369d0805f80b7377d25d87f937a90c05dc04ad79173a52001e42c9aab311")));
        // gpt-oss-120b: 63 GB, for 128 GB machines; it reasons first, as long as its reasoning effort says
        l.add(ModelSet.of("gpt-oss-120b", Kind.CHAT, "gpt-oss-120b", "llama.cpp",
                GPT_OSS_120B.part("gguf", "gpt-oss-120b-MXFP4.gguf", "582bd40f6886200101f4c4ed9f25f3fe80cc14c86e9e2b37746cd8904a0c622d")));
        // Gemma 4 E4B as Q4_0 (4.6 GB), text only: gemma4-e4b's repo and commit, the smaller build without its mmproj,
        // for apps that want it for text work (#1403); with no mmproj it batches across slots
        l.add(ModelSet.of("gemma4-e4b-q4", Kind.CHAT, "Gemma 4 E4B (Q4_0, text only)", "llama.cpp",
                GEMMA4_E4B.part("gguf", "gemma-4-E4B-it-Q4_0.gguf", "a555b900214b477d8880e7832e0b8925e139b0159640036b09fe472b6f2097f2")));

        // vision (llama.cpp with mtmd): LlamaModel.Weights
        l.add(ModelSet.of("qwen3-vl-4b", Kind.VISION, "Qwen3-VL 4B", "llama.cpp",
                QWEN3_VL.part("gguf", "Qwen3VL-4B-Instruct-Q4_K_M.gguf", "66358cb18bb6b3b1b6675aa412c7a88ef01d228f481184d13668e5201c730a0a"),
                QWEN3_VL.part("mmproj", "mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf", "30ba2c7dd3127a4561b6cba9d13d0f711c91bdb38742e2f56d73c8cb596bd06d"))
                .withAliases("vision:qwen3-vl-4b"));
        l.add(ModelSet.of("paddleocr-vl", Kind.VISION, "PaddleOCR-VL 1.6", "llama.cpp",
                PADDLE_OCR.part("gguf", "PaddleOCR-VL-1.6-GGUF.gguf", "f3ae46ec885050acf4b3d31944431e1fd90d50664fb09126af4a3c050ba14ee8"),
                PADDLE_OCR.part("mmproj", "PaddleOCR-VL-1.6-GGUF-mmproj.gguf", "204d757d7610d9b3faab10d506d69e5b244e32bf765e2bab2d0167e65e0a058a"))
                .withAliases("vision:paddleocr-vl"));
        // small document OCR (about 1.4 and 1.1 GB with their mmproj): GLM-OCR (MIT) takes a task prompt ("Text Recognition:"); LightOnOCR-2
        // (Apache-2.0) gives a page as markdown, its tables as HTML
        l.add(ModelSet.of("glm-ocr", Kind.VISION, "GLM-OCR 0.9B", "llama.cpp",
                GLM_OCR.part("gguf", "GLM-OCR-Q8_0.gguf", "45bc244a6446aff850521dc41f18bc8d7105ad5f0c2c8c28af04e7cc4f4d50b1"),
                GLM_OCR.part("mmproj", "mmproj-GLM-OCR-Q8_0.gguf", "9c4b58e33e316ed142eb5dcb41abec3844d3e6e5dc361ffb782c3fa9d175141f"))
                .withAliases("vision:glm-ocr"));
        l.add(ModelSet.of("lightonocr-2-1b", Kind.VISION, "LightOnOCR-2 1B", "llama.cpp",
                LIGHTON_OCR.part("gguf", "LightOnOCR-2-1B-Q8_0.gguf", "f4cfc0ea9765a4cac22a235191c48aefa94df223419f5ab658b6201f36206d58"),
                LIGHTON_OCR.part("mmproj", "mmproj-LightOnOCR-2-1B-Q8_0.gguf", "e9b45eb85b0f0afb3cc138236eec7adb75879420130e5e2049ee9af3f24e337f"))
                .withAliases("vision:lightonocr-2-1b"));
        l.add(ModelSet.of("medgemma-4b", Kind.VISION, "MedGemma 1.5 4B", "llama.cpp",
                MEDGEMMA.part("gguf", "medgemma-1.5-4b-it-Q4_K_M.gguf", "b31becdf4f39561800505514cce67681604fe449d04dd35c8c92fd7848c6d7bd"),
                MEDGEMMA.part("mmproj", "mmproj-F16.gguf", "f45f0f750587494e8f976d952cb396dfaa3158662120e2f9c224fc11f3882c83"))
                .withLicense(MEDGEMMA_LICENSE).withAliases("vision:medgemma-4b")
                // greedy, it can list "Cannot assess for ..." lines until the token cap, as a near-tie the GPU's rounding
                // decides goes (#832): a light frequency penalty ends the list on every backend tried, for free text (#835)
                .withChatDefaults(new ModelSet.ChatDefaults(MEDGEMMA_FREQUENCY_PENALTY)));
        l.add(ModelSet.of("ocria-1", Kind.VISION, "OCRia-1 4B", "llama.cpp",
                OCRIA.part("gguf", "OCRia-1-Q8_0.gguf", "559d048ff7051ee6c9a6358e55637e0a1d882a0ded1b86e805665e4e3dfa0420"),
                OCRIA.part("mmproj", "mmproj-OCRia-1-f16.gguf", "14ce448b6433c9261a749899c511ebe30b3945cbd8f6a5da27113a66bc0b1205"))
                .withLicense(OCRIA_LICENSE).withAliases("vision:ocria-1"));
        // chat and images both, so the CLI's chat takes them as its own: Qwen3.5 (thinking off by default, see
        // thinksTooLong), Gemma 4 E4B (which hears audio too), Gemma 4 26B-A4B and Qwen3.8 27B (for 32 GB machines)
        // and Inkling-2-Mini (about 32 GB)
        for (var v : List.of(
                new ChatAndImages("qwen3.5-4b", "Qwen3.5 4B",
                        QWEN3_5_4B.part("gguf", "Qwen3.5-4B-Q4_K_M.gguf", "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4"),
                        QWEN3_5_4B.part("mmproj", "mmproj-F16.gguf", "cd88edcf8d031894960bb0c9c5b9b7e1fea6ebee02b9f7ce925a00d12891f864")),
                new ChatAndImages("qwen3.5-9b", "Qwen3.5 9B",
                        QWEN3_5_9B.part("gguf", "Qwen3.5-9B-Q4_K_M.gguf", "03b74727a860a56338e042c4420bb3f04b2fec5734175f4cb9fa853daf52b7e8"),
                        QWEN3_5_9B.part("mmproj", "mmproj-F16.gguf", "f70dc3509053962b0d0d3ee8a7eacebf5d60aa560cad78254ae8698516ae029f")),
                new ChatAndImages("gemma4-e4b", "Gemma 4 E4B",
                        GEMMA4_E4B.part("gguf", "gemma-4-E4B-it-Q8_0.gguf", "49008e7cc7edadf154c8748904a89ee86eb6905d220aac568f6b7b92ca6aa0c6"),
                        GEMMA4_E4B.part("mmproj", "mmproj-gemma-4-E4B-it-Q8_0.gguf", "9257f21a0f5358204b4a612cff83fad2e56412f4f607f0049331ce60c0cf9d34")),
                new ChatAndImages("gemma4-26b", "Gemma 4 26B-A4B",
                        GEMMA4_26B.part("gguf", "gemma-4-26B-A4B-it-UD-Q4_K_M.gguf", "f2c28b3dc4776931ac6f879e11f203dec637ea0f14267a86ec8f6165f63f293f"),
                        GEMMA4_26B.part("mmproj", "mmproj-F16.gguf", "418a6d8723067cd712235facbbc5cba6c8fbbd413fc1292d2aace5a027d5a42f")),
                new ChatAndImages("qwen3.8-27b", "Qwen3.8 27B",
                        QWEN3_8_27B.part("gguf", "Qwen3.8-27B-Q4_K_M.gguf", "53c76c79094c8f908c185c12a7b341454be014f18bf43f140c4589890657c8cb"),
                        QWEN3_8_27B.part("mmproj", "mmproj-Qwen3.8-27B-Q8_0.gguf", "2e968a6af97ce35d8971890b257b9b7edabf20ad91450501fa53162a19ee33eb")),
                new ChatAndImages("inkling-2-mini", "Inkling-2-Mini",
                        INKLING_2_MINI.part("gguf", "Inkling-2-Mini-Q8_0.gguf", "d57542f8aea5d7639beba5fc4ae7f584754916f63ac5d5a69328c27f652f45da"),
                        INKLING_2_MINI.part("mmproj", "mmproj-Inkling-2-Mini-Q8_0.gguf", "233287272ec5ac39b4168677aba54a4c024f202410f5629fac1830e1059f8abb"))))
            l.add(ModelSet.of(v.id(), Kind.VISION, v.title(), "llama.cpp", v.gguf(), v.mmproj()).withAliases("vision:" + v.id()));
        // Qwen4 35B-A3B (Q4_K_M, about 33 GB, for 64 GB machines): a mixture of experts with about 3B parameters active
        // per token, chat and images, a 1M-token context. Its GGUF is split in three, each file a part under its own
        // name (as a split GGUF's later files are, FornaxHub.refSet), and llama.cpp loads the rest beside the first.
        String qwen4 = "Qwen4-35B-A3B-Q4_K_M-0000%d-of-00003.gguf";
        l.add(ModelSet.of("qwen4-35b", Kind.VISION, "Qwen4 35B-A3B", "llama.cpp",
                QWEN4_35B.part("gguf", qwen4.formatted(1), "3541f3a49fa532033534566924d059f408365636fb0bb7e43743e3a1868e972c"),
                QWEN4_35B.part(qwen4.formatted(2), qwen4.formatted(2), "5adee87dac6970b651dae0221d822f8ffbe99f3dbd49b9f654c750ae091a0634"),
                QWEN4_35B.part(qwen4.formatted(3), qwen4.formatted(3), "70d8ede707bb6c36bdd91c3d728b76378e61a991177cdcc7b65bee70dde5f5e7"),
                QWEN4_35B.part("mmproj", "mmproj-Qwen4-35B-A3B-Q8_0.gguf", "a9a7a9f782a7865bf7df063814d0c7914d4c726979c397f9bcad7bd8a79cc491"))
                .withAliases("vision:qwen4-35b"));

        // embeddings (llama.cpp, pooled): LlamaModel.Weights.ALL_MINILM_L6_V2, BGE_SMALL_EN_V1_5,
        // NOMIC_EMBED_TEXT_V1_5, QWEN3_EMBEDDING_0_6B and BGE_M3, which LocalRuntime.EMBEDDINGS reads from here;
        // loaded by name through LocalModels' embeddings, not as a set. Smallest first (#745): MiniLM (Apache-2.0, 22M
        // parameters) and BGE small (MIT, 33M), English, 384 dimensions, no prefixes; nomic-embed-text (Apache-2.0,
        // 137M), English, 768, with search_query: / search_document: prefixes; then the multilingual ones, Qwen3
        // Embedding (Apache-2.0), the default, which takes an instruction on queries, and BGE-M3 (MIT), which takes no
        // prefix, and puts a text and its translation close
        l.add(ModelSet.of("all-minilm-l6-v2", Kind.EMBEDDING, "all-MiniLM-L6-v2", "llama.cpp",
                ALL_MINILM.part("gguf", "all-MiniLM-L6-v2.Q8_0.gguf",
                        "e5ec722e8c82dc4ffaf965175ca472f5da3f97b695590b5b0780bdbfa29bcaf3")));
        l.add(ModelSet.of("bge-small-en-v1.5", Kind.EMBEDDING, "BGE small (English) v1.5", "llama.cpp",
                BGE_SMALL.part("gguf", "bge-small-en-v1.5-q8_0.gguf",
                        "f046db1dc724cf4f6f0a0c5917e922823b73eb1d27b8f9a9c2797f7866974804")));
        l.add(ModelSet.of("nomic-embed-text-v1.5", Kind.EMBEDDING, "nomic-embed-text v1.5", "llama.cpp",
                NOMIC_EMBED.part("gguf", "nomic-embed-text-v1.5.Q8_0.gguf", "3e24342164b3d94991ba9692fdc0dd08e3fd7362e0aacc396a9a5c54a544c3b7")));
        l.add(ModelSet.of("qwen3-embedding-0.6b", Kind.EMBEDDING, "Qwen3 Embedding 0.6B", "llama.cpp",
                QWEN3_EMBEDDING.part("gguf", "Qwen3-Embedding-0.6B-Q8_0.gguf", "06507c7b42688469c4e7298b0a1e16deff06caf291cf0a5b278c308249c3e439")));
        l.add(ModelSet.of("bge-m3", Kind.EMBEDDING, "BGE-M3", "llama.cpp",
                BGE_M3.part("gguf", "bge-m3-q8_0.gguf", "aa473d51f451a22f0fcf39ba3330c14bed38a385712b1113440f69df4047a173")));

        // reranking (llama.cpp, rank pooling with a classifier head): LlamaModel.Weights.QWEN3_RERANKER_0_6B, which
        // LocalRuntime.RERANKERS reads from here; loaded by name through LocalModels as the embedding sets are, not as
        // a set (#745). Qwen3-Reranker 0.6B (Apache-2.0) scores how well each document answers a query, 0 to 1, with the
        // web-search instruction its GGUF's rerank template writes
        l.add(ModelSet.of("qwen3-reranker-0.6b", Kind.RERANK, "Qwen3 Reranker 0.6B", "llama.cpp",
                QWEN3_RERANKER.part("gguf", "qwen3-reranker-0.6b-q8_0.gguf", "22c9979ce4fbcdc5acdc310c6641c32797eff1aa980b8f7a2db8a8ea23429a48")));

        // speech (llama.cpp text to speech): TtsModel.Weights.KOKORO, the default voice model
        l.add(ModelSet.of("kokoro", Kind.SPEECH, "Kokoro 82M", "llama.cpp",
                KOKORO.part("gguf", "Kokoro-82M-F32.gguf", "be19298184f1a2577eb20e4689f1e2b315cbf474c39e113f192991fef3c85c6e"),
                KOKORO.part("mmproj", "mmproj-Kokoro-82M-F16.gguf", "071d20f53b7c5d64b08a24bff5dfb77c2ea0df843a7c6c2356998a735ec6929d")));
        // ZONOS3-Mini (TtsModel.Weights.ZONOS3): 27 voices, the British and Irish English ones among them; 44.1 kHz
        l.add(ModelSet.of("zonos3-mini", Kind.SPEECH, "ZONOS3-Mini", "llama.cpp",
                ZONOS3.part("gguf", "ZONOS3-Mini-Q8_0.gguf", "60568efc88e2f9231f4f5c061e246421f575986642d72ab9ae68f77d6cf76be4"),
                ZONOS3.part("mmproj", "mmproj-ZONOS3-Mini-F32.gguf", "aeeb92325b4b6927bef656390b78e1246148065f947d8b59c2663557a809414d")));
        // VoxCPM2 (TtsModel.Weights.VOXCPM2): no fixed voices; a description in parentheses before the text designs one
        l.add(ModelSet.of("voxcpm2", Kind.SPEECH, "VoxCPM2 2B", "llama.cpp",
                VOXCPM2.part("gguf", "VoxCPM2-Q8_0.gguf", "b09cd3afab454f23922632fd474aa0d5d667e128e8bf36e81e77ec7e71fac64b"),
                VOXCPM2.part("mmproj", "mmproj-VoxCPM2-BF16.gguf", "2d0be367461d11e12a8544487491936a8f1d61d70d5313bb25dd50a4693be2ee")));
        // LFM3-Audio 2B (TtsModel.Weights.LFM3_AUDIO): voices "female" (the default) and "male"; 24 kHz. The same files
        // hear speech too, as lfm3-audio-asr. Not open source (LFM3_LICENSE)
        l.add(ModelSet.of("lfm3-audio", Kind.SPEECH, "LFM3-Audio 2B", "llama.cpp", LFM3_GGUF, LFM3_MMPROJ)
                .withLicense(LFM3_LICENSE));

        // speech to text (whisper.cpp): WhisperModel.Weights
        l.add(ModelSet.of("whisper-large-v3-turbo", Kind.TRANSCRIPTION, "Whisper large-v3-turbo (5-bit)", "whisper.cpp",
                WHISPER.part("model", "ggml-large-v3-turbo-q5_0.bin", "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2"))
                .withAliases("transcription:whisper-large-v3-turbo"));
        l.add(ModelSet.of("whisper-base.en", Kind.TRANSCRIPTION, "Whisper base.en", "whisper.cpp",
                WHISPER.part("model", "ggml-base.en.bin", "a03779c86df3323075f5e796cb2ce5029f00ec8869eee3fdfb897afe36c6d002"))
                .withAliases("transcription:whisper-base.en"));
        // speech to text (llama.cpp with mtmd): LlamaModel.Weights.QWEN3_ASR_*. Text only, with no word times; about
        // twice Whisper large-v3-turbo's speed at 0.6B, in the speech-to-text guide's comparison
        l.add(ModelSet.of("qwen3-asr-0.6b", Kind.TRANSCRIPTION, "Qwen3-ASR 0.6B", "llama.cpp",
                QWEN3_ASR_0_6B.part("gguf", "Qwen3-ASR-0.6B-Q8_0.gguf", "05c9e10cecb37f6fc0cac0e786195dba82f12c15021f0b8a09473dbf3b6f090d"),
                QWEN3_ASR_0_6B.part("mmproj", "mmproj-Qwen3-ASR-0.6B-Q8_0.gguf", "3b5e371a03e7d14bc1b5a66f38ff3c5eec3a99b3f96deb72b3814da9adafb16d"))
                .withAliases("transcription:qwen3-asr-0.6b"));
        l.add(ModelSet.of("qwen3-asr-1.7b", Kind.TRANSCRIPTION, "Qwen3-ASR 1.7B", "llama.cpp",
                QWEN3_ASR_1_7B.part("gguf", "Qwen3-ASR-1.7B-Q8_0.gguf", "cd5f5ce9d7c9c03ff47d54d7f2726e63a39e61e3001640c5d08b6e4d3aed1e6d"),
                QWEN3_ASR_1_7B.part("mmproj", "mmproj-Qwen3-ASR-1.7B-Q8_0.gguf", "24eaf9a96fa94fe36ed0c1de68d44cccdb3f2229ee614e5b1b5bab951bc37883"))
                .withAliases("transcription:qwen3-asr-1.7b"));
        // LlamaModel.Weights.LFM3_AUDIO: lfm3-audio's files, heard with LFM3's own prompt (SpeechRecognition.Recogniser),
        // each piece after 0.5 s of silence. Text only; takes a language. Its id names the use, as lfm3-audio is the
        // speech set's; Studio knows it as transcription:lfm3-audio
        l.add(ModelSet.of("lfm3-audio-asr", Kind.TRANSCRIPTION, "LFM3-Audio 2B (speech to text)", "llama.cpp", LFM3_GGUF, LFM3_MMPROJ)
                .withLicense(LFM3_LICENSE).withAliases("transcription:lfm3-audio"));

        // image (stable-diffusion.cpp)
        l.add(ModelSet.of("flux2-klein", Kind.IMAGE, "FLUX.2 [klein] base 4B", "stable-diffusion.cpp",
                FLUX2_KLEIN.part("diffusion_model", "flux-2-klein-base-4b-fp8.safetensors", "44bab3a86fe98b85d21dd2a4729ebdc3ae51fb8a39f76e457e18c724219e6840"),
                FLUX2_DEV.part("vae", "split_files/vae/flux2-vae.safetensors", "d64f3a68e1cc4f9f4e29b6e0da38a0204fe9a49f2d4053f0ec1fa1ca02f9c4b5"),
                Z_IMAGE.part("llm", "split_files/text_encoders/qwen_3_4b.safetensors", "6c671498573ac2f7a5501502ccce8d2b08ea6ca2f661c458e708f36b36edfc5a"))
                .withAliases("image:flux2-klein"));
        // FLUX 3 Image Klein: distilled, 16 steps without guidance; the FLUX.2 VAE, and Qwen3-VL 4B as its text
        // encoder, the qwen3-vl-4b chat set's file (stable-diffusion.cpp's docs/models/flux3.md)
        l.add(ModelSet.of("flux3-klein", Kind.IMAGE, "FLUX 3 Image Klein", "stable-diffusion.cpp",
                FLUX3_KLEIN.part("diffusion_model", "flux3-image-klein-Q8_0.gguf", "8b71ffd749bcacbd50cc0acca4f2d31a044c94412743e1e780db99bf13f89752"),
                FLUX2_DEV.part("vae", "split_files/vae/flux2-vae.safetensors", "d64f3a68e1cc4f9f4e29b6e0da38a0204fe9a49f2d4053f0ec1fa1ca02f9c4b5"),
                QWEN3_VL.part("llm", "Qwen3VL-4B-Instruct-Q4_K_M.gguf", "66358cb18bb6b3b1b6675aa412c7a88ef01d228f481184d13668e5201c730a0a"))
                .withLicense(FLUX_KOMMUNITY_LICENSE).withAliases("image:flux3-klein").withOptional(FLUX3_UPSAMPLER));
        l.add(ModelSet.of("qwen-image", Kind.IMAGE, "Qwen-Image 2512", "stable-diffusion.cpp",
                QWEN_IMAGE.part("diffusion_model", "split_files/diffusion_models/qwen_image_2512_fp8_e4m3fn.safetensors", "5dc80554d5d83390046a2f4a94ece06afb7700bf7b0aaf8bde9769793875876b"),
                QWEN_IMAGE_VAE, QWEN_VL)
                .withAliases("image:qwen-image-2512"));
        l.add(ModelSet.of("qwen-image-edit", Kind.IMAGE, "Qwen-Image-Edit 2511", "stable-diffusion.cpp",
                QWEN_IMAGE_EDIT.part("diffusion_model", "split_files/diffusion_models/qwen_image_edit_2511_bf16.safetensors", "ae42d927b5fac4f278b9a894554c727e619727a63622976f2d95625be4bce08c"),
                QWEN_IMAGE_VAE, QWEN_VL)
                .withAliases("image:qwen-image-edit"));
        // Z-Image Turbo: distilled, 8 steps at CFG 1; the FLUX.1 VAE, and the Qwen3 4B text encoder klein uses too
        l.add(ModelSet.of("z-image-turbo", Kind.IMAGE, "Z-Image Turbo", "stable-diffusion.cpp",
                Z_IMAGE.part("diffusion_model", "split_files/diffusion_models/z_image_turbo_bf16.safetensors", "2407613050b809ffdff18a4ac99af83ea6b95443ecebdf80e064a79c825574a6"),
                Z_IMAGE.part("vae", "split_files/vae/ae.safetensors", "afc8e28272cd15db3919bacdb6918ce9c1ed22e96cb12c4d5ed0fba823529e38"),
                Z_IMAGE.part("llm", "split_files/text_encoders/qwen_3_4b.safetensors", "6c671498573ac2f7a5501502ccce8d2b08ea6ca2f661c458e708f36b36edfc5a"))
                .withAliases("image:z-image-turbo"));
        // ERNIE-Image-Turbo (Baidu): distilled, 8 steps at CFG 1; the FLUX.2 VAE klein uses, and a Ministral 3 3B encoder
        l.add(ModelSet.of("ernie-image-turbo", Kind.IMAGE, "ERNIE-Image-Turbo", "stable-diffusion.cpp",
                ERNIE.part("diffusion_model", "ernie-image-turbo-Q8_0.gguf", "c90af9c9a2cf6f7d0404c3fb17e84391c59b240362284f702168f8d71cfeba5d"),
                FLUX2_DEV.part("vae", "split_files/vae/flux2-vae.safetensors", "d64f3a68e1cc4f9f4e29b6e0da38a0204fe9a49f2d4053f0ec1fa1ca02f9c4b5"),
                MINISTRAL.part("llm", "Ministral-3-3B-Instruct-2512-Q8_0.gguf", "920163471715241a9d99367d507e2ad94d1ebc34d0d169d25e5d97a49ec72556"))
                .withAliases("image:ernie-image-turbo"));

        // songs (acestep.cpp, yue2.cpp). "ace-step" is the CLI's: turbo with the 4B lyric LM.
        Part aceEncoder = ACE.part("text_encoder", "Qwen3-Embedding-0.6B-Q8_0.gguf", "972f23255e46adfe744a0eb9a0039f3c63988f65753b0968d776e8b27168c321");
        Part aceVae = ACE.part("vae", "vae-BF16.gguf", "0599862ac5d15cd308e1d2e368373aea6c02e25ebd1737ad4a4562a0901b0ef8");
        Part aceLm = ACE.part("lm", "acestep-5Hz-lm-4B-Q8_0.gguf", "972f91147a167f0c041f1b158d67985a82c0f6a852e68cdf70e46030cf08b1bc");
        Part turbo = ACE.part("dit", "acestep-v15-turbo-Q8_0.gguf", "288f708a61cfc241013a98a62f98ba331f83fe34d0d3559acdd9b0f6a2f7cd6b"), xlTurbo = ACE.part("dit", "acestep-v15-xl-turbo-Q8_0.gguf", "4f1044fb646374fb5730e10f64325766883eb2fc02a643c1b403f2d61f39dc19");
        l.add(ModelSet.of("ace-step-turbo", Kind.SONG, "ACE-Step 1.5 turbo", "acestep.cpp", aceEncoder, turbo, aceVae)
                .withAliases("song:acestep-turbo"));
        l.add(ModelSet.of("ace-step", Kind.SONG, "ACE-Step 1.5 turbo + 4B LM", "acestep.cpp", aceLm, aceEncoder, turbo, aceVae)
                .withAliases("song:acestep-turbo-lm4b"));
        l.add(ModelSet.of("ace-step-xl-turbo", Kind.SONG, "ACE-Step 1.5 XL turbo", "acestep.cpp", aceEncoder, xlTurbo, aceVae)
                .withAliases("song:acestep-xl-turbo"));
        l.add(ModelSet.of("ace-step-xl", Kind.SONG, "ACE-Step 1.5 XL turbo + 4B LM", "acestep.cpp", aceLm, aceEncoder, xlTurbo, aceVae));
        l.add(ModelSet.of("yue2", Kind.SONG, "YuE2 3B", "yue2.cpp",
                YUE2.part("model", "YuE2-3B-Q8_0.gguf", "41121ce97786d7795a325bcf123ca196956c03bb252c9e75384cfc1f2fc19e6b"),
                YUE2.part("vae", "YuE2-Vae-F32.gguf", "93e49dfb1970e89ad64cacb17cf13b5d05f6bb30ef7ed3adae3050bcb728638a"))
                .withLicense(YUE2_LICENSE).withAliases("song:yue2-3b"));

        // video (stable-diffusion.cpp): VideoClip's files. Lightricks gates the repo: accept its terms and set HF_TOKEN.
        Map<String, String> ltxTransformer = Map.of(
                "distilled", "c4279eeff115cbeaca494bd2183e7d768c38fe85a184dc6afbb7159157c44334",
                "dev", "2edbdb4465cd6c3b532cd67a31ddb38a63e97dcad20be3729675e2a4e8caf92b");
        for (String variant : List.of("distilled", "dev")) {
            l.add(ModelSet.of("ltx-2.5-" + variant, Kind.VIDEO, "LTX-2.5 22B" + (variant.equals("distilled") ? " (recommended)" : " dev (experimental)"), "stable-diffusion.cpp",
                    LTX.part("diffusion_model", "diffusion_models/ltx-2.5-22b-" + variant + "-transformer-comfy-int8-convrot.safetensors",
                            ltxTransformer.get(variant)),
                    LTX.part("llm", "text_encoders/gemma4-12b-with-proj-ltx-2.5-comfy-int8-convrot.safetensors",
                            "6ce688a0aa98a5fa36a9f1e6c3f42152a498cc2b53ee8c15674c64244f91487f"),
                    LTX.part("vae", "vae/ltx-2.5-video-vae-conv-bf16.safetensors", "685b06ee3d9b2039647698fc4ea33175112462fc374e2777312c907897dfce8d"),
                    LTX.part("audio_vae", "vae/ltx-2.5-audio-vae-bf16.safetensors", "c52733d37f6a7fb7949c3dc0fb468c6cb2169e4d836983a73babb9f0d54837a5"),
                    LTX.part("upscaler", "latent_upscale_models/ltx-2.5-latent-spatial-upscaler-x2-bf16-1.0.safetensors",
                            "eb5a71fe4068ee87ccdb1c3aa635e547ca76bd2d30ae20ae889f2c325c0677e8"))
                    .withGated(true).withAliases("video:ltx-2.5-" + variant));
        }
        // detection and segmentation (ONNX Runtime): fornax-onnx's VisionWeights. Full precision: what the eval checked
        l.add(ModelSet.of("grounding-dino-tiny", Kind.DETECTION, "Grounding DINO tiny", "onnxruntime",
                GROUNDING_DINO_TINY.part("model", "onnx/model.onnx", "267c8b00d269dc2dda0d8592812d3027abd5fb59f1cabf8e3d56f8fdf07f68ec"),
                GROUNDING_DINO_TINY.part("tokenizer", "tokenizer.json", "d241a60d5e8f04cc1b2b3e9ef7a4921b27bf526d9f6050ab90f9267a1f9e5c66"))
                .withLicense(ONNX_COMMUNITY_LICENSE));
        l.add(ModelSet.of("sam2.1-tiny", Kind.SEGMENTATION, "SAM 2.1 tiny", "onnxruntime",
                SAM2_1_TINY.part("encoder", "onnx/vision_encoder.onnx", "4f30aacd3aaefbca81a0b7fe4c1fc96345570ea0a6f80ced599493d1b3be2e8c"),
                SAM2_1_TINY.part("encoder data", "onnx/vision_encoder.onnx_data", "e83df9866a5afe68ea7f0f721f18f65137fc3acbf0da1c74e946d363e09c69cc"),
                SAM2_1_TINY.part("decoder", "onnx/prompt_encoder_mask_decoder.onnx", "874414704c5d686db7d206a35f6e15d26563d50c8c4468fccc6739bd7e491dcf"),
                SAM2_1_TINY.part("decoder data", "onnx/prompt_encoder_mask_decoder.onnx_data", "e9874d900dd4134ed60eab1e97910327c2419e0b2954485d8fd6e7f1a1470f47"))
                .withLicense(ONNX_COMMUNITY_LICENSE));
        l.add(ModelSet.of("sam2.1-small", Kind.SEGMENTATION, "SAM 2.1 small", "onnxruntime",
                SAM2_1_SMALL.part("encoder", "onnx/vision_encoder.onnx", "aacf1f7137bb6fffcf6bf166abcfabe28f57a76059254f3fb611c4a64a208119"),
                SAM2_1_SMALL.part("encoder data", "onnx/vision_encoder.onnx_data", "260fd1f0a34e72a3dc79a739e563b4facc0ba75504818b433a1f808e66637456"),
                SAM2_1_SMALL.part("decoder", "onnx/prompt_encoder_mask_decoder.onnx", "079c59b261f723ff5c6a125e69b0170a957b21c58738c28d2b0394ecd0587d7f"),
                SAM2_1_SMALL.part("decoder data", "onnx/prompt_encoder_mask_decoder.onnx_data", "f9e59a584ab8ced21fa812c211bc01084204db1c9e92a5ef4fb3a49972b4e864"))
                .withLicense(ONNX_COMMUNITY_LICENSE));
        // Florence-2 base: detection without labels, captions and text reading, a task prompt each (fornax-onnx's
        // Florence2). fp32, the precision checked against transformers: the vision encoder, the token embeddings, the
        // text encoder, and the decoder with and without its cache in one file; the tokenizer, and the preprocessing
        // and generation settings it reads
        l.add(ModelSet.of("florence-2-base", Kind.DETECTION, "Florence-2 base", "onnxruntime",
                FLORENCE_2_BASE.part("vision", "onnx/vision_encoder.onnx", "2c7464fce495ea43b415b48afe7dbe84a9ebbe0cfe3c31fdd81c6dd66b39ff75"),
                FLORENCE_2_BASE.part("embed", "onnx/embed_tokens.onnx", "fec0fd20276af861afb6a23a11544bf1378c05e2a41001b610cc281e244c4b20"),
                FLORENCE_2_BASE.part("encoder", "onnx/encoder_model.onnx", "b155b5a0e56a4244c62060751bb1b70dfe481015d0dbfa6d19b1912d9e58da0d"),
                FLORENCE_2_BASE.part("decoder", "onnx/decoder_model_merged.onnx", "6d6e1266d7f94f5d4ec9cc07d9c1f7b3e47049c9b0de7bbe82a91e62dfd152af"),
                FLORENCE_2_BASE.part("tokenizer", "tokenizer.json", "d69dcdb2323e124ac4f800cb9863ddccea0d7bb11e16125e8df3bd60f2f8aeac"),
                FLORENCE_2_BASE.part("preprocessor", "preprocessor_config.json", "c892857e34a7082284983a7717717d39c9bf7e574f1f41d80d4c918c97502efa"),
                FLORENCE_2_BASE.part("generation", "generation_config.json", "25dc666f44506e0a63f5de2d191e5809b251527b282ff4951fad9840556407b3"))
                .withLicense(FLORENCE_2_LICENSE));
        // voice activity detection (whisper.cpp): WhisperModel.VadWeights.SILERO_V6_2_0, the version whisper.cpp's README
        // uses. Under 1 MB; WhisperModel.Options.withVad (fornax transcribe --vad) transcribes only the speech it finds
        l.add(ModelSet.of("silero-vad", Kind.VAD, "Silero VAD v6.2.0", "whisper.cpp",
                WHISPER_VAD.part("model", "ggml-silero-v6.2.0.bin", "2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987")));
        Set<String> ids = l.stream().map(ModelSet::id).collect(Collectors.toSet());
        if (!ids.containsAll(CAPABILITIES.keySet()))   // an entry left behind by a set renamed or removed
            throw new IllegalStateException("ModelCatalog.CAPABILITIES names sets the catalogue hasn't: "
                    + CAPABILITIES.keySet().stream().filter(id -> !ids.contains(id)).sorted().toList());
        return l.stream().map(m -> {
            Set<Capability> c = CAPABILITIES.get(m.id());
            if (c == null) throw new IllegalStateException(m.id() + " declares no capabilities in ModelCatalog.CAPABILITIES");
            return m.withCapabilities(c.toArray(Capability[]::new));
        }).toList();
    }
}
