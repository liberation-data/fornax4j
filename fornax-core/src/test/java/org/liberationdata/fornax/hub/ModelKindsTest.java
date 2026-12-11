package org.liberationdata.fornax.hub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.ModelSet.Kind;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What a repo's file is, by the one rule (#707, #706): its catalogue set, else its GGUF header's architecture and
 * tokenizer, else the repo's own config, else unknown, never a guessed chat.
 */
class ModelKindsTest {
    @TempDir Path dir;

    private static Map<String, Object> header(Object... kv) { return GgufHeader.read(write(kv)); }

    private static Path write(Object... kv) {
        try {
            Path f = Files.createTempFile("header", ".gguf");
            f.toFile().deleteOnExit();
            return Files.write(f, GgufHeaderTest.gguf(kv));
        } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    }

    /** Each architecture the header rule names, as the converters write it, and a language model with and without a tokenizer. */
    @Test void aHeaderSaysChatOnlyForALanguageModelLlamaCppsChatPathLoads() {
        for (String arch : new String[]{"flux", "sd1", "sdxl", "sd3", "lumina2", "qwen_image", "aura", "hidream"})
            assertEquals(Optional.of(Capability.IMAGE), ModelKinds.use(header("general.architecture", arch)), arch);
        for (String arch : new String[]{"ltxv", "wan", "hyvid", "cosmos"})
            assertEquals(Optional.of(Capability.VIDEO), ModelKinds.use(header("general.architecture", arch)), arch);
        // a TTS model's language model has a tokenizer (a gpt2 one), yet speaks only through its projector (#706)
        for (String arch : new String[]{"qwen3tts", "zonos3", "kokoro", "tiny-voca", "pockettts", "wavtokenizer-dec"})
            assertEquals(Optional.of(Capability.SPEECH),
                    ModelKinds.use(header("general.architecture", arch, "tokenizer.ggml.model", "gpt2")), arch);
        assertEquals(Optional.of(Capability.SPEECH), ModelKinds.use(header("general.architecture", "kokoro",
                "kokoro.pooling_type", 0L, "tokenizer.ggml.model", "llama")), "Kokoro's own header");
        assertEquals(Optional.of(Capability.CHAT),
                ModelKinds.use(header("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2")));
        assertEquals(Optional.empty(), ModelKinds.use(header("general.architecture", "qwen3")), "no tokenizer: can't tell");
        assertEquals(Optional.empty(), ModelKinds.use(header("general.architecture", "acestep-dit")), "unknown, no tokenizer");
        assertEquals(Optional.empty(), ModelKinds.use(header("general.architecture", "t5encoder", "tokenizer.ggml.model", "t5")),
                "an encoder for another model has no use");
        assertEquals(Optional.of(Capability.EMBEDDING), ModelKinds.use(header("general.architecture", "bert",
                "bert.pooling_type", 2L, "tokenizer.ggml.model", "t5")));
        // an embedding model's encoder with no pooling type, as older conversions of MiniLM and BGE: not chat (#748)
        for (String arch : GgufHeader.POOLING_ARCHITECTURES) {
            var h = header("general.architecture", arch, "tokenizer.ggml.model", "bert");
            assertEquals(Optional.of(Capability.EMBEDDING), ModelKinds.use(h), arch);
            assertEquals(Optional.of(Capability.EMBEDDING), ModelKinds.use("someone/bge-small-en-v1.5-GGUF:" + arch + ".gguf", h), arch);
            assertEquals(Optional.of(Capability.EMBEDDING), ModelKinds.use("someone/bge-reranker-GGUF:" + arch + ".gguf", h),
                    arch + ": no reranker by its name, as llama.cpp reranks only with rank pooling");
        }
        assertEquals(Optional.of(Capability.RERANK), ModelKinds.use(header("general.architecture", "qwen3",
                "qwen3.pooling_type", 4L, "tokenizer.ggml.model", "gpt2")));
        assertEquals(Optional.of(Capability.STEMS), ModelKinds.use(header("general.architecture", "htdemucs",
                "stems.model", "htdemucs")));
        assertEquals(Optional.empty(), ModelKinds.use(Map.of()), "no header");
        assertFalse(GgufHeader.languageModel(header("general.architecture", "ltxv", "tokenizer.ggml.model", "gpt2")));
        // a TTS model on a chat model's architecture, by its card's tags (#711)
        assertEquals(Optional.of(Capability.SPEECH), ModelKinds.use(header("general.architecture", "gpt2",
                GgufHeader.TAGS, new String[]{"text-to-speech"}, "tokenizer.ggml.model", "gpt2")), "Chatterbox's shape");
        assertFalse(GgufHeader.languageModel(header("general.architecture", "qwen3",
                GgufHeader.TAGS, new String[]{"text-to-speech"}, "tokenizer.ggml.model", "gpt2")));
    }

    /**
     * A pulled GGUF whose header says chat is speech when a projector beside it makes speech (#711): an Orpheus-shaped
     * file (llama, no tags) with a TTS projector. Beside a vision projector, or none, it chats.
     */
    @Test void aProjectorBesideAChatHeaderThatMakesSpeechMakesItSpeech() throws Exception {
        byte[] llama = GgufHeaderTest.gguf("general.architecture", "llama", "tokenizer.ggml.model", "llama");
        Path tts = put("someone/orpheus-GGUF", "orpheus-Q8_0.gguf", llama);
        put("someone/orpheus-GGUF", "mmproj-orpheus-F16.gguf", GgufHeaderTest.gguf("clip.has_gen_audio_encoder", true));
        assertEquals(Optional.of(Capability.SPEECH), ModelKinds.use("someone/orpheus-GGUF", "orpheus-Q8_0.gguf", tts));
        assertEquals(Optional.of(Kind.SPEECH), ModelKinds.kind("someone/orpheus-GGUF", "orpheus-Q8_0.gguf", tts));

        Path vl = put("someone/vl-GGUF", "vl-Q8_0.gguf", llama);
        put("someone/vl-GGUF", "mmproj-vl-F16.gguf", GgufHeaderTest.gguf("clip.has_vision_encoder", true));
        assertEquals(Optional.of(Capability.CHAT), ModelKinds.use("someone/vl-GGUF", "vl-Q8_0.gguf", vl));

        Path plain = put("someone/chat-GGUF", "chat-Q8_0.gguf", llama);
        assertEquals(Optional.of(Capability.CHAT), ModelKinds.use("someone/chat-GGUF", "chat-Q8_0.gguf", plain));
    }

    /**
     * Beside a projector that only hears speech to transcribe it (Qwen3-ASR's qwen3a), a chat header is a transcriber,
     * not a voice; in a repo's folder, the projector in that folder is the one read.
     */
    @Test void aTranscribersProjectorMakesItTranscriptionInItsOwnFolder() throws Exception {
        byte[] qwen3 = GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
        Path asr = put("someone/asr-GGUF", "Q8_0/asr-Q8_0.gguf", qwen3);
        put("someone/asr-GGUF", "Q8_0/mmproj-asr-F16.gguf", GgufHeaderTest.gguf("clip.has_audio_encoder", true,
                "clip.projector_type", "qwen3a"));
        assertEquals(Optional.of(Capability.TRANSCRIPTION), ModelKinds.use("someone/asr-GGUF", "Q8_0/asr-Q8_0.gguf", asr));
        assertEquals(Optional.of(Kind.TRANSCRIPTION), ModelKinds.kind("someone/asr-GGUF", "Q8_0/asr-Q8_0.gguf", asr));
    }

    /** A folder that can't be listed, or isn't there, has no projector to say anything: the header's chat stands. */
    @Test void aFolderThatCantBeReadHasNoProjector() throws Exception {
        Path tts = put("someone/locked-GGUF", "tts-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "llama"));
        put("someone/locked-GGUF", "mmproj-tts-F16.gguf", GgufHeaderTest.gguf("clip.has_gen_audio_encoder", true));
        Path folder = tts.getParent();
        assertEquals(Optional.of(Capability.SPEECH), ModelKinds.speechProjector(tts, GgufHeader::read));
        assumeTrue(folder.toFile().setReadable(false), "permissions can't be changed here");
        try { assertEquals(Optional.empty(), ModelKinds.speechProjector(tts, GgufHeader::read)); }
        finally { folder.toFile().setReadable(true); }
        assertEquals(Optional.empty(), ModelKinds.speechProjector(dir.resolve("none/x.gguf"), GgufHeader::read));
    }

    private static final byte[] LLAMA = GgufHeaderTest.gguf("general.architecture", "llama", "tokenizer.ggml.model", "llama");
    private static final byte[] VOICE = GgufHeaderTest.gguf("clip.has_gen_audio_encoder", true);

    /**
     * The header every by-reference caller reads ({@code fornax list}, {@code LocalModels}, Studio) carries what the
     * projector beside the file says, so {@link ModelKinds#use(Map)} says speech for it too, not chat (#736); a header
     * that isn't a language model's, or one already speech by its tags, is left as it is.
     */
    @Test void besideMarksTheHeaderEveryCallerReads() throws Exception {
        Path tts = put("someone/orpheus-GGUF", "orpheus-Q8_0.gguf", LLAMA);
        put("someone/orpheus-GGUF", "mmproj-orpheus-F16.gguf", VOICE);
        var h = ModelKinds.beside(GgufHeader.read(tts), tts);
        assertEquals(Capability.SPEECH, h.get(ModelKinds.PROJECTOR));
        assertEquals(Optional.of(Capability.SPEECH), ModelKinds.use(h));
        assertEquals(Optional.of(Capability.SPEECH), ModelKinds.use("someone/orpheus-GGUF:orpheus-Q8_0.gguf", h));

        Path image = put("someone/orpheus-GGUF", "flux.gguf", GgufHeaderTest.gguf("general.architecture", "flux"));
        var imageHeader = GgufHeader.read(image);
        assertSame(imageHeader, ModelKinds.beside(imageHeader, image), "not a language model's");
        assertEquals(Map.of(), ModelKinds.beside(Map.of(), tts), "no header");
        var plain = GgufHeader.read(tts);
        assertSame(plain, ModelKinds.beside(plain, null), "no file to look beside");
    }

    /**
     * A repo with a folder for each quantization keeps one projector at its snapshot's root (unsloth's layout): a
     * quant's GGUF sees it there. One pulled at another revision, in another snapshot, is the repo's too.
     */
    @Test void aQuantInASubfolderSeesTheProjectorAtTheSnapshotsRoot() throws Exception {
        Path quant = put("someone/orpheus-GGUF", "Q8_0/deeper/orpheus-Q8_0.gguf", LLAMA);
        assertEquals(Optional.of(Capability.CHAT), ModelKinds.use("someone/orpheus-GGUF", "Q8_0/deeper/orpheus-Q8_0.gguf", quant));
        put("someone/orpheus-GGUF", "mmproj-orpheus-F16.gguf", VOICE);
        assertEquals(Optional.of(Capability.SPEECH), ModelKinds.use("someone/orpheus-GGUF", "Q8_0/deeper/orpheus-Q8_0.gguf", quant));

        Path model = put("someone/later-GGUF", "later-Q8_0.gguf", LLAMA);
        Path other = model.getParent().resolveSibling("d".repeat(40)).resolve("mmproj-later-F16.gguf");
        Files.createDirectories(other.getParent());
        Files.write(other, VOICE);
        assertEquals(Optional.of(Capability.SPEECH), ModelKinds.use("someone/later-GGUF", "later-Q8_0.gguf", model));
    }

    /**
     * Outside a snapshot nothing above the file's folder is read, and in a folder of one's own with several models a
     * projector belongs to none of them: which it is for can't be told. With one model, it is that model's.
     */
    @Test void inAFolderOfOnesOwnAProjectorIsTheOneModelsOnly() throws Exception {
        Path own = Files.createDirectories(dir.resolve("mine/voices"));
        Path orpheus = Files.write(own.resolve("orpheus-Q8_0.gguf"), LLAMA);
        Files.write(own.resolve("mmproj-orpheus-F16.gguf"), VOICE);
        assertEquals(Capability.SPEECH, ModelKinds.beside(GgufHeader.read(orpheus), orpheus).get(ModelKinds.PROJECTOR));

        Files.write(own.resolve("llama-Q4_K_M.gguf"), LLAMA);
        assertNull(ModelKinds.beside(GgufHeader.read(orpheus), orpheus).get(ModelKinds.PROJECTOR), "two models: whose?");

        Path below = Files.createDirectories(own.resolve("sub"));
        Path chat = Files.write(below.resolve("chat-Q8_0.gguf"), LLAMA);
        Files.delete(own.resolve("llama-Q4_K_M.gguf"));
        assertNull(ModelKinds.beside(GgufHeader.read(chat), chat).get(ModelKinds.PROJECTOR), "not the folder above");

        // a folder of one's own named snapshots is no Hugging Face snapshot: the folders beside it are no revisions
        Path mine = Files.createDirectories(dir.resolve("mine/snapshots/a")), other = Files.createDirectories(dir.resolve("mine/snapshots/b"));
        Path llama = Files.write(mine.resolve("llama-Q8_0.gguf"), LLAMA);
        Files.write(other.resolve("mmproj-orpheus-F16.gguf"), VOICE);
        assertNull(ModelKinds.beside(GgufHeader.read(llama), llama).get(ModelKinds.PROJECTOR), "another folder's projector");
    }

    /** A header already speech by its card's tags is left as it is, a projector beside it or not. */
    @Test void aHeaderSpeechByItsTagsIsLeftAsItIs() throws Exception {
        Path tagged = put("someone/soprano-GGUF", "soprano-F32.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3",
                "tokenizer.ggml.model", "gpt2", GgufHeader.TAGS, new String[]{"text-to-speech"}));
        put("someone/soprano-GGUF", "mmproj-soprano-F16.gguf", VOICE);
        var h = GgufHeader.read(tagged);
        assertSame(h, ModelKinds.beside(h, tagged));
        assertEquals(Optional.of(Capability.SPEECH), ModelKinds.use(h));
    }

    /**
     * The real files' headers, read where they are in this machine's cache (none is loaded): what they are as their
     * converters wrote them. Skipped for a file that isn't here.
     */
    @Test void realHeadersInTheCacheSayWhatTheyAre() {
        Object[][] cases = {
                {"frtertaer/LTX-2.5-uncensored-v1.1-FP8", "split/diffusion_models/ltx25_uncensored_v1.1-Q8_0.gguf", Capability.VIDEO},
                {"unsloth/Wan2.2-TI2V-5B-GGUF", "Wan2.2-TI2V-5B-Q8_0.gguf", Capability.VIDEO},
                {"jayn7/Z-Image-Turbo-GGUF", "z_image_turbo-Q8_0.gguf", Capability.IMAGE},
                {"ggml-org/Kokoro-82M-GGUF", "Kokoro-82M-F32.gguf", Capability.SPEECH},
                {"ggml-org/Qwen3-TTS-12Hz-1.7B-Base-GGUF", "Qwen3-TTS-12Hz-1.7B-Base-Q8_0.gguf", Capability.SPEECH},
                {"ggml-org/ZONOS3-Mini-GGUF", "ZONOS3-Mini-Q8_0.gguf", Capability.SPEECH},
                // TTS models on chat architectures (gpt2, qwen3), told apart by their cards' tags (#711)
                {"ggml-org/chatterbox-turbo-GGUF", "chatterbox-turbo-Q8_0.gguf", Capability.SPEECH},
                {"ggml-org/Soprano-1.1-80M-GGUF", "Soprano-1.1-80M-F32.gguf", Capability.SPEECH},
                // speaks, and also chats
                {"LiquidAI/LFM3-Audio-2B-GGUF", "LFM3-Audio-2B-Q8_0.gguf", Capability.CHAT},
                {"ggml-org/bge-m3-Q8_0-GGUF", "bge-m3-q8_0.gguf", Capability.EMBEDDING},
                {"ggml-org/Qwen3-Reranker-0.6B-Q8_0-GGUF", "qwen3-reranker-0.6b-q8_0.gguf", Capability.RERANK},
                {"thepatch/htdemucs-GGUF", "htdemucs-42M-v1.0-F32.gguf", Capability.STEMS},
                {"TheBloke/TinyLlama-1.1B-Chat-v1.0-GGUF", "tinyllama-1.1b-chat-v1.0.Q4_K_M.gguf", Capability.CHAT},
                {"city96/umt5-xxl-encoder-gguf", "umt5-xxl-encoder-Q8_0.gguf", null}};
        int read = 0;
        for (Object[] c : cases) {
            var file = HfCache.find((String) c[0], (String) c[1]);
            if (file.isEmpty()) continue;
            read++;
            assertEquals(Optional.ofNullable(c[2]), ModelKinds.use(GgufHeader.read(file.get())), (String) c[1]);
        }
        assumeTrue(read > 0, "none of these files is in this machine's cache");
    }

    /** A file of a catalogue set is the set's, whatever its header: ERNIE-Image's GGUF says wan, yet it draws images. */
    @Test void aCatalogueSetsFileIsTheSetsKind() {
        var ernie = ModelCatalog.require("ernie-image-turbo").parts().get(0).primary();
        assertEquals(Optional.of(Kind.IMAGE), ModelKinds.kind(ernie.repo(), ernie.file(), write("general.architecture", "wan")));
        var whisper = ModelCatalog.require("whisper-base.en").parts().get(0).primary();
        assertEquals(Optional.of(Kind.TRANSCRIPTION), ModelKinds.kind(whisper.repo(), whisper.file(), null));
        var kokoro = ModelCatalog.require("kokoro").parts().get(0).primary();
        assertEquals(Optional.of(Kind.SPEECH), ModelKinds.kind(kokoro.repo(), kokoro.file(), null));
        var bge = ModelCatalog.require("bge-m3").parts().get(0).primary();
        assertEquals(Optional.of(Kind.EMBEDDING), ModelKinds.kind(bge.repo(), bge.file(), null));
    }

    /** A repo's file put in a cache under {@code dir}, at main: as {@code fornax pull} or {@code hf download} leaves it. */
    private Path put(String repo, String file, byte[] bytes) throws Exception {
        String commit = "c".repeat(40);
        Path r = dir.resolve("hf/models--" + repo.replace("/", "--"));
        Files.createDirectories(r.resolve("refs"));
        Files.writeString(r.resolve("refs/main"), commit);
        Path f = r.resolve("snapshots/" + commit + "/" + file);
        Files.createDirectories(f.getParent());
        return Files.write(f, bytes);
    }

    private ModelSet resolved(String ref) throws Exception {
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        return hub.resolve(ModelRef.parse(ref));
    }

    /**
     * A repo's file pulled by reference, resolved from the cache as a later list or load resolves it, has the kind its
     * files give (#707): an LTX, a Flux and an SD model's GGUF, a Whisper model's (by its config), a Kokoro model's, an
     * embedder's; a reranker's none, as no kind names one, and so does a file whose header doesn't say.
     */
    @Test void aPullByRepoRecordsTheKindItsFilesGive() throws Exception {
        put("someone/LTX-Video-GGUF", "ltx-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "ltxv"));
        put("someone/Flux-GGUF", "flux1-dev-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "flux"));
        put("someone/SDXL-GGUF", "sdxl-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "sdxl"));
        put("someone/whisper-small", "model.safetensors", new byte[16]);
        put("someone/whisper-small", "config.json", "{\"architectures\": [\"WhisperForConditionalGeneration\"]}".getBytes());
        put("someone/Kokoro-GGUF", "kokoro-F16.gguf", GgufHeaderTest.gguf("general.architecture", "kokoro",
                "kokoro.pooling_type", 0L, "tokenizer.ggml.model", "llama"));
        put("someone/Embed-GGUF", "e-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "bert", "bert.pooling_type", 2L,
                "tokenizer.ggml.model", "t5"));
        put("someone/Scorer-GGUF", "s-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L,
                "tokenizer.ggml.model", "gpt2"));
        put("someone/Odd-GGUF", "odd-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3"));
        put("someone/Chat-GGUF", "c-Q8_0.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));
        assertEquals(Kind.VIDEO, resolved("someone/LTX-Video-GGUF:ltx-Q8_0.gguf").kind());
        assertEquals(Kind.IMAGE, resolved("someone/Flux-GGUF:flux1-dev-Q8_0.gguf").kind());
        assertEquals(Kind.IMAGE, resolved("someone/SDXL-GGUF:sdxl-Q8_0.gguf").kind());
        assertEquals(Kind.TRANSCRIPTION, resolved("someone/whisper-small:model.safetensors").kind());
        assertEquals(Kind.SPEECH, resolved("someone/Kokoro-GGUF:kokoro-F16.gguf").kind());
        assertEquals(Kind.EMBEDDING, resolved("someone/Embed-GGUF:e-Q8_0.gguf").kind());
        assertEquals(Kind.RERANK, resolved("someone/Scorer-GGUF:s-Q8_0.gguf").kind(), "a reranker, as the catalogue's is (#745)");
        assertNull(resolved("someone/Odd-GGUF:odd-Q8_0.gguf").kind(), "can't tell: no kind, not chat");
        assertEquals(Kind.CHAT, resolved("someone/Chat-GGUF:c-Q8_0.gguf").kind());
        assertEquals(Optional.of(Capability.RERANK), ModelKinds.use("someone/Scorer-GGUF", "s-Q8_0.gguf",
                HfCache.find(dir.resolve("hf"), "someone/Scorer-GGUF", "s-Q8_0.gguf").orElseThrow()));
    }

    /** A repo's own description, from the files pulled beside the model: diffusers' pipeline, or config.json's architecture. */
    @Test void aReposConfigSaysWhatItsModelIsWhereItsFilesDont() throws Exception {
        Path snap = put("someone/LTX-Video", "model_index.json", "{\"_class_name\": \"LTXPipeline\"}".getBytes()).getParent();
        assertEquals(Optional.of(Capability.VIDEO), ModelKinds.config(snap));
        Path flux = put("someone/FLUX.1", "model_index.json", "{\"_class_name\": \"FluxPipeline\"}".getBytes()).getParent();
        assertEquals(Optional.of(Capability.IMAGE), ModelKinds.config(flux));
        put("someone/FLUX.1", "transformer/diffusion_pytorch_model.safetensors", new byte[8]);
        assertEquals(Optional.of(Kind.IMAGE), ModelKinds.kind("someone/FLUX.1", "transformer/diffusion_pytorch_model.safetensors",
                flux.resolve("transformer/diffusion_pytorch_model.safetensors")), "the snapshot's, from a file in a folder");
        Path audio = put("someone/Stable-Audio", "model_index.json", "{\"_class_name\": \"StableAudioPipeline\"}".getBytes()).getParent();
        assertEquals(Optional.empty(), ModelKinds.config(audio));
        Path llm = put("someone/Qwen3", "config.json", "{\"architectures\": [\"Qwen3ForCausalLM\"]}".getBytes()).getParent();
        assertEquals(Optional.of(Capability.CHAT), ModelKinds.config(llm));
        Path ce = put("someone/ms-marco", "config.json", "{\"architectures\": [\"BertForSequenceClassification\"]}".getBytes()).getParent();
        assertEquals(Optional.of(Capability.RERANK), ModelKinds.config(ce));
        Path bad = put("someone/Bad", "config.json", "not json".getBytes()).getParent();
        assertEquals(Optional.empty(), ModelKinds.config(bad));
        assertEquals(Optional.empty(), ModelKinds.config(dir.resolve("nowhere")));
    }
}
