package org.fornax4j.hub;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Predicate;

/**
 * A GGUF file's header, read without loading the model: its metadata, the scalar and string values by key (arrays,
 * such as a tokenizer's vocabulary, are skipped, but for the model card's {@link #TAGS}), and with {@link #contents} its
 * tensors' names, types and offsets.
 * Enough to tell what a file is, as {@link #onlySpeech} and {@link #embedding} do, or what its weights take. The one
 * GGUF parser in Fornax's Java: any other reader of headers goes through it.
 */
public final class GgufHeader {
    private GgufHeader() {}

    // GGUF value types (gguf.h): their sizes in bytes, or 0 for a string (8) or an array (9).
    private static final int STRING = 8, ARRAY = 9;
    private static final int[] SIZE = {1, 1, 2, 2, 4, 4, 4, 1, 0, 0, 8, 8, 8};
    // A key longer than this is a corrupt or hostile header; a string value this long isn't metadata, and is passed over.
    private static final long MAX_STRING = 1 << 20;
    // More tensors than this, or a name this long, is a damaged header: no engine takes a name of even 160 bytes.
    private static final long MAX_TENSORS = 1 << 20, MAX_NAME = 1024;

    /**
     * The bytes a tensor's name may take in the files {@code engine} loads, its terminating zero included: ggml's
     * {@code GGML_MAX_NAME} as that engine is built. A name is held to it as {@code length < limit}. stable-diffusion.cpp
     * is built with 160 and acestep.cpp and yue2.cpp with 128, for their models' longer names; llama.cpp, whisper.cpp and
     * any other engine keep ggml's 64.
     */
    public static int nameLimit(String engine) {
        return switch (engine) {
            case "stable-diffusion.cpp" -> 160;
            case "acestep.cpp", "yue2.cpp" -> 128;
            case null, default -> 64;
        };
    }

    /**
     * Why a tensor name of {@code longest} bytes can't be loaded by {@code engine} ({@link #nameLimit}), or empty if it
     * can: said as what it is, rather than as a header that can't be read.
     */
    public static Optional<String> nameTooLong(int longest, String engine) {
        int limit = nameLimit(engine);
        return longest < limit ? Optional.empty() : Optional.of("a tensor name of " + longest + " bytes, longer than "
                + (engine == null ? "llama.cpp" : engine) + " takes (" + (limit - 1) + " at most)");
    }
    // More tags than this, or a tag this long, isn't a model card's: the array is passed over.
    private static final long MAX_TAGS = 256, MAX_TAG = 256;

    /**
     * The key of the model card's tags, the one array a header keeps (a {@code List<String>}): llama.cpp's converter
     * writes the Hugging Face card's tags there, its pipeline tag among them ({@code text-to-speech},
     * {@code text-generation}).
     */
    public static final String TAGS = "general.tags";

    /** The file's scalar and string metadata by key: none if it isn't a GGUF, what comes before any damage if it is. */
    public static Map<String, Object> read(Path file) {
        Map<String, Object> out = new LinkedHashMap<>();
        try (var in = new Reader(file)) {
            if (in.isGguf()) in.metadata(out, new HashSet<>(), key -> false);
        } catch (IOException | IllegalArgumentException | ArithmeticException e) {
            // A truncated, corrupt or unreadable file: whatever was read before it.
        }
        return out;
    }

    /**
     * The scalar and string metadata at the start of a GGUF, read from {@code in} (which is left open) up to the first
     * key {@code stop} takes, or to the end of the metadata: for a header read over the network, where a stream holds
     * only the first bytes of the file and the keys a caller wants come before the tokenizer's arrays, which are most of
     * a header's megabytes. Empty when {@code in} isn't a GGUF, or ends (or is damaged) before either: the keys read so
     * far would say nothing of those not reached, so none are given.
     */
    public static Optional<Map<String, Object>> readUntil(InputStream in, Predicate<String> stop) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            var r = new Reader(in);
            if (!r.isGguf()) return Optional.empty();
            r.metadata(out, new HashSet<>(), stop);
            return Optional.of(out);
        } catch (IOException | IllegalArgumentException | ArithmeticException e) {
            return Optional.empty();
        }
    }

    /** A tensor as the header lists it: its ggml type, and where its data starts after {@link Contents#dataStart}. */
    public record Tensor(String name, long type, long offset) {}

    /**
     * A whole header. [metadata] is as {@link #read} gives it; [arrays], the keys whose values are arrays (skipped, so
     * not in [metadata], but for the {@link #TAGS} it keeps); [dataStart], where the tensors' data begins in the file, aligned as {@code general.alignment} says.
     */
    public record Contents(Map<String, Object> metadata, Set<String> arrays, List<Tensor> tensors, long dataStart) {
        /**
         * The bytes of each tensor's data in its file, of {@code fileSize} bytes, in {@link #tensors}' order: from its
         * offset to the next tensor's, or to the end of the file; 0 for one that starts where another does (no data of
         * its own).
         *
         * @throws IOException if a tensor starts or ends past the end of the file
         */
        public long[] tensorBytes(long fileSize) throws IOException {
            long end = fileSize - dataStart;
            long[] sorted = tensors.stream().mapToLong(Tensor::offset).sorted().toArray(), out = new long[tensors.size()];
            for (int i = 0; i < out.length; i++) {
                long from = tensors.get(i).offset();
                int first = Arrays.binarySearch(sorted, from), last = first;
                while (first > 0 && sorted[first - 1] == from) first--;
                while (last + 1 < sorted.length && sorted[last + 1] == from) last++;
                long to = last + 1 < sorted.length ? sorted[last + 1] : end;
                if (to < from || to > end) throw new IOException("a tensor past the end of the file");
                out[i] = first == last ? to - from : 0;
            }
            return out;
        }
    }

    /**
     * A GGUF's scalar and string metadata, as {@link #read} gives it, and each tensor's dimensions by name, in ggml's
     * order (the fastest-varying first, the reverse of PyTorch's and safetensors'): what a fine-tune's part is checked
     * against its base's by ({@link FineTunes}), without its data.
     */
    public record Table(Map<String, Object> metadata, Map<String, long[]> shapes, Map<String, Long> arrayLengths,
                        int longestName) {
        /**
         * @param arrayLengths each array's length by key, as the metadata skips arrays (the tokenizer's tokens, whose
         *                     count is the vocabulary's size); empty where they weren't counted
         * @param longestName  the longest tensor name's bytes: held to the engine that loads the file with
         *                     {@link #nameTooLong}, as the table is read for any engine's
         */
        public Table {
            arrayLengths = arrayLengths == null ? Map.of() : Map.copyOf(arrayLengths);
        }

        /**
         * A table of the names in {@code shapes}, its {@link #longestName} counted in their UTF-8 bytes, as a reader
         * counts a file's (but for a name the reader decoded with replacement characters, which are longer).
         */
        public Table(Map<String, Object> metadata, Map<String, long[]> shapes, Map<String, Long> arrayLengths) {
            this(metadata, shapes, arrayLengths, longest(shapes.keySet()));
        }

        /** A table whose arrays weren't counted. */
        public Table(Map<String, Object> metadata, Map<String, long[]> shapes) { this(metadata, shapes, Map.of()); }

        private static int longest(Set<String> names) {
            return names.stream().mapToInt(n -> n.getBytes(StandardCharsets.UTF_8).length).max().orElse(0);
        }
    }

    /** The most dimensions ggml gives a tensor (GGML_MAX_DIMS); more is a corrupt or hostile header. */
    private static final long MAX_DIMS = 4;

    /**
     * The header at the start of {@code in} (left open) as a {@link Table}: metadata then the tensors' table, read
     * through to its end, for a header over the network as from a file. Empty when {@code in} isn't a GGUF, or ends (or
     * is damaged) before the table does. Its names aren't held to an engine's limit: {@link Table#longestName} is, by
     * whoever knows which engine loads the file.
     */
    public static Optional<Table> table(InputStream in) {
        try {
            var r = new Reader(in);
            if (!r.isGguf()) return Optional.empty();
            Map<String, Object> metadata = new LinkedHashMap<>();
            Map<String, Long> lengths = new LinkedHashMap<>();
            long count = r.metadata(metadata, new HashSet<>(), lengths, key -> false);
            Map<String, long[]> shapes = new LinkedHashMap<>();
            int longest = 0;
            for (long t = 0; t < count; t++) {
                long name = r.length();
                if (name >= MAX_NAME) return Optional.empty();
                longest = Math.max(longest, (int) name);
                String n = r.string(name);
                long dims = r.u32();
                if (dims > MAX_DIMS) return Optional.empty();
                long[] ne = new long[(int) dims];
                for (int d = 0; d < ne.length; d++) ne[d] = r.length();
                r.u32();      // the type
                r.length();   // the offset
                if (shapes.put(n, ne) != null) return Optional.empty();   // two tensors of one name: ggml refuses the file too
            }
            return Optional.of(new Table(metadata, shapes, lengths, longest));
        } catch (IOException | IllegalArgumentException | ArithmeticException e) {
            return Optional.empty();
        }
    }

    /**
     * The file's whole header, its tensors' table included, for llama.cpp: a name held to its limit.
     * @throws IOException if it isn't a GGUF, or its header is cut short or damaged, or a name is too long for llama.cpp
     */
    public static Contents contents(Path file) throws IOException { return contents(file, "llama.cpp"); }

    /**
     * The file's whole header, its tensors' table included, for {@code engine}: each name held to its
     * {@link #nameLimit}.
     * @throws IOException if it isn't a GGUF, or its header is cut short or damaged, or a name is too long for
     *                     {@code engine}, which it says
     */
    public static Contents contents(Path file, String engine) throws IOException {
        try (var in = new Reader(file)) {
            if (!in.isGguf()) throw new IOException(file.getFileName() + " isn't a GGUF");
            Map<String, Object> metadata = new LinkedHashMap<>();
            Set<String> arrays = new HashSet<>();
            long count = in.metadata(metadata, arrays, key -> false);
            List<Tensor> tensors = new ArrayList<>();
            for (long t = 0; t < count; t++) {
                long name = in.length();
                if (name >= MAX_NAME) throw new IOException("a tensor name of " + name + " bytes");
                var tooLong = nameTooLong((int) name, engine);
                if (tooLong.isPresent()) throw new IOException(tooLong.get());
                String n = in.string(name);
                in.skip(Math.multiplyExact(in.u32(), 8L));   // the dimensions
                tensors.add(new Tensor(n, in.u32(), in.length()));
            }
            long align = metadata.get("general.alignment") instanceof Number a ? a.longValue() : 32;
            if (align <= 0) throw new IOException("an alignment of " + align);
            return new Contents(metadata, arrays, tensors, Math.ceilDiv(in.at, align) * align);
        } catch (IllegalArgumentException | ArithmeticException e) {   // as read() takes them: a damaged header
            throw new IOException(e.getMessage(), e);
        }
    }

    // Projectors of models that speak aloud and also chat in text (LFM3-Audio): Chat keeps them.
    private static final Set<String> CHATTY_VOICES = Set.of("lfm3a_gen");
    // Projectors of models that hear audio only to transcribe it (Qwen3-ASR, GLM-ASR, Voxtral Realtime, Nemotron
    // Transcribe, VibeVoice-ASR): Chat leaves them out. Qwen3-Omni hears with qwen3a too, but it sees as well, and chats.
    private static final Set<String> TRANSCRIBERS = Set.of("qwen3a", "glma", "voxtral_rt", "nemotron_transcribe", "vibevoice_asr");

    /**
     * Whether a model's projector ({@code mmproj-*.gguf}) makes it a speech model and not one to chat with: text to
     * speech, voice cloning or speech recognition. Those share llama.cpp architectures with chat models (Soprano is
     * qwen3), so the projector is what tells them apart. A model that does both, as audio chat models do, chats: it
     * belongs in Chat as well as wherever its audio is used.
     *
     * <p>A projector that makes audio is a voice unless it's one known to chat as well; one that only hears audio is
     * a chat model (Ultravox, Voxtral, Qwen2.5-Omni) unless it's a known transcriber. So an unknown voice stays out of
     * Chat, where it couldn't answer, and an unknown listener stays in. One that sees as well as hears (an omni model)
     * chats. A projector with audio alone names its type {@code clip.projector_type}; one with several modalities names
     * each, as {@code clip.audio.projector_type}.
     */
    public static boolean onlySpeech(Path mmproj) { return onlySpeech(read(mmproj)); }

    /** {@link #onlySpeech(Path)} for a projector's metadata already {@link #read}, as a caller that keeps headers has it. */
    public static boolean onlySpeech(Map<String, Object> h) {
        if (Boolean.TRUE.equals(h.get("clip.has_gen_audio_encoder")))
            return !CHATTY_VOICES.contains(String.valueOf(h.get("clip.gen.audio.projector_type")));
        Object hears = h.getOrDefault("clip.audio.projector_type", h.get("clip.projector_type"));
        return Boolean.TRUE.equals(h.get("clip.has_audio_encoder")) && !Boolean.TRUE.equals(h.get("clip.has_vision_encoder"))
                && TRANSCRIBERS.contains(String.valueOf(hears));
    }

    // llama.h's pooling types that make one vector of a text: mean, CLS and last token. Not none (0, a model that pools
    // nothing, as Kokoro's header says) or rank (4, a reranker's score).
    private static final Set<Long> EMBEDDING_POOLING = Set.of(1L, 2L, 3L);

    /**
     * Whether a GGUF is an embedding model, by its header rather than its name: the pooling type its architecture
     * gives ({@code qwen3.pooling_type}). llama.cpp's converter writes one for embedding models (mean, CLS or last
     * token), for rerankers (rank) and for some speech models (none); a chat model has none. So a header with an
     * embedding pooling type says yes, one with another says no, and one without (or a file that can't be read as a
     * GGUF) says nothing, for the caller to decide some other way.
     */
    public static Optional<Boolean> embedding(Path gguf) { return embedding(read(gguf)); }

    /** {@link #embedding(Path)} for a model's metadata already {@link #read}, as a caller that keeps headers has it. */
    public static Optional<Boolean> embedding(Map<String, Object> h) {
        return pooling(h).map(EMBEDDING_POOLING::contains);
    }

    /** The pooling type of the header's architecture ({@code <arch>.pooling_type}), as llama.h numbers it, if it has one. */
    private static Optional<Long> pooling(Map<String, Object> h) {
        return h.get(h.get("general.architecture") + ".pooling_type") instanceof Number n ? Optional.of(n.longValue()) : Optional.empty();
    }

    /** llama.h's pooling types by number ({@code llama_pooling_type}), as the header's key gives them. */
    private static final List<String> POOLING_TYPES = List.of("none", "mean", "cls", "last", "rank");

    /**
     * The pooling type of a model's metadata already {@link #read}, by llama.h's name for it: {@code none}, {@code mean},
     * {@code cls}, {@code last} or {@code rank}, from its architecture's {@code <arch>.pooling_type}. Empty when the
     * header has none (as a chat model's hasn't), or one llama.h doesn't name.
     */
    public static Optional<String> poolingType(Map<String, Object> h) {
        return pooling(h).filter(n -> n >= 0 && n < POOLING_TYPES.size()).map(n -> POOLING_TYPES.get(n.intValue()));
    }

    /** llama.h's rank pooling type: a reranker's, whose classifier head scores a query and a document together. */
    private static final long RANK_POOLING = 4;

    /**
     * Whether a GGUF is a reranker, by its header's pooling type rather than its name: rank, which llama.cpp's converter
     * writes for a reranker (one with a classifier head) and which its engine needs to rerank. False for a header without
     * a pooling type, or a file that can't be read as a GGUF. Apart from {@link #embedding}, which says no to a reranker
     * as it does to a chat model, so that a caller can tell the three apart.
     */
    public static boolean reranker(Path gguf) { return reranker(read(gguf)); }

    /** {@link #reranker(Path)} for a model's metadata already {@link #read}, as a caller that keeps headers has it. */
    public static boolean reranker(Map<String, Object> h) { return pooling(h).filter(n -> n == RANK_POOLING).isPresent(); }

    /**
     * Whether a GGUF is a stem-separation model (HTDemucs, a RoFormer, ...), by its header rather than its name: the
     * {@code stems.model} key that every stems.cpp converter writes beside its architecture. Without it, such a file
     * has no pooling type, so it would look like a chat model's; with it, it is no language model at all. False for a
     * header without it, or a file that can't be read as a GGUF.
     */
    public static boolean stems(Path gguf) { return stems(read(gguf)); }

    /** {@link #stems(Path)} for a model's metadata already {@link #read}, as a caller that keeps headers has it. */
    public static boolean stems(Map<String, Object> h) { return h.get("stems.model") instanceof String; }

    /**
     * llama.cpp's architectures that are an encoder and nothing else, for another model to use: T5's encoder alone
     * ({@code t5encoder}: UMT5-XXL and T5-XXL, the text encoders of Wan, Flux and others), and CLIP ({@code clip}: a
     * vision or audio model's projector, or an image model's text encoder). Neither has a decoder, so neither chats,
     * and neither pools a text into one vector, so neither embeds. The encoder-only architectures that do embed (bert,
     * nomic-bert, modern-bert, ...) aren't here: their headers' pooling types say they are embedding models
     * ({@link #embedding}). The one rule for every caller, a listing's, a lookup's, the server's and an in-process
     * provider's: ask {@link #encoderOnly} rather than keep a copy (#590).
     */
    public static final Set<String> ENCODER_ARCHITECTURES = Set.of("t5encoder", "clip");

    /**
     * llama.cpp's text-encoder architectures that pool a text into one vector, embedding models and rerankers, which
     * have no decoder, so none chats: BERT's (the sentence-transformers models, BGE, MiniLM), Nomic's, Jina's,
     * ModernBERT, NeoBERT and EuroBERT. Their headers say which they are by their pooling types ({@link #embedding},
     * {@link #reranker}); an older conversion that sets none is {@link #unpooled}.
     */
    public static final Set<String> POOLING_ARCHITECTURES = Set.of("bert", "modern-bert", "nomic-bert", "nomic-bert-moe",
            "neo-bert", "jina-bert-v2", "jina-bert-v3", "eurobert");

    /**
     * llama.cpp's architectures with a learnt table of absolute positions ({@code position_embd}), one row for each
     * position up to the {@code <arch>.context_length} it was trained for: BERT, GPT-2, StarCoder, MPT (where its GGUF
     * has the table; the header alone can't say) and Kokoro's text encoder. Such a model has no position past that
     * length, so a text longer than it is refused as too long ({@link #learntPositions}). Every other architecture
     * places tokens by rotation (RoPE) or by bias (ALiBi), with no table, and is not held to its trained length here.
     */
    public static final Set<String> LEARNT_POSITION_ARCHITECTURES =
            Set.of("bert", "gpt2", "starcoder", "mpt", "kokoro");

    /**
     * How many positions a model's metadata already {@link #read} has a learnt embedding for: its architecture's
     * {@code <arch>.context_length} where that architecture has a table of them ({@link
     * #LEARNT_POSITION_ARCHITECTURES}). Empty for any other architecture, or a header that doesn't say.
     */
    public static OptionalInt learntPositions(Map<String, Object> h) {
        return h.get("general.architecture") instanceof String arch && LEARNT_POSITION_ARCHITECTURES.contains(arch)
                && h.get(arch + ".context_length") instanceof Number n && n.longValue() > 0
                ? OptionalInt.of((int) Math.min(n.longValue(), Integer.MAX_VALUE)) : OptionalInt.empty();
    }

    /**
     * The architecture of a text encoder that pools ({@link #POOLING_ARCHITECTURES}) whose header sets no pooling type
     * that embeds or reranks: none at all, as older conversions (#748), or {@code none}. llama.cpp then pools nothing,
     * so it neither embeds nor reranks, and with no decoder it doesn't chat. Empty for any other header.
     */
    public static Optional<String> unpooled(Map<String, Object> h) {
        return h.get("general.architecture") instanceof String arch && POOLING_ARCHITECTURES.contains(arch)
                && !reranker(h) && !embedding(h).orElse(false) ? Optional.of(arch) : Optional.empty();
    }

    /**
     * The architecture of a GGUF that is an encoder for another model to use, not a model of its own, by its header's
     * {@code general.architecture}: {@code t5encoder} (a text encoder that image and video models use, such as
     * UMT5-XXL) or {@code clip} (a projector, or an image model's text encoder). Empty for any other header, or a file
     * that can't be read as a GGUF.
     */
    public static Optional<String> encoderOnly(Path gguf) { return encoderOnly(read(gguf)); }

    /** {@link #encoderOnly(Path)} for a model's metadata already {@link #read}, as a caller that keeps headers has it. */
    public static Optional<String> encoderOnly(Map<String, Object> h) {
        return h.get("general.architecture") instanceof String arch && ENCODER_ARCHITECTURES.contains(arch) ? Optional.of(arch) : Optional.empty();
    }

    /**
     * The architectures an image model's GGUF names ({@code general.architecture}), as ComfyUI-GGUF's converter, which
     * the image models' GGUFs on the Hub are made with, writes them: Flux (Flux.1, Flux.2, Chroma), Stable Diffusion 1.x,
     * XL and 3, AuraFlow, HiDream, Lumina 2 (Z-Image) and Qwen-Image. No llama.cpp architecture is among them, and none
     * has a tokenizer: stable-diffusion.cpp loads such a file only beside the text encoder and VAE of its set (#707).
     */
    public static final Set<String> IMAGE_ARCHITECTURES = Set.of("flux", "sd1", "sdxl", "sd3", "aura", "hidream",
            "lumina2", "qwen_image");

    /**
     * The architectures a video model's GGUF names, as that converter writes them: LTX-Video ({@code ltxv}), Wan
     * ({@code wan}), HunyuanVideo ({@code hyvid}) and Cosmos ({@code cosmos}). As {@link #IMAGE_ARCHITECTURES}, only its
     * set runs one (#707).
     */
    public static final Set<String> VIDEO_ARCHITECTURES = Set.of("ltxv", "wan", "hyvid", "cosmos");

    /**
     * llama.cpp's architectures that are text-to-speech models and nothing else ({@code llama-arch.cpp}): Qwen3-TTS,
     * Pocket TTS, ZONOS3, Kokoro, tiny-voca and OuteTTS's WavTokenizer decoder. Each has a tokenizer (a gpt2 one, some),
     * yet speaks only through its projector ({@code mmproj}), as llama.cpp's TTS path loads it: not a model to chat
     * with (#706). A TTS model on a chat model's architecture (Soprano's qwen3, Chatterbox's gpt2, Orpheus' llama) is
     * told apart by its model card's tags ({@link #speech}) or its projector ({@link #onlySpeech}), as llama.cpp tells it.
     */
    public static final Set<String> SPEECH_ARCHITECTURES = Set.of("qwen3tts", "pockettts", "zonos3", "kokoro",
            "tiny-voca", "wavtokenizer-dec");

    // A model card's pipeline tags for a model that makes speech or other sound from text.
    private static final Set<String> SPEECH_TAGS = Set.of("text-to-speech", "text-to-audio");
    // A model card's pipeline tags for a model that also answers in text: an audio chat model that speaks as well.
    private static final Set<String> CHAT_TAGS = Set.of("text-generation", "conversational", "any-to-any",
            "image-text-to-text", "audio-text-to-text");

    /**
     * Whether a GGUF is a speech model by its header alone: a speech model's architecture ({@link #SPEECH_ARCHITECTURES}),
     * or a model card's tags ({@link #TAGS}) that say text to speech (or to audio) and not chat. That is how a TTS model
     * on a chat model's architecture tells itself apart when its projector isn't there to (#711): Chatterbox (gpt2) and
     * Soprano (qwen3) tag themselves {@code text-to-speech}, where LFM3-Audio, which speaks and chats, tags itself
     * {@code any-to-any}. A file whose card has no such tag still reads as chat by its header; its projector
     * ({@link #onlySpeech}) or its catalogue set says otherwise.
     */
    public static boolean speech(Map<String, Object> h) {
        if (SPEECH_ARCHITECTURES.contains(architecture(h).orElse(""))) return true;
        return h.get(TAGS) instanceof List<?> tags && tags.stream().anyMatch(SPEECH_TAGS::contains)
                && tags.stream().noneMatch(CHAT_TAGS::contains);
    }

    /** The header's {@code general.architecture}, if it names one. */
    public static Optional<String> architecture(Map<String, Object> h) {
        return h.get("general.architecture") instanceof String arch ? Optional.of(arch) : Optional.empty();
    }

    /**
     * Whether a header is a language model's that llama.cpp's chat path loads: it has a tokenizer
     * ({@code tokenizer.ggml.model}), which every language model's GGUF has and an image or video model's hasn't, and its
     * architecture is none of those known to be something else: an encoder ({@link #ENCODER_ARCHITECTURES}), an image
     * or video model ({@link #IMAGE_ARCHITECTURES}, {@link #VIDEO_ARCHITECTURES}) or a speech model ({@link #speech}).
     * Embedding models and rerankers have one too: {@link #embedding} and
     * {@link #reranker} tell those apart.
     */
    public static boolean languageModel(Map<String, Object> h) {
        if (!(h.get("tokenizer.ggml.model") instanceof String)) return false;
        String arch = architecture(h).orElse("");
        return !ENCODER_ARCHITECTURES.contains(arch) && !IMAGE_ARCHITECTURES.contains(arch)
                && !VIDEO_ARCHITECTURES.contains(arch) && !speech(h);
    }

    /** The header as it is read, and how far into the file that is. */
    private static final class Reader implements AutoCloseable {
        private final DataInputStream in;
        long at;

        Reader(Path file) throws IOException { this(Files.newInputStream(file)); }

        Reader(InputStream stream) { in = new DataInputStream(new BufferedInputStream(stream, 1 << 16)); }

        boolean isGguf() throws IOException {
            byte[] magic = in.readNBytes(4);
            at += magic.length;
            return new String(magic, StandardCharsets.US_ASCII).equals("GGUF");
        }

        /**
         * Reads the version, the counts and every key into out (an array's key into arrays), stopping before the value
         * of the first key that stop takes; gives the tensor count.
         */
        long metadata(Map<String, Object> out, Set<String> arrays, Predicate<String> stop) throws IOException {
            return metadata(out, arrays, null, stop);
        }

        /** {@link #metadata(Map, Set, Predicate)}, with each array's length by key into lengths (null: not counted). */
        long metadata(Map<String, Object> out, Set<String> arrays, Map<String, Long> lengths, Predicate<String> stop) throws IOException {
            u32();                              // version
            long tensors = length(), keys = length();
            if (tensors > MAX_TENSORS) throw new IOException(tensors + " tensors");
            for (long k = 0; k < keys; k++) {
                String key = string(length());
                if (stop.test(key)) break;
                int type = (int) u32();
                if (type == ARRAY) arrays.add(key);
                Object v = type == ARRAY && key.equals(TAGS) ? strings()
                        : type == ARRAY && lengths != null ? counted(key, lengths) : value(type);
                if (v != null) out.put(key, v);
            }
            return tensors;
        }

        private Object value(int type) throws IOException {
            return switch (type) {
                case 0 -> { at += 1; yield in.readUnsignedByte(); }
                case 1 -> { at += 1; yield (int) in.readByte(); }
                case 2 -> { at += 2; yield (int) Short.reverseBytes(in.readShort()) & 0xffff; }
                case 3 -> { at += 2; yield (int) Short.reverseBytes(in.readShort()); }
                case 4 -> u32();
                case 5 -> { at += 4; yield Integer.reverseBytes(in.readInt()); }
                case 6 -> { at += 4; yield Float.intBitsToFloat(Integer.reverseBytes(in.readInt())); }
                case 7 -> { at += 1; yield in.readUnsignedByte() != 0; }
                case STRING -> {   // a value too long to be metadata is passed over, not kept; a key that long stops the read
                    long n = length();
                    if (n <= MAX_STRING) yield string(n);
                    skip(n);
                    yield null;
                }
                case ARRAY -> { skipArray(); yield null; }
                case 10, 11 -> u64();
                case 12 -> { at += 8; yield Double.longBitsToDouble(Long.reverseBytes(in.readLong())); }
                default -> throw new IllegalArgumentException("unknown GGUF value type " + type);
            };
        }

        /** A short array of short strings, as a model card's tags are; null, and passed over, for any other array. */
        private List<String> strings() throws IOException {
            int type = (int) u32();
            long n = length();
            if (type != STRING || n > MAX_TAGS) { skipRest(type, n); return null; }
            List<String> out = new ArrayList<>();
            for (long i = 0; i < n; i++) {
                long len = length();
                if (len > MAX_TAG) { skip(len); skipRest(type, n - i - 1); return null; }
                out.add(string(len));
            }
            return List.copyOf(out);
        }

        private void skipArray() throws IOException { skipRest((int) u32(), length()); }

        /** Passes over an array, keeping its length under its key in lengths; null, as the array isn't kept. */
        private Object counted(String key, Map<String, Long> lengths) throws IOException {
            int type = (int) u32();
            long n = length();
            skipRest(type, n);
            lengths.put(key, n);
            return null;
        }

        /** Passes over n elements of an array of the given type. */
        private void skipRest(int type, long n) throws IOException {
            // llama.cpp rejects nested arrays too; following them would let a hostile file overflow the stack.
            if (type < 0 || type >= SIZE.length || type == ARRAY) throw new IllegalArgumentException("GGUF array of type " + type);
            if (type == STRING) for (long i = 0; i < n; i++) skip(length());
            else skip(Math.multiplyExact(n, SIZE[type]));
        }

        long u32() throws IOException { at += 4; return Integer.toUnsignedLong(Integer.reverseBytes(in.readInt())); }

        private long u64() throws IOException { at += 8; return Long.reverseBytes(in.readLong()); }

        long length() throws IOException {
            long n = u64();
            if (n < 0) throw new IllegalArgumentException("GGUF length " + Long.toUnsignedString(n));
            return n;
        }

        String string(long n) throws IOException {
            if (n > MAX_STRING) throw new IllegalArgumentException("GGUF string of " + n + " bytes");
            byte[] b = new byte[(int) n];
            in.readFully(b);                    // readNBytes would hand back a string cut short by the end of the file
            at += n;
            return new String(b, StandardCharsets.UTF_8);
        }

        void skip(long n) throws IOException {
            try { in.skipNBytes(n); } catch (EOFException e) { throw new IOException("cut short", e); }
            at += n;
        }

        @Override public void close() throws IOException { in.close(); }
    }
}
