package org.fornax4j.studio;

import org.fornax4j.api.Capability;
import org.fornax4j.hub.GgufHeader;
import org.fornax4j.hub.GgufHeaderTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.llama.LlamaModel;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CatalogTest {
    @TempDir Path root;

    /** A catalogue file's snapshot is its pinned commit's, as a pull makes it; any other file's is {@code snapshot}. */
    static String pinned(String repo, String path, String snapshot) {
        return ModelCatalog.source(repo, path).map(ModelSet.Source::revision).orElse(snapshot);
    }

    private void file(String repo, String snapshot, String path, int bytes) throws Exception {
        Path p = root.resolve("models--" + repo.replace("/", "--")).resolve("snapshots").resolve(pinned(repo, path, snapshot)).resolve(path);
        Files.createDirectories(p.getParent());
        Files.write(p, new byte[bytes]);
    }

    @Test void findsChatModelsButNotTheSongEnginesOrEmbedders() throws Exception {
        bytes("Qwen/Qwen3-0.6B-GGUF", "a", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        bytes("Qwen/Qwen3-0.6B-GGUF", "b", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());  // the same file in a second snapshot
        bytes("big/Model-GGUF", "a", "q4/Model-Q4-00001-of-00002.gguf", ModelFiles.chat(5));
        file("big/Model-GGUF", "a", "q4/Model-Q4-00002-of-00002.gguf", 7);   // its header isn't read: the first part's says
        file("Serveurperso/ACE-Step-1.5-GGUF", "a", "acestep-v15-turbo-Q8_0.gguf", 1);
        file("some/Embedder-GGUF", "a", "Qwen3-Embedding-0.6B-Q8_0.gguf", 1);
        file("some/safetensors", "a", "model.safetensors", 1);

        List<Catalog.Model> chat = new Catalog(root).chatModels();
        assertEquals(List.of("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf", "chat:big/Model-GGUF/q4/Model-Q4-00001-of-00002.gguf"),
                chat.stream().map(Catalog.Model::id).sorted().toList());
        var sharded = chat.stream().filter(m -> m.id().contains("big")).findFirst().orElseThrow();
        assertEquals(ModelFiles.chat(5).length + 7, sharded.sizeBytes());
        assertEquals("Model-Q4", sharded.name());
        assertTrue(sharded.available());
    }

    @Test void aChatModelInSeveralSnapshotsIsRefsMains() throws Exception {
        bytes("some/Model-GGUF", "a", "Model-Q4.gguf", ModelFiles.chat(3));
        bytes("some/Model-GGUF", "b", "Model-Q4.gguf", ModelFiles.chat(5));
        Path refs = root.resolve("models--some--Model-GGUF/refs");
        Files.createDirectories(refs);
        Files.writeString(refs.resolve("main"), "b");

        List<Catalog.Model> chat = new Catalog(root).chatModels();
        assertEquals(List.of("chat:some/Model-GGUF/Model-Q4.gguf"), chat.stream().map(Catalog.Model::id).toList());
        assertEquals(ModelFiles.chat(5).length, chat.get(0).sizeBytes(), "refs/main's snapshot, not the first in order");
    }

    @Test void speechModelsAreNotChatModelsThoughTheirArchitectureIs() throws Exception {
        // Soprano (text to speech) is a qwen3 GGUF; its projector makes audio. Qwen3-ASR's takes audio.
        bytes("Qwen/Qwen3-0.6B-GGUF", "a", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        bytes("ggml-org/Soprano-1.1-80M-GGUF", "a", "Soprano-1.1-80M-F32.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));
        bytes("ggml-org/Soprano-1.1-80M-GGUF", "a", "mmproj-Soprano-1.1-80M-F16.gguf",
                GgufHeaderTest.gguf("clip.has_gen_audio_encoder", true, "clip.gen.audio.projector_type", "soprano"));
        bytes("ggml-org/Qwen3-ASR-1.7B-GGUF", "a", "Qwen3-ASR-1.7B-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3vl", "tokenizer.ggml.model", "gpt2"));
        bytes("ggml-org/Qwen3-ASR-1.7B-GGUF", "a", "mmproj-Qwen3-ASR-1.7B-Q8_0.gguf",
                GgufHeaderTest.gguf("clip.has_audio_encoder", true, "clip.audio.projector_type", "qwen3a"));
        // An audio chat model hears (and here speaks) but chats too: it's in Chat as well.
        bytes("LiquidAI/LFM3-Audio-2B-GGUF", "a", "LFM3-Audio-2B-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "lfm3", "tokenizer.ggml.model", "gpt2"));
        bytes("LiquidAI/LFM3-Audio-2B-GGUF", "a", "mmproj-LFM3-Audio-2B-F16.gguf", GgufHeaderTest.gguf("clip.has_audio_encoder", true,
                "clip.audio.projector_type", "lfm3a", "clip.has_gen_audio_encoder", true, "clip.gen.audio.projector_type", "lfm3a_gen"));
        // An Orpheus-shaped TTS model (llama, no card tags) in a quant's folder, its projector at the snapshot's root,
        // as fornax list and the server tell it (#736)
        bytes("someone/orpheus-GGUF", "a", "Q8_0/orpheus-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "llama", "tokenizer.ggml.model", "llama"));
        bytes("someone/orpheus-GGUF", "a", "mmproj-orpheus-F16.gguf", GgufHeaderTest.gguf("clip.has_gen_audio_encoder", true));
        // A vision model kept outside the vision presets still chats.
        bytes("some/Vision-GGUF", "a", "Vision-Q4_K_M.gguf", GgufHeaderTest.gguf("general.architecture", "gemma3", "tokenizer.ggml.model", "gpt2"));
        bytes("some/Vision-GGUF", "a", "mmproj-F16.gguf", GgufHeaderTest.gguf("clip.has_vision_encoder", true));

        assertEquals(List.of("chat:LiquidAI/LFM3-Audio-2B-GGUF/LFM3-Audio-2B-Q8_0.gguf", "chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf",
                        "chat:some/Vision-GGUF/Vision-Q4_K_M.gguf"),
                new Catalog(root).chatModels().stream().map(Catalog.Model::id).sorted().toList());
    }

    /**
     * A text encoder an image or video model uses is no chat model, whatever its name says (fornax-studio#152, #589):
     * every architecture of the rule lookups and the server share ({@link GgufHeader#ENCODER_ARCHITECTURES}, #590).
     */
    @Test void textEncodersAreNotChatModels() throws Exception {
        bytes("Qwen/Qwen3-0.6B-GGUF", "a", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        bytes("city96/umt5-xxl-encoder-gguf", "a", "umt5-xxl-encoder-Q8_0.gguf",
                GgufHeaderTest.gguf("general.architecture", "t5encoder", "tokenizer.ggml.model", "t5"));
        for (String arch : GgufHeader.ENCODER_ARCHITECTURES)
            bytes("some/" + arch + "-GGUF", "a", arch + "-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", arch));
        // an embedding model's encoder with no pooling type (an older MiniLM conversion), whose name doesn't say "embed" (#748)
        bytes("someone/all-MiniLM-L6-v2-GGUF", "a", "all-MiniLM-L6-v2-Q8_0.gguf",
                GgufHeaderTest.gguf("general.architecture", "bert", "tokenizer.ggml.model", "bert"));
        assertEquals(List.of("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf"),
                new Catalog(root).chatModels().stream().map(Catalog.Model::id).toList());
    }

    /** An embedding model or reranker whose file name doesn't say so is told by its header's pooling type. */
    @Test void embeddersAndRerankersAreNotChatModelsWhateverTheirNames() throws Exception {
        bytes("Qwen/Qwen3-0.6B-GGUF", "a", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        bytes("some/bge-m3-GGUF", "a", "bge-m3-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L));
        bytes("some/Scorer-GGUF", "a", "Scorer-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L));
        // a split GGUF: only its first part has the metadata, the rest their split keys
        bytes("some/Big-Embedder-GGUF", "a", "Big-Q8_0-00001-of-00002.gguf",
                GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 3L, "split.count", 2));
        bytes("some/Big-Embedder-GGUF", "a", "Big-Q8_0-00002-of-00002.gguf", GgufHeaderTest.gguf("split.count", 2));
        assertEquals(List.of("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf"),
                new Catalog(root).chatModels().stream().map(Catalog.Model::id).toList());
    }

    /** A stem-separation model (HTDemucs) has no pooling type, but its stems.cpp header says it is no chat model. */
    @Test void stemsModelsAreNotChatModels() throws Exception {
        bytes("Qwen/Qwen3-0.6B-GGUF", "a", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        bytes("thepatch/htdemucs-GGUF", "a", "htdemucs-42M-v1.0-F32.gguf",
                GgufHeaderTest.gguf("general.architecture", "htdemucs", "stems.model", "htdemucs", "stems.samplerate", 44100));
        bytes("some/Separators-GGUF", "a", "kim-F16.gguf", GgufHeaderTest.gguf("general.architecture", "mel_band_roformer",
                "stems.model", "mel_band_roformer_kim"));
        assertEquals(List.of("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf"),
                new Catalog(root).chatModels().stream().map(Catalog.Model::id).toList());
    }

    /** A listing reads a file's header once, and again only when its size or modified time says it changed. */
    @Test void aHeaderIsReadAgainOnlyWhenItsFileChanges() throws Exception {
        bytes("some/Neutral-GGUF", "a", "Neutral-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 3L, "tokenizer.ggml.model", "gpt2"));
        Path file = root.resolve("models--some--Neutral-GGUF/snapshots").resolve(pinned("some/Neutral-GGUF", "Neutral-Q8_0.gguf", "a"))
                .resolve("Neutral-Q8_0.gguf");
        var catalog = new Catalog(root);
        assertEquals(List.of(), catalog.chatModels(), "an embedder isn't a chat model");
        var then = Files.getLastModifiedTime(file);
        // the same size and time, but not a pooling type any more: the header kept from the first listing still says embedder
        byte[] chat = GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.notpool_type", 3L, "tokenizer.ggml.model", "gpt2");
        assertEquals(Files.size(file), chat.length);
        Files.write(file, chat);
        Files.setLastModifiedTime(file, then);
        assertEquals(List.of(), catalog.chatModels(), "not read again");
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(then.toMillis() + 60_000));
        assertEquals(List.of("chat:some/Neutral-GGUF/Neutral-Q8_0.gguf"), catalog.chatModels().stream().map(Catalog.Model::id).toList(),
                "read again once it changed");
    }

    private void bytes(String repo, String snapshot, String path, byte[] content) throws Exception {
        Path p = root.resolve("models--" + repo.replace("/", "--")).resolve("snapshots").resolve(pinned(repo, path, snapshot)).resolve(path);
        Files.createDirectories(p.getParent());
        Files.write(p, content);
    }

    /**
     * A chat model in the cache whose card, pulled beside it, says it is a text encoder for image models stays a chat
     * model, with the image presets its shape fits ({@code textEncoderFor}, #758); any other has none.
     */
    @Test void aTextEncoderStaysAChatModelAndSaysWhichImagePresetsTakeIt() throws Exception {
        byte[] qwen3vl = GgufHeaderTest.gguf("general.architecture", "qwen3vl", "qwen3vl.embedding_length", 2560L,
                "qwen3vl.block_count", 36L, "tokenizer.ggml.model", "gpt2");
        bytes("someone/Klein-TE-GGUF", "a", "te-Q4_K_M.gguf", qwen3vl);
        bytes("someone/Klein-TE-GGUF", "a", "README.md", "---\npipeline_tag: text-to-image\ntags: [text-encoder]\n---\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        bytes("someone/Small-TE-GGUF", "a", "te-Q4_K_M.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3",
                "qwen3.embedding_length", 1024L, "qwen3.block_count", 28L, "tokenizer.ggml.model", "gpt2"));
        bytes("someone/Small-TE-GGUF", "a", "README.md", "---\npipeline_tag: image-to-image\ntags:\n  - text-encoder\n---\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        bytes("someone/Chat-GGUF", "a", "c-Q4_K_M.gguf", qwen3vl);
        var catalog = new Catalog(root);
        Map<String, Catalog.Model> chat = new java.util.HashMap<>();
        for (var m : catalog.chatModels()) chat.put(m.id(), m);
        var te = chat.get("chat:someone/Klein-TE-GGUF/te-Q4_K_M.gguf");
        assertEquals(Catalog.Kind.chat, te.kind());
        assertEquals(List.of("image:flux3-klein"), catalog.textEncoderFor(te));
        assertEquals(List.of(), catalog.textEncoderFor(chat.get("chat:someone/Small-TE-GGUF/te-Q4_K_M.gguf")));
        assertNull(catalog.textEncoderFor(chat.get("chat:someone/Chat-GGUF/c-Q4_K_M.gguf")), "no card: none");
        assertNull(catalog.textEncoderFor(catalog.imagePresets().get(0)), "an image preset is none");
        // every image preset a text encoder names is one the studio lists
        var presets = catalog.imagePresets().stream().map(Catalog.Model::id).toList();
        assertTrue(presets.containsAll(Catalog.presetIds(org.fornax4j.hub.ModelCatalog.of(ModelSet.Kind.IMAGE))), presets.toString());
    }

    /**
     * FLUX 3 Image Klein's prompt upsampler (#773), an optional part of its set, is none of Studio's: its GGUF on disk
     * is no chat model (its header is a chat model's), and the image preset is its three files, sized without it.
     */
    @Test void theUpsamplerIsNoChatModelAndNotPartOfTheImagePreset() throws Exception {
        var klein = org.fornax4j.hub.ModelCatalog.require("flux3-klein");
        for (var p : klein.parts()) file(p.primary().repo(), "a", p.primary().file(), 2);
        for (var p : klein.optionalGroup("pup").orElseThrow().parts())
            bytes(p.primary().repo(), "a", p.primary().file(), ModelFiles.chat());
        bytes("Qwen/Qwen3-0.6B-GGUF", "a", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        var catalog = new Catalog(root);
        assertEquals(List.of("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf"),
                catalog.chatModels().stream().map(Catalog.Model::id).toList());
        var preset = catalog.find("image:flux3-klein").orElseThrow();
        assertTrue(preset.available());
        assertEquals(6, preset.sizeBytes(), "its own three files");
        assertEquals(List.of("diffusion_model", "vae", "llm"), preset.parts().stream().map(Catalog.Part::role).toList());
    }

    @Test void aPresetIsAvailableOnlyWithAllItsFiles() throws Exception {
        String ace = "Serveurperso/ACE-Step-1.5-GGUF";
        file(ace, "a", "Qwen3-Embedding-0.6B-Q8_0.gguf", 1);
        file(ace, "a", "acestep-v15-turbo-Q8_0.gguf", 2);
        var catalog = new Catalog(root);
        assertFalse(catalog.find("song:acestep-turbo").orElseThrow().available());
        file(ace, "a", "vae-BF16.gguf", 3);
        var turbo = catalog.find("song:acestep-turbo").orElseThrow();
        assertTrue(turbo.available());
        assertEquals(6, turbo.sizeBytes());
        assertFalse(catalog.find("song:acestep-turbo-lm4b").orElseThrow().available());
        assertFalse(catalog.find("image:flux2-klein").orElseThrow().available());
    }

    @Test void yue2IsASongModelWithItsLicenseAndNotAChatModel() throws Exception {
        file("Serveurperso/YuE2-GGUF", "a", "YuE2-3B-Q8_0.gguf", 4);
        var catalog = new Catalog(root);
        assertFalse(catalog.find("song:yue2-3b").orElseThrow().available());
        file("Serveurperso/YuE2-GGUF", "a", "YuE2-Vae-F32.gguf", 5);
        var yue2 = catalog.find("song:yue2-3b").orElseThrow();
        assertTrue(yue2.available());
        assertEquals(9, yue2.sizeBytes());
        assertEquals("yue2.cpp", yue2.engine());
        assertTrue(yue2.license().startsWith("CC BY-NC 4.0"));
        assertTrue(catalog.chatModels().isEmpty());
    }

    /**
     * An image or video model's GGUF, a TTS model's and one whose header has no tokenizer are no chat models, by the
     * rule the server, the lookups and fornax pull share (#707, #706); a language model's beside them is.
     */
    @Test void diffusionTtsAndTokenizerlessGgufsAreNotChatModels() throws Exception {
        bytes("Qwen/Qwen3-0.6B-GGUF", "a", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        bytes("someone/LTX-Video-GGUF", "a", "ltx-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "ltxv"));
        bytes("someone/Flux-GGUF", "a", "flux1-dev-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "flux"));
        bytes("someone/Wan-GGUF", "a", "wan-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "wan"));
        bytes("someone/Z-Image-GGUF", "a", "z-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "lumina2"));
        bytes("someone/TTS-GGUF", "a", "tts-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "zonos3", "tokenizer.ggml.model", "gpt2"));
        bytes("someone/Odd-GGUF", "a", "odd-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3"));
        assertEquals(List.of("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf"),
                new Catalog(root).chatModels().stream().map(Catalog.Model::id).toList());
    }

    /**
     * A {@code .gguf} whose header can't be read (bytes that aren't a GGUF, or none) is no chat model, whatever its name:
     * llama.cpp couldn't load it. It is listed apart, with why, as {@code fornax list} says it is unknown (#715).
     */
    @Test void aGgufWhoseHeaderCantBeReadIsNoChatModelButListedWithWhy() throws Exception {
        bytes("Qwen/Qwen3-0.6B-GGUF", "a", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        bytes("acme/Blob-GGUF", "a", "Blob-Q4_K_M.gguf", ModelFiles.unreadable(100));
        bytes("acme/Empty-GGUF", "a", "Empty-Q4_K_M.gguf", ModelFiles.unreadable(0));
        var catalog = new Catalog(root);
        assertEquals(List.of("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf"), catalog.chatModels().stream().map(Catalog.Model::id).toList());
        assertEquals(List.of(
                        new Catalog.Unreadable("acme/Blob-GGUF", "Blob-Q4_K_M.gguf", path("acme/Blob-GGUF", "a", "Blob-Q4_K_M.gguf"),
                                "its GGUF header can't be read: Blob-Q4_K_M.gguf isn't a GGUF"),
                        new Catalog.Unreadable("acme/Empty-GGUF", "Empty-Q4_K_M.gguf", path("acme/Empty-GGUF", "a", "Empty-Q4_K_M.gguf"),
                                "its GGUF header can't be read: Empty-Q4_K_M.gguf isn't a GGUF")),
                catalog.unreadable());
        assertTrue(catalog.find("chat:acme/Blob-GGUF/Blob-Q4_K_M.gguf").isEmpty(), "nothing to load by its id");
    }

    /**
     * A chat model's header cut short (a download that stopped, a damaged copy) is unreadable too, though what comes
     * before the cut is a chat model's architecture: llama.cpp refuses it, so Studio doesn't offer it (#715).
     */
    @Test void aHeaderCutShortIsUnreadableToo() throws Exception {
        byte[] chat = ModelFiles.chat();
        bytes("acme/Cut-GGUF", "a", "Cut-Q4_K_M.gguf", java.util.Arrays.copyOf(chat, chat.length - 2));   // in its tokenizer's name
        // and cut after its tokenizer, in the table of tensors the header promises
        byte[] promised = ModelFiles.chat();
        java.nio.ByteBuffer.wrap(promised).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(8, 1);   // one tensor, not none
        bytes("acme/Tensorless-GGUF", "a", "Tensorless-Q4_K_M.gguf", promised);
        var catalog = new Catalog(root);
        assertEquals(List.of(), catalog.chatModels());
        assertEquals(List.of("acme/Cut-GGUF its GGUF header can't be read: cut short",
                        "acme/Tensorless-GGUF its GGUF header can't be read: cut short"),
                catalog.unreadable().stream().map(u -> u.repo() + " " + u.reason()).toList());
        assertEquals("qwen3", GgufHeader.architecture(catalog.header(path("acme/Cut-GGUF", "a", "Cut-Q4_K_M.gguf"))).orElse(null),
                "what comes before the cut is still read, for the rest of the scan");
    }

    /** A file Studio finds by its name (a projector, a song engine's, a split model's later parts) isn't read, so isn't listed. */
    @Test void onlyAFileThatWouldBeAChatModelIsListedAsUnreadable() throws Exception {
        file("acme/Model-GGUF", "a", "mmproj-F16.gguf", 10);
        file("acme/Model-GGUF", "a", "Model-Embedding-Q8_0.gguf", 10);
        bytes("acme/Model-GGUF", "a", "Model-Q4-00001-of-00002.gguf", ModelFiles.chat());
        file("acme/Model-GGUF", "a", "Model-Q4-00002-of-00002.gguf", 10);
        file("Serveurperso/ACE-Step-1.5-GGUF", "a", "acestep-v15-turbo-Q8_0.gguf", 10);
        var catalog = new Catalog(root);
        assertEquals(List.of("chat:acme/Model-GGUF/Model-Q4-00001-of-00002.gguf"), catalog.chatModels().stream().map(Catalog.Model::id).toList());
        assertEquals(List.of(), catalog.unreadable());
    }

    /**
     * A tensor name too long for llama.cpp makes a chat model's header unreadable, but a video model's (an LTX GGUF,
     * whose names stable-diffusion.cpp takes) is no chat model by what its header says, so isn't listed at all (#715).
     */
    @Test void aTensorNameTooLongForLlamaCppIsUnreadableOnlyInAChatModel() throws Exception {
        bytes("acme/Long-GGUF", "a", "Long-Q4_K_M.gguf", longTensorName(ModelFiles.chat()));
        bytes("acme/LTX-GGUF", "a", "ltx-Q8_0.gguf", longTensorName(GgufHeaderTest.gguf("general.architecture", "ltxv")));
        var catalog = new Catalog(root);
        assertEquals(List.of(), catalog.chatModels());
        assertEquals(List.of("acme/Long-GGUF its GGUF header can't be read: a tensor name of 70 bytes, longer than llama.cpp takes (63 at most)"),
                catalog.unreadable().stream().map(u -> u.repo() + " " + u.reason()).toList());
    }

    /** {@code header} with one tensor, whose name is 70 bytes: past llama.cpp's GGML_MAX_NAME. */
    private static byte[] longTensorName(byte[] header) {
        var b = java.nio.ByteBuffer.allocate(header.length + 8 + 70 + 4 + 8 + 4 + 8).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put(header).putLong(70).put("t".repeat(70).getBytes(StandardCharsets.US_ASCII))
                .putInt(1).putLong(1).putInt(0).putLong(0);
        b.putLong(8, 1);   // one tensor
        return b.array();
    }

    /** A file that can't be opened says why without where: the listing gives its path apart. */
    @Test void aFileThatCantBeOpenedIsUnreadableWithNoPathInWhy() throws Exception {
        bytes("acme/Locked-GGUF", "a", "Locked-Q4_K_M.gguf", ModelFiles.chat());
        Path locked = path("acme/Locked-GGUF", "a", "Locked-Q4_K_M.gguf");
        assumeTrue(locked.toFile().setReadable(false, false) && !Files.isReadable(locked), "permissions not enforced here");
        try {
            var catalog = new Catalog(root);
            assertEquals(List.of("its GGUF header can't be read: permission denied"),
                    catalog.unreadable().stream().map(Catalog.Unreadable::reason).toList());
        } finally {
            locked.toFile().setReadable(true, false);
        }
    }

    private Path path(String repo, String snapshot, String file) {
        return root.resolve("models--" + repo.replace("/", "--")).resolve("snapshots").resolve(pinned(repo, file, snapshot)).resolve(file);
    }

    @Test void ernieImagesDiffusionGgufIsNotAChatModelButItsMinistralEncoderIs() throws Exception {
        file("unsloth/ERNIE-Image-Turbo-GGUF", "a", "ernie-image-turbo-Q8_0.gguf", 4);
        bytes("unsloth/Ministral-3-3B-Instruct-2512-GGUF", "a", "Ministral-3-3B-Instruct-2512-Q8_0.gguf", ModelFiles.chat());
        file("Comfy-Org/flux2-dev", "a", "split_files/vae/flux2-vae.safetensors", 1);
        var catalog = new Catalog(root);
        // Ministral 3 3B Instruct chats in its own right, as well as encoding ERNIE's prompts.
        assertEquals(List.of("chat:unsloth/Ministral-3-3B-Instruct-2512-GGUF/Ministral-3-3B-Instruct-2512-Q8_0.gguf"),
                catalog.chatModels().stream().map(Catalog.Model::id).toList());
        assertTrue(catalog.find("image:ernie-image-turbo").orElseThrow().available());
    }

    @Test void ocria1IsOfferedInInspectWithThinkingOffAndItsLicenseNotAsAChatModel() throws Exception {
        file(LlamaModel.Weights.OCRIA_1.repo, "a", LlamaModel.Weights.OCRIA_1.modelFile, 4);
        file(LlamaModel.Weights.OCRIA_1.repo, "a", LlamaModel.Weights.OCRIA_1.mmprojFile, 1);
        var catalog = new Catalog(root);
        assertTrue(catalog.chatModels().isEmpty());
        var ocria = catalog.visionPresets().stream().filter(m -> m.id().equals("vision:ocria-1")).findFirst().orElseThrow();
        assertEquals(false, ocria.defaults().get("thinking"));
        assertEquals("Transcribe this page in markdown.", ocria.defaults().get("prompt"));
        assertTrue(ocria.license().contains("not open source"));
        assertEquals("vision:qwen3-vl-4b", catalog.visionPresets().getFirst().id());   // still the default
    }

    /** MedGemma alone has a frequency penalty in Inspect: greedy, it can list "Cannot assess for ..." to maxTokens (#832). */
    @Test void medgemmaAloneHasAFrequencyPenalty() {
        for (var m : new Catalog(root).visionPresets())
            assertEquals(m.id().equals("vision:medgemma-4b") ? Catalog.MEDGEMMA_FREQUENCY_PENALTY : null,
                    m.defaults().get("frequencyPenalty"), m.id());
    }

    /**
     * Catalogue defaults go by catalogue name alone (#835): a chat model found in the cache by its file has the chat
     * defaults and nothing of its set's own, though it is a catalogue set's file, as a GGUF by path or reference has
     * none anywhere. MedGemma's file is no chat model here at all; its vision preset, named medgemma-4b, has its penalty.
     */
    @Test void aCatalogueFileFoundByItsNameHasNoModelDefaults() throws Exception {
        bytes("Qwen/Qwen3-0.6B-GGUF", "a", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        bytes(LlamaModel.Weights.MEDGEMMA_4B.repo, "a", LlamaModel.Weights.MEDGEMMA_4B.modelFile, ModelFiles.chat());
        var catalog = new Catalog(root);
        var found = catalog.chatModels();
        assertEquals(List.of("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf"), found.stream().map(Catalog.Model::id).toList());
        assertNotNull(Catalog.set(found.getFirst()), "the catalogue's set, for its licence and names");
        assertEquals(Catalog.chatDefaults(), found.getFirst().defaults());
        var preset = catalog.visionPresets().stream().filter(m -> m.id().equals("vision:medgemma-4b")).findFirst().orElseThrow();
        assertEquals(Catalog.MEDGEMMA_FREQUENCY_PENALTY, preset.defaults().get("frequencyPenalty"));
    }

    @Test void theSmallOcrModelsAreNotChatModelsNorYetInInspect() throws Exception {
        for (var w : List.of(LlamaModel.Weights.GLM_OCR, LlamaModel.Weights.LIGHTONOCR_2_1B)) {
            file(w.repo, "a", w.modelFile, 4);
            file(w.repo, "a", w.mmprojFile, 1);
        }
        var catalog = new Catalog(root);
        assertTrue(catalog.chatModels().isEmpty());   // by their repos, though these files have no header to read
        var ids = catalog.visionPresets().stream().map(Catalog.Model::id).toList();
        assertFalse(ids.contains("vision:glm-ocr") || ids.contains("vision:lightonocr-2-1b"), ids.toString());
    }

    @Test void inspectOffersTheNewVisionModelsByTheCataloguesIdsQwen35WithThinkingOff() throws Exception {
        var catalog = new Catalog(root);
        var ids = catalog.visionPresets().stream().map(Catalog.Model::id).toList();
        assertTrue(ids.containsAll(List.of("vision:qwen3.5-4b", "vision:qwen3.5-9b", "vision:gemma4-e4b", "vision:gemma4-26b", "vision:qwen3.8-27b", "vision:inkling-2-mini", "vision:qwen4-35b")), ids.toString());
        for (String id : ids)   // every preset's id finds its catalogue set, so Studio can pull it
            assertTrue(org.fornax4j.hub.ModelCatalog.byName(id).isPresent(), id);
        var qwen = catalog.visionPresets().stream().filter(m -> m.id().equals("vision:qwen3.5-4b")).findFirst().orElseThrow();
        assertEquals(false, qwen.defaults().get("thinking"));
        var gemma = catalog.visionPresets().stream().filter(m -> m.id().equals("vision:gemma4-26b")).findFirst().orElseThrow();
        assertNull(gemma.defaults().get("thinking"));
        var qwen38 = catalog.visionPresets().stream().filter(m -> m.id().equals("vision:qwen3.8-27b")).findFirst().orElseThrow();
        assertNull(qwen38.defaults().get("thinking"));   // it reasons briefly, then answers: thinking stays on
        assertEquals("Qwen3.8 27B", qwen38.name());
        assertEquals("vision:qwen3-vl-4b", catalog.visionPresets().getFirst().id());   // still the default
    }

    /**
     * Each Inspect preset takes its files and license from the catalogue: every part it pins, so a model split across
     * files is available only once all of them are here, and the terms Studio shows before a download.
     */
    @Test void inspectPresetsTakeTheirPartsAndLicenseFromTheCatalogue() throws Exception {
        var catalog = new Catalog(root);
        for (var m : catalog.visionPresets()) {
            var set = ModelCatalog.require(m.id());
            assertEquals(set.parts().stream().map(p -> List.of(p.role(), p.primary().repo(), p.primary().file())).toList(),
                    m.parts().stream().map(p -> List.of(p.role(), p.repo(), p.file())).toList(), m.id());
            assertEquals(set.license(), m.license(), m.id());
        }
        assertEquals(ModelCatalog.MEDGEMMA_LICENSE, catalog.find("vision:medgemma-4b").orElseThrow().license());
    }

    @Test void qwen35ChatsAndIsInInspectButItsMmprojIsNotAChatModel() throws Exception {
        var w = LlamaModel.Weights.QWEN3_5_4B;
        bytes(w.repo, "a", w.modelFile, ModelFiles.chat());
        file(w.repo, "a", w.mmprojFile, 1);
        var catalog = new Catalog(root);
        assertEquals(List.of("chat:" + w.repo + "/" + w.modelFile), catalog.chatModels().stream().map(Catalog.Model::id).toList());
        assertTrue(catalog.find("vision:qwen3.5-4b").orElseThrow().available());
        assertFalse(catalog.find("vision:gemma4-26b").orElseThrow().available());   // the same mmproj name, another repo's
    }

    @Test void transcriptionIsWhisperFirstAndQwen3AsrTextOnly() throws Exception {
        var w = LlamaModel.Weights.QWEN3_ASR_0_6B;
        file(w.repo, "a", w.modelFile, 4);
        var catalog = new Catalog(root);
        assertFalse(catalog.find("transcription:qwen3-asr-0.6b").orElseThrow().available());   // its mmproj too
        file(w.repo, "a", w.mmprojFile, 1);
        var asr = catalog.find("transcription:qwen3-asr-0.6b").orElseThrow();
        assertTrue(asr.available());
        assertEquals(5, asr.sizeBytes());
        assertEquals(List.of("gguf", "mmproj"), asr.parts().stream().map(Catalog.Part::role).toList());
        assertEquals(false, asr.defaults().get("words"));
        assertEquals(true, asr.defaults().get("fast"));
        assertTrue(catalog.chatModels().isEmpty());   // by its repo, though these files have no header to read
        var presets = catalog.transcriptionPresets();
        assertEquals(List.of("transcription:whisper-large-v3-turbo", "transcription:whisper-base.en", "transcription:qwen3-asr-0.6b",
                "transcription:qwen3-asr-1.7b", "transcription:lfm3-audio"), presets.stream().map(Catalog.Model::id).toList());   // the first is the default
        assertEquals(List.of("whisper.cpp", "whisper.cpp", "llama.cpp", "llama.cpp", "llama.cpp"), presets.stream().map(Catalog.Model::engine).toList());
        assertEquals(List.of(true, true, false, false, false), presets.stream().map(m -> m.defaults().get("words")).toList());
        assertEquals(List.of(false, false, true, false, false), presets.stream().map(m -> m.defaults().get("fast")).toList());
        // only LFM3-Audio's prompt names a language from a list; Whisper takes any code, Qwen3-ASR none
        assertEquals(List.of(false, false, false, false, true), presets.stream().map(m -> m.defaults().containsKey("languages")).toList());
        assertTrue(presets.stream().allMatch(m -> m.kind() == Catalog.Kind.transcription));
        // each is the catalogue's set by its alias, so the studio's downloads find it
        for (var m : presets) {
            var set = org.fornax4j.hub.ModelCatalog.require(m.id());
            assertEquals(set.title(), m.name());
            assertEquals(set.license(), m.license(), m.id());   // LFM3-Audio's shown before its download
            assertEquals(m.parts().stream().map(p -> p.role() + " " + p.repo() + "/" + p.file()).toList(),
                    set.parts().stream().map(p -> p.role() + " " + p.primary().repo() + "/" + p.primary().file()).toList(), m.id());
        }
    }

    /** Each image preset is the catalogue's set by its alias, so the studio's downloads find it, and says what refs it takes. */
    @Test void imagePresetsAreTheCataloguesSetsByTheirAliases() {
        for (var m : new Catalog(root).imagePresets()) {
            var set = org.fornax4j.hub.ModelCatalog.require(m.id());
            assertEquals(set.title(), m.name(), m.id());
            assertEquals(set.license(), m.license(), m.id());   // FLUX 3 Image Klein's shown before its download
            assertEquals(m.parts().stream().map(p -> p.role() + " " + p.repo() + "/" + p.file()).toList(),
                    set.parts().stream().map(p -> p.role() + " " + p.primary().repo() + "/" + p.primary().file()).toList(), m.id());
            String refs = org.fornax4j.hub.ModelCatalog.needsRefImage(set) ? "required"
                    : org.fornax4j.hub.ModelCatalog.takesRefImages(set) ? "optional" : null;
            assertEquals(refs, m.defaults().get("refImages"), m.id());
            assertEquals(refs == null ? null : (long) org.fornax4j.hub.ModelCatalog.maxRefImages(set),
                    m.defaults().get("maxRefImages"), m.id());
        }
    }

    /**
     * What each model can do, as a Fornax4j Server lists it (fornax4j#540): a catalogue chat model's traits are the
     * catalogue's, tools among them where it calls them, as the website's Tools segment shows, without its template read;
     * any other chat model's are its template's once it is here, and none beyond chat until then.
     */
    @Test void aChatModelCallsToolsAsTheCatalogueDeclaresOrItsTemplateSays() throws Exception {
        bytes("Qwen/Qwen3-0.6B-GGUF", "a", "Qwen3-0.6B-Q8_0.gguf", ModelFiles.chat());
        bytes("unsloth/Qwen3-4B-Instruct-2507-GGUF", "a", "Qwen3-4B-Instruct-2507-Q4_K_M.gguf", ModelFiles.chat());
        bytes("acme/Plain-GGUF", "a", "Plain-Q4.gguf", ModelFiles.chat());
        bytes("acme/Silent-GGUF", "a", "Silent-Q4.gguf", ModelFiles.chat());
        var catalog = new Catalog(root);
        List<Path> read = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.function.Function<Path, Set<Capability>> template = gguf -> {
            read.add(gguf);
            return gguf.toString().contains("Plain") ? Set.of(Capability.TOOLS, Capability.GENERIC_TOOLS) : Set.of();
        };
        var qwen = catalog.find("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf").orElseThrow();
        assertEquals(List.of("chat", "tools", "thinking", "decide"), Catalog.wire(Catalog.traits(qwen, template)));
        assertEquals(ModelCatalog.require("qwen3-0.6b"), Catalog.set(qwen), "the catalogue's set, by its GGUF");
        var instruct = catalog.chatModels().stream().filter(m -> m.id().contains("Qwen3-4B")).findFirst().orElseThrow();
        assertEquals(List.of("chat", "tools", "decide"), Catalog.wire(Catalog.traits(instruct, template)),
                "as the catalogue declares it: its template takes thinking, but the model never thinks");
        assertTrue(read.isEmpty(), "a catalogue model's template isn't read: " + read);
        var plain = catalog.find("chat:acme/Plain-GGUF/Plain-Q4.gguf").orElseThrow();
        assertNull(Catalog.set(plain));
        assertEquals(List.of("chat", "tools", "generic_tools", "decide"), Catalog.wire(Catalog.traits(plain, template)));
        assertEquals(List.of(plain.path("gguf")), read, "its own GGUF's template");
        assertEquals(List.of("chat", "decide"), Catalog.wire(Catalog.traits(catalog.find("chat:acme/Silent-GGUF/Silent-Q4.gguf").orElseThrow(), template)),
                "a template without tools: chat alone");
        read.clear();
        var away = new Catalog.Model("chat:acme/Away-GGUF/Away-Q4.gguf", Catalog.Kind.chat, "Away-Q4", "llama.cpp",
                List.of(new Catalog.Part("gguf", "acme/Away-GGUF", "Away-Q4.gguf", null)), Catalog.chatDefaults(), null);
        assertEquals(List.of("chat", "decide"), Catalog.wire(Catalog.traits(away, template)), "not here: no template to read yet");
        assertTrue(read.isEmpty(), "nothing read for a GGUF not on disk: " + read);
    }

    /** A preset's traits are its catalogue set's, as a server lists them: a vision model's, an image set's that edits. */
    @Test void aPresetsTraitsAreItsCatalogueSets() {
        var catalog = new Catalog(root);
        java.util.function.Function<Path, Set<Capability>> none = gguf -> { throw new AssertionError("read " + gguf); };
        assertEquals(List.of("chat", "vision", "tools", "decide"), Catalog.wire(Catalog.traits(catalog.find("vision:qwen3-vl-4b").orElseThrow(), none)),
                "not downloaded, but the catalogue knows");
        assertEquals(List.of("image", "image_edit"), Catalog.wire(Catalog.traits(catalog.find("image:flux2-klein").orElseThrow(), none)));
        assertEquals(List.of("image_edit"), Catalog.wire(Catalog.traits(catalog.find("image:qwen-image-edit").orElseThrow(), none)));
        assertEquals(List.of("song"), Catalog.wire(Catalog.traits(catalog.find("song:yue2-3b").orElseThrow(), none)));
        assertEquals(List.of("video"), Catalog.wire(Catalog.traits(catalog.find("video:ltx-2.5-distilled").orElseThrow(), none)),
                "a kind Studio runs itself, which no provider serves");
        assertEquals(List.of("transcription", "word_times", "language"),
                Catalog.wire(Catalog.traits(catalog.find("transcription:whisper-base.en").orElseThrow(), none)));
        assertEquals(List.of("transcription"),
                Catalog.wire(Catalog.traits(catalog.find("transcription:qwen3-asr-0.6b").orElseThrow(), none)),
                "Qwen3-ASR gives text alone and detects the language itself");
        assertEquals(List.of("transcription", "language"),
                Catalog.wire(Catalog.traits(catalog.find("transcription:lfm3-audio").orElseThrow(), none)),
                "LFM3-Audio gives text alone, and its prompt names a language");
    }

    /**
     * Get models lists each set's traits as the catalogue declares them: the data the website's model picker segments by,
     * so a set it shows under Tools lists tools here too.
     */
    @Test void aSetsListedTraitsAreTheCataloguesDeclaration() {
        for (ModelSet s : ModelCatalog.all())
            assertEquals(ModelCatalog.declared(s).stream().sorted().map(c -> c.name().toLowerCase(java.util.Locale.ROOT)).toList(),
                    Catalog.declared(s), s.id());
        assertTrue(Catalog.declared(ModelCatalog.require("qwen3-4b")).contains("tools"));
        assertFalse(Catalog.declared(ModelCatalog.require("kokoro")).contains("tools"));
        assertEquals(List.of(), Catalog.declared(ModelSet.of("x", ModelSet.Kind.CHAT, "X", "llama.cpp", ModelSet.Part.of("gguf", "acme/x-GGUF", "x.gguf"))),
                "a set outside the catalogue declares nothing");
    }

    @Test void aModelFoldersProjectorIsAModelsOnlyUnderItsRepo() throws Exception {
        var w = LlamaModel.Weights.MEDGEMMA_4B;   // mmproj-F16.gguf, as other repos' projectors are named
        file(w.repo, "a", w.modelFile, 4);
        Path folder = Files.createDirectories(root.resolve("folder"));
        Files.write(folder.resolve(w.mmprojFile), new byte[1]);
        var catalog = new Catalog(root, List.of(folder));
        assertFalse(catalog.find("vision:medgemma-4b").orElseThrow().available());
        Path its = Files.createDirectories(folder.resolve(w.repo)).resolve(w.mmprojFile);
        Files.write(its, new byte[1]);
        assertEquals(its, catalog.find("vision:medgemma-4b").orElseThrow().path("mmproj"));
    }

    @Test void aModelFolderWhoseNameOnlyEndsInTheReposIsntIt() throws Exception {
        var w = LlamaModel.Weights.MEDGEMMA_4B;
        file(w.repo, "a", w.modelFile, 4);
        Path folder = Files.createDirectories(root.resolve("my-" + w.repo.substring(w.repo.indexOf('/') + 1)));
        Files.write(folder.resolve(w.mmprojFile), new byte[1]);
        assertNull(new Catalog(root, List.of(folder)).find("vision:medgemma-4b").orElseThrow().path("mmproj"));
    }

    @Test void aModelFolderMayItselfBeTheRepos() throws Exception {
        var w = LlamaModel.Weights.MEDGEMMA_4B;
        Path folder = Files.createDirectories(root.resolve(w.repo));
        Path its = Files.write(folder.resolve(w.mmprojFile), new byte[1]);
        Files.write(Files.createDirectories(folder.resolve(w.repo)).resolve(w.mmprojFile), new byte[1]);   // after its own
        for (Path d : List.of(folder, folder.resolve("."))) {
            Path found = new Catalog(root, List.of(d)).find("vision:medgemma-4b").orElseThrow().path("mmproj");
            assertNotNull(found, d.toString());
            assertEquals(its.toRealPath(), found.toRealPath());
        }
    }

    /** The Models window (Pulls) and the Inspect window (Catalog) agree on a repo's folder: a ComfyUI root's models/ has it too. */
    @Test void aProjectorTheHubFindsInAModelFolderIsTheCatalogs() throws Exception {
        var w = LlamaModel.Weights.MEDGEMMA_4B;
        Path folder = root.resolve("ComfyUI");
        Path its = Files.createDirectories(folder.resolve("models").resolve(w.repo)).resolve(w.mmprojFile);
        Files.write(its, new byte[1]);
        var catalog = new Catalog(root, List.of(folder));
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(root)
                .modelFolders(new org.fornax4j.hub.ModelFolders(List.of(folder))).build();
        assertEquals(its, hub.find(w.repo, w.mmprojFile).orElseThrow());
        assertEquals(its, catalog.find("vision:medgemma-4b").orElseThrow().path("mmproj"));
    }

    /** Each place a folder is searched, from the last to the first, so that each is found before those after it. */
    @Test void aRepoFolderIsSearchedBeforeAFilesPathInTheRepo() throws Exception {
        var w = LlamaModel.Weights.QWEN3_VL_4B;   // its projector's name says whose it is, so its path alone finds it
        Path folder = root.resolve("folder");
        String name = w.repo.substring(w.repo.lastIndexOf('/') + 1);
        for (String place : List.of("", "models/" + name, "models/" + w.repo, name, w.repo)) {
            Path p = Files.createDirectories(folder.resolve(place)).resolve(w.mmprojFile);
            Files.write(p, new byte[1]);
            assertEquals(p, new Catalog(root, List.of(folder)).find("vision:qwen3-vl-4b").orElseThrow().path("mmproj"));
        }
    }

    @Test void ltxWithoutItsAudioVaeIsAnotherModel() throws Exception {
        var ltx = new Catalog(root).find("video:ltx-2.5-distilled").orElseThrow();
        assertEquals(Catalog.Kind.video, ltx.kind());
        assertEquals(List.of("diffusion_model", "llm", "vae", "audio_vae", "upscaler"), ltx.parts().stream().map(Catalog.Part::role).toList());
        var silent = ltx.without("audio_vae", "+silent", " (no audio)");
        assertEquals("video:ltx-2.5-distilled+silent", silent.id());
        assertNull(silent.path("audio_vae"));
        assertEquals(4, silent.parts().size());
    }

    @Test void ltxSaysWhichModelToPickAndWhatEachIsMadeFor() {
        var catalog = new Catalog(root);
        var distilled = catalog.find("video:ltx-2.5-distilled").orElseThrow();
        var dev = catalog.find("video:ltx-2.5-dev").orElseThrow();
        assertEquals("LTX-2.5 22B (recommended)", distilled.name());
        assertEquals("LTX-2.5 22B dev (experimental)", dev.name());
        assertEquals(List.of(8L, 1.0, true, true), recipe(distilled));
        assertEquals(List.of(20L, 3.0, false, false), recipe(dev));
        // the download list says the same as the picker
        for (var m : List.of(distilled, dev)) {
            assertEquals(m.name(), org.fornax4j.hub.ModelCatalog.require(m.id()).title());
        }
    }

    private static List<Object> recipe(Catalog.Model m) {
        return List.of(m.defaults().get("steps"), m.defaults().get("cfg"), m.defaults().get("twoStage"), m.defaults().get("cfgFixed"));
    }

    @Test void findsPartsInAModelFolderAfterTheCache() throws Exception {
        // The video VAE in the cache, the rest in a ComfyUI-style models folder, as on a machine that ran ComfyUI.
        file("Lightricks/LTX-2.5", "s1", "vae/ltx-2.5-video-vae-conv-bf16.safetensors", 4);
        Path folder = root.resolve("comfy-models");
        for (String f : List.of("diffusion_models/ltx-2.5-22b-distilled-transformer-comfy-int8-convrot.safetensors",
                "text_encoders/gemma4-12b-with-proj-ltx-2.5-comfy-int8-convrot.safetensors",
                "vae/ltx-2.5-audio-vae-bf16.safetensors",
                "latent_upscale_models/ltx-2.5-latent-spatial-upscaler-x2-bf16-1.0.safetensors")) {
            Path p = folder.resolve(f);
            Files.createDirectories(p.getParent());
            Files.write(p, new byte[4]);
        }
        assertFalse(new Catalog(root).find("video:ltx-2.5-distilled").orElseThrow().available());
        var ltx = new Catalog(root, List.of(folder)).find("video:ltx-2.5-distilled").orElseThrow();
        assertTrue(ltx.available());
        assertEquals(folder.resolve("text_encoders/gemma4-12b-with-proj-ltx-2.5-comfy-int8-convrot.safetensors"), ltx.path("llm"));
        assertTrue(ltx.path("vae").startsWith(root.resolve("models--Lightricks--LTX-2.5")));
    }

    private static final String FLUX = "flux-2-klein-base-4b-fp8.safetensors";

    /** Each documented name sets the folders, for the model list and the downloads alike; in a Java of its own, for the environment's. */
    @ParameterizedTest
    @ValueSource(strings = {"fornax.modelDirs", "FORNAX_MODEL_DIRS", "fornax.studio.modelDirs", "FORNAX_STUDIO_MODEL_DIRS"})
    void everyNameOfTheModelFolderSettingIsRead(String name) throws Exception {
        Path folder = Files.createDirectories(root.resolve("folder"));
        Files.write(folder.resolve(FLUX), new byte[1]);
        var b = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"));
        b.environment().keySet().removeAll(Set.of("FORNAX_MODEL_DIRS", "FORNAX_STUDIO_MODEL_DIRS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS",
                "_JAVA_OPTIONS"));
        b.environment().put("HF_HUB_CACHE", root.resolve("hub").toString());
        if (name.startsWith("FORNAX")) b.environment().put(name, folder.toString());
        else b.command().add("-D" + name + "=" + folder);
        b.command().add(FolderMain.class.getName());
        Process p = b.redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), out);
        assertEquals(List.of(root.resolve("hub").toString(), folder.resolve(FLUX).toString(), "PRESENT"), out.lines().toList());
    }

    static final class FolderMain {
        public static void main(String[] args) {
            var catalog = new Catalog();
            System.out.println(catalog.root());
            System.out.println(catalog.find("image:flux2-klein").orElseThrow().path("diffusion_model"));
            for (Object m : Pulls.standard(catalog).catalogue()) {
                if (!"flux2-klein".equals(((Map<?, ?>) m).get("id"))) continue;
                for (Object part : (List<?>) ((Map<?, ?>) m).get("parts"))
                    if ("diffusion_model".equals(((Map<?, ?>) part).get("role"))) System.out.println(((Map<?, ?>) part).get("state"));
            }
        }
    }

    @Test void anEmptyCacheHasNoChatModels() {
        assertTrue(new Catalog(root.resolve("missing")).chatModels().isEmpty());
    }
}
