package org.fornax4j.hub;

import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * How data flows through a model's parts, for showing a model's anatomy (#899): one table, so an app draws the pipeline
 * Fornax4j knows rather than inventing one. Each pipeline is a kind of model on an engine (an LTX-2.5-like video set on
 * stable-diffusion.cpp, a vision model on llama.cpp), keyed by the roles of its sets' parts: for each role, its
 * {@link Role#category() category}, a label and one plain line about what it does; the inputs and outputs; and the edges
 * from one node to the next. A set is drawn by its base's pipeline ({@link ModelCatalog#base}), so a fine-tune's is its
 * base's. Every role of every catalogue set has an entry ({@link #uncovered}, which a test holds the catalogue to), so a
 * new set can't silently lack a pipeline. A model of one file outside the catalogue is drawn by its kind alone
 * ({@link #single}). A supporting file (a tokenizer, a config, weights kept beside their part's) is a role of the
 * category {@link #DATA} or {@link #CONFIG}, naming the part it belongs to ({@link Role#of}) instead of joining an edge.
 *
 * <p>There are no positions: an app lays the diagram out from the edges, which never loop back.
 */
public final class Pipelines {
    private Pipelines() {}

    /** The categories of parts, as an app draws them. */
    public static final String DIFFUSION = "diffusion", TEXT_ENCODER = "text-encoder", VIDEO_VAE = "video-vae",
            IMAGE_VAE = "image-vae", AUDIO_VAE = "audio-vae", UPSCALER = "upscaler", PROJECTOR = "projector", MODEL = "model";

    /**
     * The categories of supporting files, which belong to another part ({@link Role#of}) rather than take a place in the
     * flow: {@code data}, weights kept in a file beside their part's (SAM's {@code .onnx_data}, a split GGUF's later
     * files), and {@code config}, what a part reads to run (a tokenizer, Florence-2's preprocessor and generation
     * settings, FLUX 3's upsampler instructions). No edge reaches them.
     */
    public static final String DATA = "data", CONFIG = "config";

    /** An input or output of a pipeline, such as the prompt or the frames. */
    public record Node(String id, String label) {
        public Node {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(label, "label");
        }
    }

    /**
     * What a part in a role is.
     *
     * @param category one of {@link #DIFFUSION}, {@link #TEXT_ENCODER}, {@link #VIDEO_VAE}, {@link #IMAGE_VAE},
     *                 {@link #AUDIO_VAE}, {@link #UPSCALER}, {@link #PROJECTOR} or {@link #MODEL}; or, for a supporting
     *                 file, {@link #DATA} or {@link #CONFIG}
     * @param label    a name for it, such as "Text encoder"
     * @param about    one plain line, at most about 60 characters, that someone new to models understands
     * @param of       for a supporting file ({@link #DATA}, {@link #CONFIG}), the role of the part it belongs to (a
     *                 tokenizer's model, an {@code .onnx_data} file's {@code .onnx}); null for any other part
     */
    public record Role(String category, String label, String about, String of) {
        public Role {
            Objects.requireNonNull(category, "category");
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(about, "about");
        }

        /** A part that takes a place in the flow, belonging to no other. */
        public Role(String category, String label, String about) { this(category, label, about, null); }

        /** Whether it is a supporting file of another part: {@link #DATA} or {@link #CONFIG}. */
        public boolean supporting() { return DATA.equals(category) || CONFIG.equals(category); }
    }

    /** Data flowing from one node (an input or a part's role) to the next (a role or an output); label null for none. */
    public record Edge(String from, String to, String label) {
        public Edge {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
        }
    }

    /** A pipeline: its inputs and outputs, its roles by id, and its edges. */
    public record Pipeline(List<Node> inputs, List<Node> outputs, Map<String, Role> roles, List<Edge> edges) {
        public Pipeline {
            inputs = List.copyOf(inputs);
            outputs = List.copyOf(outputs);
            roles = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(roles));
            edges = List.copyOf(edges);
        }

        public Optional<Role> role(String role) { return Optional.ofNullable(roles.get(role)); }

        /** This pipeline with only these roles and edges, and the inputs and outputs the edges reach. */
        private Pipeline narrowed(Map<String, Role> kept, List<Edge> edges) {
            Set<String> from = new LinkedHashSet<>(), to = new LinkedHashSet<>();
            for (Edge e : edges) { from.add(e.from()); to.add(e.to()); }
            return new Pipeline(inputs.stream().filter(n -> from.contains(n.id())).toList(),
                    outputs.stream().filter(n -> to.contains(n.id())).toList(), kept, edges);
        }

        /** The edges whose ends this set has: an input, an output, or a role among {@code present}. */
        private List<Edge> links(Collection<String> present) {
            Set<String> nodes = new LinkedHashSet<>(present);
            inputs.forEach(n -> nodes.add(n.id()));
            outputs.forEach(n -> nodes.add(n.id()));
            List<Edge> out = new ArrayList<>();
            for (Edge e : edges) if (nodes.contains(e.from()) && nodes.contains(e.to())) out.add(e);
            return out;
        }
    }

    /**
     * One pipeline of the table, with the edges that stand in for a role a set lacks ({@code unless}): the video VAE
     * takes the diffusion model's latents straight when there is no upscaler.
     */
    private record Entry(Kind kind, String engine, Pipeline pipeline, Map<Edge, String> unless) {
        /**
         * The pipeline for a set of these roles: their entries, the edges between nodes it has, and the inputs and
         * outputs those edges reach, so ACE-Step turbo, which has no planning language model, draws without it, and
         * LTX-2.5 without its audio VAE has no soundtrack. {@code noInput}: an input the set doesn't take (a reference
         * image, for an image model that draws from the prompt alone).
         */
        Pipeline forRoles(Collection<String> present, Set<String> noInput) {
            List<Edge> edges = new ArrayList<>();
            for (Edge e : pipeline.links(present)) {
                String absent = unless.get(e);
                if ((absent == null || !present.contains(absent)) && !noInput.contains(e.from())) edges.add(e);
            }
            Map<String, Role> kept = new LinkedHashMap<>();
            // a supporting file whose part the set lacks belongs to none here (never a catalogue set's: PipelinesTest)
            for (String r : present) {
                if (laterSplitPart(r) && pipeline.role("gguf").isPresent()) { kept.put(r, MORE_OF_THE_MODEL); continue; }
                pipeline.role(r).ifPresent(role -> kept.put(r, role.of() == null || present.contains(role.of())
                        ? role : new Role(role.category(), role.label(), role.about())));
            }
            return pipeline.narrowed(kept, edges);
        }
    }

    /** A pipeline being written down: its nodes, roles and edges, in order. */
    private static final class Builder {
        final Kind kind;
        final String engine;
        final List<Node> inputs = new ArrayList<>(), outputs = new ArrayList<>();
        final Map<String, Role> roles = new LinkedHashMap<>();
        final List<Edge> edges = new ArrayList<>();
        final Map<Edge, String> unless = new LinkedHashMap<>();

        Builder(Kind kind, String engine) { this.kind = kind; this.engine = engine; }

        Builder in(String id, String label) { inputs.add(new Node(id, label)); return this; }

        Builder out(String id, String label) { outputs.add(new Node(id, label)); return this; }

        Builder role(String role, String category, String label, String about) { return role(role, category, label, about, null); }

        /** A supporting file ({@link #DATA} or {@link #CONFIG}) of the part in role {@code of}. */
        Builder supporting(String role, String category, String of, String label, String about) {
            return role(role, category, label, about, Objects.requireNonNull(of, "of"));
        }

        private Builder role(String role, String category, String label, String about, String of) {
            if (about.length() > 60) throw new IllegalStateException(role + "'s about is over 60 characters: " + about);
            roles.put(role, new Role(category, label, about, of));
            return this;
        }

        Builder edge(String from, String to, String label) { edges.add(new Edge(from, to, label)); return this; }

        /** An edge drawn only when the set has no part in role {@code absent}. */
        Builder edgeUnless(String absent, String from, String to, String label) {
            Edge e = new Edge(from, to, label);
            edges.add(e);
            unless.put(e, absent);
            return this;
        }

        Entry build() { return new Entry(kind, engine, new Pipeline(inputs, outputs, roles, edges), unless); }
    }

    private static final String SD = "stable-diffusion.cpp", LLAMA = "llama.cpp", ONNX = "onnxruntime", WHISPER = "whisper.cpp";
    private static final String TEXT_ENCODER_ABOUT = "Turns your prompt into what the diffusion model reads";

    private static final List<Entry> TABLE = List.of(
            // LTX-2.5: Gemma 4 reads the prompt; the transformer makes video and sound latents; the latent upscaler doubles
            // the video's before the VAEs decode each
            new Builder(Kind.VIDEO, SD)
                    .in("prompt", "Prompt").out("frames", "Frames").out("soundtrack", "Soundtrack")
                    .role("llm", TEXT_ENCODER, "Text encoder", TEXT_ENCODER_ABOUT)
                    .role("diffusion_model", DIFFUSION, "Diffusion model", "Makes the video and its sound from noise, step by step")
                    .role("upscaler", UPSCALER, "Upscaler", "Doubles the video's size before its final steps")
                    .role("vae", VIDEO_VAE, "Video VAE", "Turns the finished video latents into frames")
                    .role("audio_vae", AUDIO_VAE, "Audio VAE", "Turns the finished sound latents into a soundtrack")
                    .edge("prompt", "llm", "text").edge("llm", "diffusion_model", "embeddings")
                    .edge("diffusion_model", "upscaler", "video latents").edge("upscaler", "vae", "larger latents")
                    .edgeUnless("upscaler", "diffusion_model", "vae", "video latents")
                    .edge("diffusion_model", "audio_vae", "sound latents")
                    .edge("vae", "frames", null).edge("audio_vae", "soundtrack", null).build(),
            // FLUX.2 and 3, Qwen-Image (and Edit), Z-Image, ERNIE-Image; FLUX 3's optional prompt upsampler beside it
            new Builder(Kind.IMAGE, SD)
                    .in("prompt", "Prompt").in("image", "Reference image").out("picture", "Image")
                    .role("pup", MODEL, "Prompt upsampler", "Rewrites a short prompt as a detailed one")
                    .role("pup-mmproj", PROJECTOR, "Upsampler's vision projector", "Lets the prompt upsampler see reference images")
                    .supporting("pup-prompts", CONFIG, "pup", "Upsampler's instructions", "The instructions the prompt upsampler was trained with")
                    .role("llm", TEXT_ENCODER, "Text encoder", TEXT_ENCODER_ABOUT)
                    .role("diffusion_model", DIFFUSION, "Diffusion model", "Draws the picture from noise, step by step")
                    .role("vae", IMAGE_VAE, "Image VAE", "Turns the finished latents into pixels")
                    .edge("prompt", "pup", "short prompt")
                    .edge("image", "pup-mmproj", "pixels").edge("pup-mmproj", "pup", "image tokens")
                    .edge("pup", "llm", "detailed prompt").edgeUnless("pup", "prompt", "llm", "text")
                    .edge("llm", "diffusion_model", "embeddings").edge("image", "diffusion_model", "reference")
                    .edge("diffusion_model", "vae", "latents").edge("vae", "picture", null).build(),
            // ACE-Step 1.5: a 4B language model may plan the song as audio codes; the diffusion transformer makes it
            new Builder(Kind.SONG, "acestep.cpp")
                    .in("style", "Style").in("lyrics", "Lyrics").out("song", "Song")
                    .role("lm", MODEL, "Planning language model", "Plans the song as audio codes from style and lyrics")
                    .role("text_encoder", TEXT_ENCODER, "Text encoder", "Turns style and lyrics into what the diffusion model reads")
                    .role("dit", DIFFUSION, "Diffusion model", "Makes the song's sound from noise, step by step")
                    .role("vae", AUDIO_VAE, "Audio VAE", "Turns the finished latents into sound")
                    .edge("style", "lm", null).edge("lyrics", "lm", null).edge("lm", "dit", "audio codes")
                    .edge("style", "text_encoder", null).edge("lyrics", "text_encoder", null)
                    .edge("text_encoder", "dit", "embeddings").edge("dit", "vae", "latents").edge("vae", "song", null).build(),
            // YuE2: a language model writes the song as audio tokens, a codec decoder makes them sound
            new Builder(Kind.SONG, "yue2.cpp")
                    .in("style", "Style").in("lyrics", "Lyrics").out("song", "Song")
                    .role("model", MODEL, "Language model", "Writes the song as audio tokens from style and lyrics")
                    .role("vae", AUDIO_VAE, "Audio decoder", "Turns the audio tokens into sound")
                    .edge("style", "model", null).edge("lyrics", "model", null).edge("model", "vae", "audio tokens")
                    .edge("vae", "song", null).build(),
            new Builder(Kind.CHAT, LLAMA)
                    .in("prompt", "Prompt").out("text", "Reply")
                    .role("gguf", MODEL, "Language model", "Reads the conversation and writes the reply")
                    .edge("prompt", "gguf", "text").edge("gguf", "text", null).build(),
            // a vision-language model: its projector turns an image into tokens the language model reads
            new Builder(Kind.VISION, LLAMA)
                    .in("prompt", "Prompt").in("image", "Image").out("text", "Reply")
                    .role("mmproj", PROJECTOR, "Vision projector", "Turns the image into tokens the language model reads")
                    .role("gguf", MODEL, "Language model", "Reads the prompt and the image, and answers")
                    .edge("image", "mmproj", "pixels").edge("mmproj", "gguf", "image tokens").edge("prompt", "gguf", "text")
                    .edge("gguf", "text", null).build(),
            new Builder(Kind.EMBEDDING, LLAMA)
                    .in("text", "Text").out("vector", "Embedding")
                    .role("gguf", MODEL, "Embedding model", "Turns text into a vector that captures its meaning")
                    .edge("text", "gguf", null).edge("gguf", "vector", null).build(),
            new Builder(Kind.RERANK, LLAMA)
                    .in("query", "Query").in("documents", "Documents").out("scores", "Scores")
                    .role("gguf", MODEL, "Reranker", "Scores how well each document answers the query")
                    .edge("query", "gguf", null).edge("documents", "gguf", null).edge("gguf", "scores", null).build(),
            // text to speech in llama.cpp: the model writes speech codes, its audio projector makes them sound
            new Builder(Kind.SPEECH, LLAMA)
                    .in("text", "Text").out("speech", "Speech")
                    .role("gguf", MODEL, "Speech model", "Turns text into the codes of spoken words")
                    .role("mmproj", PROJECTOR, "Audio decoder", "Turns the speech codes into sound")
                    .edge("text", "gguf", null).edge("gguf", "mmproj", "speech codes").edge("mmproj", "speech", null).build(),
            // speech to text in llama.cpp (Qwen3-ASR, LFM3-Audio): the audio projector hears, the model writes
            new Builder(Kind.TRANSCRIPTION, LLAMA)
                    .in("audio", "Recording").out("text", "Transcript")
                    .role("mmproj", PROJECTOR, "Audio encoder", "Turns the recording into tokens the model reads")
                    .role("gguf", MODEL, "Language model", "Writes down what the recording says")
                    .edge("audio", "mmproj", "sound").edge("mmproj", "gguf", "audio tokens").edge("gguf", "text", null).build(),
            new Builder(Kind.TRANSCRIPTION, WHISPER)
                    .in("audio", "Recording").out("text", "Transcript")
                    .role("model", MODEL, "Speech-to-text model", "Listens to the recording and writes down what is said")
                    .edge("audio", "model", "sound").edge("model", "text", null).build(),
            new Builder(Kind.VAD, WHISPER)
                    .in("audio", "Recording").out("segments", "Speech segments")
                    .role("model", MODEL, "Voice activity detector", "Finds the parts of the recording that have speech")
                    .edge("audio", "model", "sound").edge("model", "segments", null).build(),
            // Grounding DINO: one model, and its tokenizer
            new Builder(Kind.DETECTION, ONNX)
                    .in("image", "Image").in("prompt", "Prompt").out("boxes", "Boxes")
                    .supporting("tokenizer", CONFIG, "model", "Tokenizer", "Splits the prompt into the tokens the model reads")
                    .role("model", MODEL, "Detector", "Finds the things the prompt names, as boxes")
                    .edge("prompt", "model", "text").edge("image", "model", "pixels").edge("model", "boxes", null).build(),
            // Florence-2: an encoder-decoder in four files, its tokenizer and its settings
            new Builder(Kind.DETECTION, ONNX)
                    .in("image", "Image").in("prompt", "Prompt").out("boxes", "Boxes").out("text", "Text")
                    .supporting("tokenizer", CONFIG, "embed", "Tokenizer", "Splits the prompt into the tokens the model reads")
                    .supporting("preprocessor", CONFIG, "vision", "Image settings", "How the image is resized and scaled first")
                    .role("vision", MODEL, "Vision encoder", "Turns the image into features")
                    .role("embed", MODEL, "Token embeddings", "Turns the prompt's tokens into vectors")
                    .role("encoder", MODEL, "Encoder", "Reads the image's features and the prompt together")
                    .supporting("generation", CONFIG, "decoder", "Generation settings", "How the decoder picks each next word")
                    .role("decoder", MODEL, "Decoder", "Writes the answer: boxes, a caption or the text read")
                    .edge("image", "vision", "pixels").edge("prompt", "embed", "text")
                    .edge("vision", "encoder", "image features").edge("embed", "encoder", "token vectors")
                    .edge("encoder", "decoder", "encoding")
                    .edge("decoder", "boxes", null).edge("decoder", "text", null).build(),
            // SAM 2.1: the image encoder runs once per image, the mask decoder once per box; each with its weights beside it
            new Builder(Kind.SEGMENTATION, ONNX)
                    .in("image", "Image").in("box", "Box or point").out("mask", "Mask")
                    .role("encoder", MODEL, "Image encoder", "Turns the image into features, once for each image")
                    .supporting("encoder data", DATA, "encoder", "Image encoder's weights", "The image encoder's weights, kept in a file beside it")
                    .role("decoder", MODEL, "Mask decoder", "Outlines the thing the box marks, as a mask")
                    .supporting("decoder data", DATA, "decoder", "Mask decoder's weights", "The mask decoder's weights, kept in a file beside it")
                    .edge("image", "encoder", "pixels")
                    .edge("encoder", "decoder", "image features").edge("box", "decoder", null)
                    .edge("decoder", "mask", null).build());

    /**
     * A split GGUF's later file, as a set names its part (by its path: {@code name-00002-of-00003.gguf}), which a set
     * with a {@code gguf} part holds beside it: a {@link #DATA} file of that part, as {@link #single} draws one.
     */
    private static final Role MORE_OF_THE_MODEL =
            new Role(DATA, "More of the model", "More of the model's weights, split across files", "gguf");
    private static final Pattern LATER_SPLIT_PART = Pattern.compile("(?i).*-(\\d{5})-of-\\d{5}\\.gguf");

    static boolean laterSplitPart(String role) {
        var m = LATER_SPLIT_PART.matcher(role);
        return m.matches() && Integer.parseInt(m.group(1)) > 1;
    }

    /** A set's roles that its table entry must have: all but a split GGUF's later files, which any gguf part takes. */
    private static List<String> tableRoles(ModelSet set) {
        return set.allParts().stream().map(Part::role).filter(r -> !laterSplitPart(r)).toList();
    }

    /** The table's pipeline for a set's base: the entry of its kind and engine that has each of its roles. */
    private static Optional<Entry> entry(ModelSet set) {
        ModelSet base = ModelCatalog.base(set);
        List<String> roles = tableRoles(base);
        return TABLE.stream().filter(e -> e.kind() == base.kind() && e.engine().equals(base.engine())
                && e.pipeline().roles().keySet().containsAll(roles)).findFirst();
    }

    /**
     * The pipeline of a set, drawn by its base's ({@link ModelCatalog#base}) entry in the table, narrowed to the roles
     * it has ({@link Pipeline#forRoles}); empty for a set the table has no entry for: one of a kind and engine it
     * doesn't know, or with a role its entry hasn't (never a catalogue set's, {@link #uncovered}).
     */
    public static Optional<Pipeline> of(ModelSet set) {
        // an image model takes a reference image only where the catalogue says it does
        Set<String> noInput = set.kind() == Kind.IMAGE && !ModelCatalog.takesRefImages(set) ? Set.of("image") : Set.of();
        return entry(set).map(e -> e.forRoles(set.parts().stream().map(Part::role).toList(), noInput));
    }

    /**
     * The roles of a set's parts, its optional groups' included, that its pipeline doesn't cover: all of them where the
     * table has no entry of its kind and engine. Empty for every catalogue set ({@code PipelinesTest}).
     */
    public static List<String> uncovered(ModelSet set) {
        List<String> roles = tableRoles(set);
        ModelSet base = ModelCatalog.base(set);
        Optional<Entry> e = TABLE.stream().filter(t -> t.kind() == base.kind() && t.engine().equals(base.engine()))
                .filter(t -> t.pipeline().roles().keySet().containsAll(roles)).findFirst();
        if (e.isPresent()) return List.of();
        Set<String> known = new LinkedHashSet<>();
        TABLE.stream().filter(t -> t.kind() == base.kind() && t.engine().equals(base.engine()))
                .forEach(t -> known.addAll(t.pipeline().roles().keySet()));
        return roles.stream().filter(r -> !known.contains(r)).toList();
    }

    /**
     * A model of one file, drawn by its kind alone: its input, the model in {@code role}, its output. A kind of null (one
     * that can't be told) is drawn as input, model, output. {@code more} are further files of the same model (a split
     * GGUF's later parts), each a {@link #DATA} file of the first.
     */
    public static Pipeline single(Kind kind, String role, List<String> more) {
        Builder b = new Builder(kind, "");
        String[] io = io(kind);
        for (int i = 0; i < io.length - 2; i += 2) b.in(io[i], io[i + 1]);
        b.out(io[io.length - 2], io[io.length - 1]);
        Role r = singleRole(kind);
        b.role(role, r.category(), r.label(), r.about());
        for (int i = 0; i < io.length - 2; i += 2) b.edge(io[i], role, null);
        b.edge(role, io[io.length - 2], null);
        for (String m : more) b.supporting(m, DATA, role, "More of the model", "More of the model's weights, split across files");
        return b.build().pipeline();
    }

    /** A kind's inputs then its output, as id, label pairs. */
    private static String[] io(Kind kind) {
        if (kind == null) return new String[] {"input", "Input", "output", "Output"};
        return switch (kind) {
            case CHAT -> new String[] {"prompt", "Prompt", "text", "Reply"};
            case VISION -> new String[] {"prompt", "Prompt", "image", "Image", "text", "Reply"};
            case EMBEDDING -> new String[] {"text", "Text", "vector", "Embedding"};
            case RERANK -> new String[] {"query", "Query", "documents", "Documents", "scores", "Scores"};
            case SPEECH -> new String[] {"text", "Text", "speech", "Speech"};
            case TRANSCRIPTION -> new String[] {"audio", "Recording", "text", "Transcript"};
            case IMAGE -> new String[] {"prompt", "Prompt", "picture", "Image"};
            case SONG -> new String[] {"style", "Style", "lyrics", "Lyrics", "song", "Song"};
            case VIDEO -> new String[] {"prompt", "Prompt", "frames", "Frames"};
            case DETECTION -> new String[] {"image", "Image", "prompt", "Prompt", "boxes", "Boxes"};
            case SEGMENTATION -> new String[] {"image", "Image", "box", "Box or point", "mask", "Mask"};
            case VAD -> new String[] {"audio", "Recording", "segments", "Speech segments"};
        };
    }

    /** What the one file of a model of a kind is. */
    private static Role singleRole(Kind kind) {
        if (kind == null) return new Role(MODEL, "Model", "The model's weights, in one file");
        return switch (kind) {
            case CHAT -> new Role(MODEL, "Language model", "Reads the conversation and writes the reply");
            case VISION -> new Role(MODEL, "Vision-language model", "Reads the prompt and the image, and answers");
            case EMBEDDING -> new Role(MODEL, "Embedding model", "Turns text into a vector that captures its meaning");
            case RERANK -> new Role(MODEL, "Reranker", "Scores how well each document answers the query");
            case SPEECH -> new Role(MODEL, "Speech model", "Reads text aloud");
            case TRANSCRIPTION -> new Role(MODEL, "Speech-to-text model", "Listens to the recording and writes down what is said");
            case IMAGE -> new Role(MODEL, "Image model", "Draws a picture from the prompt");
            case SONG -> new Role(MODEL, "Song model", "Makes a song from the style and lyrics");
            case VIDEO -> new Role(MODEL, "Video model", "Makes a video from the prompt");
            case DETECTION -> new Role(MODEL, "Detector", "Finds the things the prompt names, as boxes");
            case SEGMENTATION -> new Role(MODEL, "Segmentation model", "Outlines the thing the box marks, as a mask");
            case VAD -> new Role(MODEL, "Voice activity detector", "Finds the parts of the recording that have speech");
        };
    }
}
