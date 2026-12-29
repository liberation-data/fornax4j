package org.fornax4j.studio;

import org.fornax4j.HfCache;
import org.fornax4j.LocalModels;
import org.fornax4j.api.Capability;
import org.fornax4j.hub.FineTunes;
import org.fornax4j.hub.GgufHeader;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelKinds;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.TextEncoders;
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.SpeechRecognition;
import org.fornax4j.sd.VideoGeneration;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What in the Hugging Face cache Fornax can run, as the studio offers it:
 * <ul>
 *   <li><b>chat</b>: every GGUF language model in the cache (llama.cpp), found by scanning it, but the speech-only models
 *       (whose mmproj makes or transcribes audio, and doesn't also chat), embedders, rerankers, stem-separation models
 *       and the text encoders image and video models use; a {@code .gguf} whose header can't be read isn't one, and is
 *       listed apart, with why ({@link #unreadable});</li>
 *   <li><b>image</b>, <b>song</b> and <b>video</b>: the presets the Fornax examples use (stable-diffusion.cpp, ACE-Step,
 *       YuE2, LTX-2.5), each a set of files, available when all of them are downloaded;</li>
 *   <li><b>vision</b>: the vision language models Fornax knows by name ({@link LlamaModel.Weights}), each a GGUF and its
 *       mmproj (llama.cpp's mtmd), for the Inspect window;</li>
 *   <li><b>transcription</b>: speech to text, the catalogue's sets ({@link ModelCatalog}): Whisper (whisper.cpp, with
 *       each word's times) by default, or Qwen3-ASR (llama.cpp's mtmd), faster but text alone.</li>
 * </ul>
 * Read afresh on each call, so a model downloaded while the studio runs shows up on the next refresh.
 */
final class Catalog {

    /**
     * What a model does. An {@code embedding}, {@code speech}, {@code stems} or {@code rerank} model is only ever a
     * Fornax4j Server's ({@link ServerModels}): Studio lists the server's for the person to load, unload and pin there,
     * for the apps that use the server, and runs none. Each is spelled as the server's {@code kind} says it.
     */
    enum Kind {
        chat, image, song, video, vision, transcription, embedding, speech, stems, rerank;

        /**
         * What a model of this kind is used for, as {@link LocalModels#traits} takes it: chat for a vision model too, whose
         * catalogue set then adds {@code VISION}.
         */
        Capability use() {
            return switch (this) {
                case chat, vision -> Capability.CHAT;
                case image -> Capability.IMAGE;
                case song -> Capability.SONG;
                case video -> Capability.VIDEO;   // fornax-sd's VideoProvider in-process, or a Fornax4j Server's /v1/videos
                case transcription -> Capability.TRANSCRIPTION;
                case embedding -> Capability.EMBEDDING;
                case speech -> Capability.SPEECH;
                case stems -> Capability.STEMS;
                case rerank -> Capability.RERANK;
            };
        }
    }

    /** One file a model needs: which part it is, where on the Hub it comes from, and where it is now (or null). */
    record Part(String role, String repo, String file, Path path) {
        boolean present() { return path != null; }
    }

    /**
     * A model the studio can load. {@code defaults} are the generation settings the preset suggests (steps, guidance,
     * size, ...), which the page fills its form with. {@code license} is said where the weights' license limits what
     * may be done with what they make (null otherwise).
     */
    record Model(String id, Kind kind, String name, String engine, List<Part> parts, Map<String, Object> defaults, String license) {
        boolean available() { return parts.stream().allMatch(Part::present); }

        Model licensed(String license) { return new Model(id, kind, name, engine, parts, defaults, license); }

        /** The same model loaded without one of its parts (LTX without its audio VAE), as a model of its own in the pool. */
        Model without(String role, String idSuffix, String nameSuffix) {
            return new Model(id + idSuffix, kind, name + nameSuffix, engine,
                    parts.stream().filter(p -> !p.role().equals(role)).toList(), defaults, license);
        }

        /**
         * The same model with {@code part} in place of its own of that role (an image model with another text encoder,
         * #813), as a model of its own in the pool, keyed {@code id}; its name stays its own, which is what a refusal
         * or a status names it by.
         */
        Model with(Part part, String id) {
            return new Model(id, kind, name, engine, parts.stream().map(p -> p.role().equals(part.role()) ? part : p).toList(),
                    defaults, license);
        }

        long sizeBytes() {
            long n = 0;
            for (Part p : parts) {
                if (!p.present()) continue;
                try { n += Files.size(p.path()); } catch (IOException e) { throw new UncheckedIOException(e); }
            }
            return n;
        }

        Path path(String role) {
            return parts.stream().filter(p -> p.role().equals(role)).findFirst().map(Part::path).orElse(null);
        }
    }

    /**
     * The catalogue set {@code m} is: the one its id names ({@code vision:qwen3-vl-4b} is the set {@code qwen3-vl-4b}'s
     * alias), else the one whose GGUF it is (a chat model the studio found in the cache by its file); null for neither.
     */
    static ModelSet set(Model m) {
        ModelSet set = ModelCatalog.byName(m.id()).orElse(null);
        if (set != null) return set;
        Part gguf = m.parts().stream().filter(p -> p.role().equals("gguf")).findFirst().orElse(null);
        if (gguf == null) return null;
        return ModelCatalog.all().stream().filter(s -> s.part("gguf").map(p -> p.sources().stream()
                .anyMatch(f -> f.repo().equalsIgnoreCase(gguf.repo()) && f.file().equals(gguf.file()))).orElse(false))
                .findFirst().orElse(null);
    }

    /**
     * What {@code m} can do, as a Fornax4j Server's {@code /v1/models} and {@code Fornax.models()} say it, through the
     * same mapping ({@link LocalModels#traits}): a catalogue chat model's traits are what the catalogue declares for it
     * ({@code TOOLS} among them where it calls tools, as the website's Tools segment shows), downloaded or not; any other
     * chat model's are what {@code template} reads from its GGUF's chat template once it is here
     * ({@link LlamaModel#templateTraits}), so one not downloaded yet isn't known to call tools. The template is read only
     * for such a model.
     */
    static Set<Capability> traits(Model m, Function<Path, Set<Capability>> template) {
        Capability use = m.kind().use();
        ModelSet set = set(m);
        if (use != Capability.CHAT || LocalModels.declares(use, set)) return LocalModels.traits(use, set, Set.of());
        Path gguf = m.path("gguf");
        return LocalModels.traits(use, set, gguf == null ? Set.of() : template.apply(gguf));
    }

    /**
     * The image presets a chat model found in the cache is a text encoder for, by their ids ({@code image:flux3-klein}),
     * when the model card pulled beside its GGUF says it is one ({@link TextEncoders#imageSets}): a fine-tune of an image
     * model's own encoder, published as a language model, whose header alone reads as chat's (#758). It stays a chat
     * model here, as it is one to llama.cpp; this is for the page to say what it is for, and which image models take it.
     * An empty list for a text encoder that fits none of them; null for any other model, a catalogue set's included.
     */
    List<String> textEncoderFor(Model m) {
        Path gguf = m.path("gguf");
        if (m.kind() != Kind.chat || gguf == null || set(m) != null) return null;
        return TextEncoders.imageSets(gguf, header(gguf)).map(Catalog::presetIds).orElse(null);
    }

    /** Image sets by the ids of the presets the studio lists them as: each set's {@code image:} alias. */
    static List<String> presetIds(List<ModelSet> sets) {
        return sets.stream().map(s -> s.aliases().stream().filter(a -> a.startsWith("image:")).findFirst()
                .orElse("image:" + s.id())).toList();
    }

    /**
     * Traits as Studio's routes list them, as {@code capabilities}: each lower case, in {@link Capability}'s order, as a
     * Fornax4j Server's {@code /v1/models} names them ({@code ["chat", "tools", "thinking"]}).
     */
    static List<String> wire(Set<Capability> traits) {
        return traits.stream().sorted().map(c -> c.name().toLowerCase(Locale.ROOT)).toList();
    }

    /**
     * What the catalogue declares a set can do ({@link ModelCatalog#declared}), as Get models lists it, here or with a
     * server: known before it is downloaded, and the data the website's model picker segments by ({@code tools} for a
     * chat model that calls tools).
     */
    static List<String> declared(ModelSet s) { return wire(ModelCatalog.declared(s)); }

    static final String YUE2 = "Serveurperso/YuE2-GGUF";
    /** YuE2's weights' license, as Fornax's README and website say it. */
    static final String YUE2_LICENSE = "CC BY-NC 4.0: no commercial use of the weights or of what they make";

    /** The vision language models the Inspect window offers, as Fornax names them; the first is its default. */
    static final List<LlamaModel.Weights> VISION = List.of(
            LlamaModel.Weights.QWEN3_VL_4B, LlamaModel.Weights.PADDLEOCR_VL, LlamaModel.Weights.MEDGEMMA_4B, LlamaModel.Weights.OCRIA_1,
            LlamaModel.Weights.QWEN3_5_4B, LlamaModel.Weights.QWEN3_5_9B, LlamaModel.Weights.GEMMA4_E4B,
            LlamaModel.Weights.GEMMA4_26B, LlamaModel.Weights.QWEN3_8_27B, LlamaModel.Weights.INKLING_2_MINI,
            LlamaModel.Weights.QWEN4_35B);

    // GGUFs in the cache that aren't chat models: the song engines' own weights, ERNIE-Image's diffusion model, embedders,
    // VAEs and vision projectors, the vision models that don't also chat, which the Inspect window loads with their
    // projectors (Qwen3.5, Gemma 4, Qwen3.8, Inkling and Qwen4 are in both; GLM-OCR and LightOnOCR-2, which fornax see runs,
    // it doesn't offer yet), and Qwen3-ASR (its audio projector keeps it out too, when
    // its header can be read).
    private static final Set<String> NOT_CHAT_REPOS = Set.of("Serveurperso/ACE-Step-1.5-GGUF", YUE2, "unsloth/ERNIE-Image-Turbo-GGUF",
            LlamaModel.Weights.QWEN3_VL_4B.repo, LlamaModel.Weights.PADDLEOCR_VL.repo, LlamaModel.Weights.MEDGEMMA_4B.repo,
            LlamaModel.Weights.OCRIA_1.repo, LlamaModel.Weights.GLM_OCR.repo, LlamaModel.Weights.LIGHTONOCR_2_1B.repo,
            LlamaModel.Weights.QWEN3_ASR_0_6B.repo, LlamaModel.Weights.QWEN3_ASR_1_7B.repo);
    private static final Pattern NOT_CHAT_FILE = Pattern.compile("(?i).*(embed|vae|mmproj|reranker).*");
    // Of a split GGUF, the first shard names the model (llama.cpp loads the rest beside it).
    private static final Pattern SHARD = Pattern.compile("(?i)(.*)-(\\d{5})-of-(\\d{5})\\.gguf");

    private final Path root;
    private final List<Path> folders;
    /** Where the fine-tunes a pull has kept are read from ({@link #fineTunePresets}); null for none, as in a test. */
    private final FineTunes fineTunes;
    /** The headers read, by file, with the size and time it had: a listing reopens only a file that has changed since. */
    private final Map<Path, Header> headers = new java.util.concurrent.ConcurrentHashMap<>();

    /** {@code unreadable}: why the header can't be read whole ({@link #reason}), or null when it can. */
    private record Header(long size, java.nio.file.attribute.FileTime modified, Map<String, Object> metadata, String unreadable) {}

    /**
     * A {@code .gguf} the chat scan found whose GGUF header can't be read (the file isn't a GGUF, or its header is cut
     * short or damaged), so llama.cpp can't load it: not offered as a chat model, but listed, so the person sees what is
     * wrong with it (#715). {@code file} is its path in the repo, {@code path} where it is, {@code reason} why, in words.
     */
    record Unreadable(String repo, String file, Path path, String reason) {}

    Catalog(Path root) { this(root, List.of()); }

    /**
     * Model folders are searched after the Hugging Face cache, each for a part's file in a folder named for its repo, then
     * at its path in the repo (as ComfyUI's models folder keeps them: diffusion_models/…, text_encoders/…, vae/…).
     */
    Catalog(Path root, List<Path> folders) { this(root, folders, null); }

    /** {@link #Catalog(Path, List)}, listing too the fine-tunes kept in {@code fineTunes} (null for none). */
    Catalog(Path root, List<Path> folders, FineTunes fineTunes) { this.root = root; this.folders = List.copyOf(folders); this.fineTunes = fineTunes; }

    /**
     * The Hugging Face cache, then the model folders that are set, by any of the names {@link ModelFolders#configured} reads;
     * and the fine-tunes a pull has kept in the account's sets ({@link FineTunes#standard}).
     */
    Catalog() { this(HfCache.root(), ModelFolders.configured().dirs(), FineTunes.standard()); }

    Path root() { return root; }

    /**
     * A file found for a request ({@code file}: a text encoder in this catalogue's cache, #813) as the part {@code role}
     * of a model: by its repo and its path in the repo where it is in a snapshot of the cache, so that the files view
     * doesn't delete it while a model the pool holds uses it ({@link Studio#filesInUse}); a repo of null where it is
     * elsewhere (a model folder: the person's own, which that view neither lists nor deletes).
     */
    Part part(String role, Path file) {
        Path rel = file.toAbsolutePath().normalize();
        Path cache = root.toAbsolutePath().normalize();
        if (rel.startsWith(cache)) {
            rel = cache.relativize(rel);
            String folder = rel.getNameCount() > 3 ? rel.getName(0).toString() : "";
            if (folder.startsWith("models--") && rel.getName(1).toString().equals("snapshots")) {
                String repo = folder.substring("models--".length()).replace("--", "/");
                String path = rel.subpath(3, rel.getNameCount()).toString().replace(java.io.File.separatorChar, '/');
                return new Part(role, repo, path, file);
            }
        }
        return new Part(role, null, file.getFileName().toString(), file);
    }

    /** The model folders searched after the cache. */
    List<Path> folders() { return folders; }

    List<Model> models() { return models(new ArrayList<>()); }

    /**
     * {@link #models()}, adding to {@code unreadable} what {@link #unreadable} gives, from the same scan: a listing that
     * shows both sees each file once, as a model or as unreadable, though it changes meanwhile.
     */
    List<Model> models(List<Unreadable> unreadable) {
        List<Model> all = scan(unreadable);
        List<Model> images = imagePresets(), videos = videoPresets();
        all.addAll(images);
        all.addAll(songPresets());
        all.addAll(videos);
        all.addAll(fineTunePresets(Stream.concat(images.stream(), videos.stream()).toList()));
        all.addAll(visionPresets());
        all.addAll(transcriptionPresets());
        return all;
    }

    Optional<Model> find(String id) { return models().stream().filter(m -> m.id().equals(id)).findFirst(); }

    // ---- chat: scanned ----

    /** A file's metadata, as {@link GgufHeader#read} gives it, from {@link #headers} while the file is unchanged. */
    Map<String, Object> header(Path file) { return read(file).metadata(); }

    /**
     * The file's header, read whole ({@link GgufHeader#contents}: its metadata and its tensors' table) the first time and
     * again only once the file has changed; one that can't be read whole has the metadata before the damage, as
     * {@link GgufHeader#read} gives it, and why.
     */
    private Header read(Path file) {
        java.nio.file.attribute.BasicFileAttributes now;
        try { now = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class); }   // through the cache's link
        catch (IOException gone) { headers.remove(file); return new Header(-1, null, Map.of(), reason(gone)); }
        Header h = headers.get(file);
        if (h != null && h.size() == now.size() && h.modified().equals(now.lastModifiedTime())) return h;
        Header read;
        try { read = new Header(now.size(), now.lastModifiedTime(), GgufHeader.contents(file).metadata(), null); }
        catch (IOException e) { read = new Header(now.size(), now.lastModifiedTime(), GgufHeader.read(file), reason(e)); }
        headers.put(file, read);
        return read;
    }

    /** Why a header can't be read, in words, from what {@link GgufHeader#contents} threw. */
    private static String reason(IOException e) {
        // a file system's message is the file's path, which the listing gives apart: its reason instead
        String why = e instanceof java.io.EOFException || e.getMessage() == null ? "cut short"
                : e instanceof java.nio.file.AccessDeniedException ? "permission denied"
                : e instanceof java.nio.file.FileSystemException f ? java.util.Objects.requireNonNullElse(f.getReason(), "it can't be opened")
                : e.getMessage();
        return "its GGUF header can't be read: " + why;
    }

    List<Model> chatModels() { return scan(new ArrayList<>()); }

    /**
     * The {@code .gguf} files the chat scan finds whose GGUF header can't be read, which it doesn't offer as chat models,
     * each with why, in the scan's order. The catalogue's own files, projectors, embedders and the like by their names,
     * and a split model's shards after its first, aren't scanned, so aren't listed.
     */
    List<Unreadable> unreadable() {
        List<Unreadable> out = new ArrayList<>();
        scan(out);
        return out;
    }

    /** The chat models in the cache, adding to {@code unreadable} each {@code .gguf} whose header can't be read. */
    private List<Model> scan(List<Unreadable> unreadable) {
        List<Model> out = new ArrayList<>();
        if (!Files.isDirectory(root)) return out;
        try (Stream<Path> repos = Files.list(root)) {
            for (Path repoDir : repos.filter(p -> p.getFileName().toString().startsWith("models--")).sorted().toList()) {
                String repo = repoDir.getFileName().toString().substring("models--".length()).replace("--", "/");
                if (NOT_CHAT_REPOS.contains(repo)) continue;
                // The same file in several snapshots is one model: refs/main's, as HfCache has the repo's files.
                Map<String, Path> files = new LinkedHashMap<>();
                HfCache.files(root, repo).forEach((f, p) -> { if (f.toLowerCase(Locale.ROOT).endsWith(".gguf")) files.put(f, p); });
                for (var e : files.entrySet()) {
                    String file = e.getKey();
                    String base = Path.of(file).getFileName().toString();
                    if (NOT_CHAT_FILE.matcher(base).matches()) continue;
                    var shard = SHARD.matcher(base);
                    if (shard.matches() && !shard.group(2).equals("00001")) continue;   // the first shard names the model
                    // an optional part of a catalogue set (FLUX 3 Image Klein's prompt upsampler, #773) is that set's
                    // helper, which Studio doesn't run: not a chat model of its own, though its header is one's
                    if (ModelCatalog.withOptionalFile(repo, file).isPresent()) continue;
                    // a chat model only by the rule lookups, the server and fornax pull share (#707): a language model
                    // llama.cpp's chat path loads, by its header. Not an embedder or reranker, by its name or its
                    // header's pooling type, which no chat model has (fornax-studio#152, #589); a stem-separation model;
                    // a text encoder that an image or video model uses (#590); an image, video, speech or speech-
                    // recognition model's file;
                    // or one whose header doesn't say (no tokenizer), whatever its name
                    Header header = read(e.getValue());
                    // A speech model (text to speech, speech recognition, voice cloning) on a chat model's architecture
                    // is told by the projector beside it, which makes or transcribes audio, as fornax list and the
                    // server tell it (#736); an audio chat model, which hears or speaks and also chats, stays
                    Map<String, Object> h = ModelKinds.beside(header.metadata(), e.getValue(), this::header);
                    var use = ModelKinds.use(h);
                    if (GgufHeader.embedding(h).isPresent() || use.isPresent() && use.get() != Capability.CHAT) continue;
                    // One whose header can't be read whole, and doesn't say before the damage that it is another kind
                    // (an LTX GGUF's tensor names are longer than llama.cpp takes), isn't a GGUF llama.cpp loads:
                    // listed apart, with why, not as chat (#715), as fornax list says it is unknown
                    if (header.unreadable() != null) {
                        unreadable.add(new Unreadable(repo, file, e.getValue(), header.unreadable()));
                        continue;
                    }
                    if (use.isEmpty()) continue;
                    List<Part> parts = new ArrayList<>();
                    if (shard.matches()) {
                        int n = Integer.parseInt(shard.group(3));
                        String dir = file.contains("/") ? file.substring(0, file.lastIndexOf('/') + 1) : "";
                        for (int k = 1; k <= n; k++) {
                            String f = dir + String.format("%s-%05d-of-%05d.gguf", shard.group(1), k, n);
                            parts.add(new Part(k == 1 ? "gguf" : "shard", repo, f, files.get(f)));
                        }
                    } else {
                        parts.add(new Part("gguf", repo, file, e.getValue()));
                    }
                    String name = base.replaceAll("(?i)(-\\d{5}-of-\\d{5})?\\.gguf$", "");
                    out.add(new Model("chat:" + repo + "/" + file, Kind.chat, name, "llama.cpp", parts,
                            chatDefaults(), null));
                }
            }
        } catch (IOException e) { throw new UncheckedIOException(e); }
        return out;
    }

    /** A chat model's generation settings, which the page fills its form with: a fresh map, for the caller to keep. */
    static Map<String, Object> chatDefaults() { return Json.obj("maxTokens", 1024L, "temperature", 0.7, "contextSize", 8192L); }

    /** {@link #chatDefaults()}, with the model's own where its catalogue set has them ({@link #withModelsOwn}). */
    static Map<String, Object> chatDefaults(ModelSet set) { return withModelsOwn(chatDefaults(), set); }

    /**
     * MedGemma's {@code frequencyPenalty} default, for free text, as the catalogue gives it ({@link ModelCatalog#chatDefaults}):
     * 0.1 already stopped its review on Vulkan, 0.2 on the CPU.
     */
    static final double MEDGEMMA_FREQUENCY_PENALTY = ModelCatalog.MEDGEMMA_FREQUENCY_PENALTY;

    /** A vision model's, greedy as reading a document wants, before a preset's own: a fresh map, for the caller to change. */
    static Map<String, Object> visionDefaults() { return Json.obj("maxTokens", 1024L, "temperature", 0.0, "contextSize", 8192L); }

    /** {@link #visionDefaults()}, with the model's own where its catalogue set has them ({@link #withModelsOwn}). */
    static Map<String, Object> visionDefaults(ModelSet set) { return withModelsOwn(visionDefaults(), set); }

    /**
     * {@code defaults} with the model's own sampling, where its catalogue set (null for none) has it
     * ({@link ModelCatalog#chatDefaults}): its {@code frequencyPenalty} (MedGemma's). The routes that start a chat take
     * it from here for free text where the page sends none ({@code StudioServer.frequencyPenalty}). Only a model named
     * by its catalogue name has one: a vision preset, or a server's model it serves by that name. A chat model Studio
     * found in the cache by its file has none, as a GGUF by path or reference has none anywhere in Fornax4j (#835).
     */
    private static Map<String, Object> withModelsOwn(Map<String, Object> defaults, ModelSet set) {
        Double penalty = set == null ? null : ModelCatalog.chatDefaults(set.id()).frequencyPenalty();
        if (penalty != null) defaults.put("frequencyPenalty", penalty);
        return defaults;
    }

    // ---- image, song and video: presets, as the Fornax examples have them ----

    List<Model> imagePresets() {
        String qwenVl = "split_files/text_encoders/qwen_2.5_vl_7b_fp8_scaled.safetensors";
        return List.of(
                preset("image:flux2-klein", Kind.image, "FLUX.2 [klein] base 4B", "stable-diffusion.cpp",
                        refImages("flux2-klein", Json.obj("width", 768L, "height", 768L, "steps", 12L, "cfg", 4.0)),
                        part("diffusion_model", "black-forest-labs/FLUX.2-klein-base-4b-fp8", "flux-2-klein-base-4b-fp8.safetensors"),
                        part("vae", "Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors"),
                        part("llm", "Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors")),
                // distilled: 16 steps, no guidance; edits or composes from up to 10 reference images
                preset("image:flux3-klein", Kind.image, "FLUX 3 Image Klein", "stable-diffusion.cpp",
                        refImages("flux3-klein", Json.obj("width", 1024L, "height", 1024L, "steps", 16L, "cfg", 1.0)),
                        part("diffusion_model", "leejet/flux-3-image-klein-GGUF", "flux3-image-klein-Q8_0.gguf"),
                        part("vae", "Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors"),
                        part("llm", "Qwen/Qwen3-VL-4B-Instruct-GGUF", "Qwen3VL-4B-Instruct-Q4_K_M.gguf")).licensed(ModelCatalog.FLUX_KOMMUNITY_LICENSE),
                preset("image:qwen-image-2512", Kind.image, "Qwen-Image 2512", "stable-diffusion.cpp",
                        Json.obj("width", 1024L, "height", 1024L, "steps", 20L, "cfg", 2.5),
                        part("diffusion_model", "Comfy-Org/Qwen-Image_ComfyUI", "split_files/diffusion_models/qwen_image_2512_fp8_e4m3fn.safetensors"),
                        part("vae", "Comfy-Org/Qwen-Image_ComfyUI", "split_files/vae/qwen_image_vae.safetensors"),
                        anyPart("llm", "Comfy-Org/Qwen-Image_ComfyUI", qwenVl, "Comfy-Org/HunyuanVideo_1.5_repackaged", qwenVl)),
                // edits a reference image, which it needs; Qwen-Image's VAE and text encoder
                preset("image:qwen-image-edit", Kind.image, "Qwen-Image-Edit 2511", "stable-diffusion.cpp",
                        refImages("qwen-image-edit", Json.obj("width", 1024L, "height", 1024L, "steps", 20L, "cfg", 2.5)),
                        part("diffusion_model", "Comfy-Org/Qwen-Image-Edit_ComfyUI", "split_files/diffusion_models/qwen_image_edit_2511_bf16.safetensors"),
                        part("vae", "Comfy-Org/Qwen-Image_ComfyUI", "split_files/vae/qwen_image_vae.safetensors"),
                        anyPart("llm", "Comfy-Org/Qwen-Image_ComfyUI", qwenVl, "Comfy-Org/HunyuanVideo_1.5_repackaged", qwenVl)),
                // distilled: 8 steps, no guidance
                preset("image:z-image-turbo", Kind.image, "Z-Image Turbo", "stable-diffusion.cpp",
                        Json.obj("width", 1024L, "height", 1024L, "steps", 8L, "cfg", 1.0),
                        part("diffusion_model", "Comfy-Org/z_image_turbo", "split_files/diffusion_models/z_image_turbo_bf16.safetensors"),
                        part("vae", "Comfy-Org/z_image_turbo", "split_files/vae/ae.safetensors"),
                        part("llm", "Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors")),
                preset("image:ernie-image-turbo", Kind.image, "ERNIE-Image-Turbo", "stable-diffusion.cpp",
                        Json.obj("width", 1024L, "height", 1024L, "steps", 8L, "cfg", 1.0),
                        part("diffusion_model", "unsloth/ERNIE-Image-Turbo-GGUF", "ernie-image-turbo-Q8_0.gguf"),
                        part("vae", "Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors"),
                        part("llm", "unsloth/Ministral-3-3B-Instruct-2512-GGUF", "Ministral-3-3B-Instruct-2512-Q8_0.gguf")));
    }

    /**
     * The fine-tunes a pull has kept (fornax4j#931, #980) of a set one of {@code presets} runs, each as that preset with the
     * fine-tune's own parts: {@code <kind>:<reference>}, named by the short name its pull gave it (else its reference),
     * with its base's defaults and the fine-tune's licence. A preset is the base's where it takes the base's diffusion
     * model from one of that part's sources, as preset ids aren't all catalogue names. A part it takes from its base is
     * the preset's, found where the preset found it (either of two repos, as {@link #anyPart} has it); its own is the
     * file of the commit its pull pinned, as the hub's status has it, not another snapshot's at that path. A fine-tune
     * whose manifest can't be read, or of a set no preset runs, isn't listed.
     */
    List<Model> fineTunePresets(List<Model> presets) {
        if (fineTunes == null) return List.of();
        List<ModelSet> catalogue = ModelCatalog.all();
        List<Model> out = new ArrayList<>();
        for (ModelSet set : fineTunes.saved(catalogue)) {
            ModelSet base = ModelCatalog.base(set);
            Optional<Model> preset = presets.stream().filter(p -> runs(p, base)).findFirst();
            if (preset.isEmpty()) continue;
            Model p = preset.get();
            List<Part> parts = p.parts().stream().map(pp -> set.part(pp.role())
                    .filter(own -> !base.part(pp.role()).equals(Optional.of(own)))
                    .map(own -> pinned(pp.role(), own.primary())).orElse(pp)).toList();
            out.add(new Model(p.kind() + ":" + set.id(), p.kind(), fineTunes.nameOf(set, catalogue).orElse(set.id()), p.engine(),
                    parts, p.defaults(), set.license()));
        }
        return out;
    }

    /** A part by its source, at the revision it names, else in the model folders. */
    private Part pinned(String role, ModelSet.Source source) {
        Path p = HfCache.find(root, source).orElse(null);
        if (p == null) p = inFolders(source.repo(), source.file());
        return new Part(role, source.repo(), source.file(), p);
    }

    /** Whether the preset takes the set's diffusion model from one of that part's sources. */
    private static boolean runs(Model preset, ModelSet set) {
        return preset.parts().stream().filter(p -> p.role().equals("diffusion_model")).anyMatch(p -> set.part("diffusion_model")
                .map(sp -> sp.sources().stream().anyMatch(src -> src.repo().equals(p.repo()) && src.file().equals(p.file()))).orElse(false));
    }

    /**
     * An image preset's defaults, with "refImages" as the catalogue's set takes them ({@link ModelCatalog#takesRefImages}):
     * "required" for one that edits a picture, "optional" for one that may compose from some, and absent for the rest;
     * and "maxRefImages", the most it takes in one request ({@link ModelCatalog#maxRefImages}), as a server holds it to.
     */
    private static Map<String, Object> refImages(String set, Map<String, Object> defaults) {
        ModelSet m = ModelCatalog.require(set);
        if (ModelCatalog.takesRefImages(m)) {
            defaults.put("refImages", ModelCatalog.needsRefImage(m) ? "required" : "optional");
            defaults.put("maxRefImages", (long) ModelCatalog.maxRefImages(m));
        }
        return defaults;
    }

    List<Model> songPresets() {
        String ace = "Serveurperso/ACE-Step-1.5-GGUF";
        Map<String, Object> song = Json.obj("duration", 60L, "bpm", 96L, "keyscale", "G major", "steps", 8L, "cfg", 1.0, "shift", 3.0);
        return List.of(
                preset("song:acestep-turbo", Kind.song, "ACE-Step 1.5 turbo", "acestep.cpp", song,
                        part("text_encoder", ace, "Qwen3-Embedding-0.6B-Q8_0.gguf"),
                        part("dit", ace, "acestep-v15-turbo-Q8_0.gguf"),
                        part("vae", ace, "vae-BF16.gguf")),
                preset("song:acestep-turbo-lm4b", Kind.song, "ACE-Step 1.5 turbo + 4B LM", "acestep.cpp", song,
                        part("lm", ace, "acestep-5Hz-lm-4B-Q8_0.gguf"),
                        part("text_encoder", ace, "Qwen3-Embedding-0.6B-Q8_0.gguf"),
                        part("dit", ace, "acestep-v15-turbo-Q8_0.gguf"),
                        part("vae", ace, "vae-BF16.gguf")),
                preset("song:acestep-xl-turbo", Kind.song, "ACE-Step 1.5 XL turbo", "acestep.cpp", song,
                        part("text_encoder", ace, "Qwen3-Embedding-0.6B-Q8_0.gguf"),
                        part("dit", ace, "acestep-v15-xl-turbo-Q8_0.gguf"),
                        part("vae", ace, "vae-BF16.gguf")),
                // Yue2Song's files. YuE2 takes no BPM or key: its style says them, in words.
                preset("song:yue2-3b", Kind.song, "YuE2 3B", "yue2.cpp", Json.obj("duration", 60L),
                        part("model", YUE2, "YuE2-3B-Q8_0.gguf"),
                        part("vae", YUE2, "YuE2-Vae-F32.gguf")).licensed(YUE2_LICENSE));
    }

    /**
     * LTX-2.5 through stable-diffusion.cpp, with VideoClip's files: the transformer, Gemma text encoder, video and audio
     * VAEs, and the x2 latent upscaler its two-stage recipe refines with. Sizes are the draft's; two-stage doubles them.
     * The "twoStage" default says whether the model has that recipe, and "cfgFixed" that it takes no guidance but 1.
     */
    List<Model> videoPresets() {
        String ltx = "Lightricks/LTX-2.5";
        List<Model> out = new ArrayList<>();
        for (String variant : List.of("distilled", "dev")) {
            boolean distilled = variant.equals("distilled");
            var d = VideoGeneration.defaults(ModelCatalog.require("ltx-2.5-" + variant));   // fornax-api's VideoMaker's too
            out.add(preset("video:ltx-2.5-" + variant, Kind.video, "LTX-2.5 22B" + (distilled ? " (recommended)" : " dev (experimental)"), "stable-diffusion.cpp",
                    Json.obj("width", (long) d.width(), "height", (long) d.height(), "frames", (long) d.frames(),
                            "fps", (long) d.fps(), "steps", (long) d.steps(), "cfg", d.cfg(), "strength", d.strength(),
                            "twoStage", d.twoStage(), "cfgFixed", d.cfgFixed()),
                    part("diffusion_model", ltx, "diffusion_models/ltx-2.5-22b-" + variant + "-transformer-comfy-int8-convrot.safetensors"),
                    part("llm", ltx, "text_encoders/gemma4-12b-with-proj-ltx-2.5-comfy-int8-convrot.safetensors"),
                    part("vae", ltx, "vae/ltx-2.5-video-vae-conv-bf16.safetensors"),
                    part("audio_vae", ltx, "vae/ltx-2.5-audio-vae-bf16.safetensors"),
                    part("upscaler", ltx, "latent_upscale_models/ltx-2.5-latent-spatial-upscaler-x2-bf16-1.0.safetensors")));
        }
        return out;
    }

    /**
     * The vision models, each a GGUF and its mmproj, with the files and license the catalogue gives it. Greedy by
     * default, as reading a document wants. PaddleOCR-VL takes a task prompt ("OCR:"), not a question, and doesn't fill a
     * JSON schema well: its {@code ocr} default says so, and the backend then has another vision model fill the schema
     * from the text it reads.
     */
    List<Model> visionPresets() {
        List<Model> out = new ArrayList<>();
        for (var w : VISION) {
            boolean ocr = w == LlamaModel.Weights.PADDLEOCR_VL;
            // its files and license as the catalogue pins them, and its own frequency penalty (MedGemma's, #832)
            ModelSet set = ModelCatalog.require(visionId(w));
            var defaults = visionDefaults(set);
            if (ocr) defaults.put("ocr", true);
            // OCRia-1 writes the page twice with thinking on (inside its think block, then again); a page takes more context
            if (w == LlamaModel.Weights.OCRIA_1) {
                defaults.put("thinking", false);
                defaults.put("prompt", "Transcribe this page in markdown.");
                defaults.put("maxTokens", 4096L);
                defaults.put("contextSize", 16384L);
            }
            // Qwen3.5 can reason until maxTokens runs out: thinking off, as the CLI has it (ModelCatalog.thinksTooLong)
            if (w != LlamaModel.Weights.OCRIA_1 && org.fornax4j.hub.ModelCatalog.thinksTooLong(visionId(w)))
                defaults.put("thinking", false);
            // a model split across files has each file as a part
            var m = preset(visionId(w), Kind.vision, switch (w) {
                        case QWEN3_VL_4B -> "Qwen3-VL 4B";
                        case PADDLEOCR_VL -> "PaddleOCR-VL 1.6";
                        case MEDGEMMA_4B -> "MedGemma 1.5 4B";
                        case OCRIA_1 -> "OCRia-1 4B";
                        case QWEN3_5_4B -> "Qwen3.5 4B";
                        case QWEN3_5_9B -> "Qwen3.5 9B";
                        case GEMMA4_E4B -> "Gemma 4 E4B";
                        case GEMMA4_26B -> "Gemma 4 26B-A4B";
                        case QWEN3_8_27B -> "Qwen3.8 27B";
                        case INKLING_2_MINI -> "Inkling-2-Mini";
                        case QWEN4_35B -> "Qwen4 35B-A3B";
                        default -> w.name();
                    }, "llama.cpp", defaults, parts(set).toArray(Part[]::new));
            out.add(m.licensed(set.license()));
        }
        return out;
    }

    /** The speech-to-text model about twice as fast as Whisper large-v3-turbo, its {@code fast} default true. */
    static final String FAST_TRANSCRIPTION = "qwen3-asr-0.6b";

    /**
     * The speech-to-text models: the catalogue's sets, in its order, Whisper large-v3-turbo first (the default), each by
     * its {@code transcription:} alias, so the studio's downloads find it. Their {@code words} default says whether the
     * model times each word, as its {@code word_times} trait does (Whisper does; Qwen3-ASR and LFM3-Audio give text alone, and
     * refuse a request for word times), and {@code fast} marks Qwen3-ASR 0.6B, about twice large-v3-turbo's
     * speed (0.51 s a clip against 1.09 s, at a word error rate of 2.9% against 3.5%, in the speech-to-text guide's
     * comparison). A model that gives text alone but whose prompt can name the language spoken (LFM3-Audio's) has a
     * {@code languages} default, {@code [{"code", "name"}]} in order of name, the ones it may be asked for
     * ({@link SpeechRecognition.Recogniser#languages}); Whisper takes any code and has none.
     */
    List<Model> transcriptionPresets() {
        List<Model> out = new ArrayList<>();
        for (ModelSet s : ModelCatalog.of(ModelSet.Kind.TRANSCRIPTION)) {
            String id = s.aliases().stream().filter(a -> a.startsWith("transcription:")).findFirst()
                    .orElseThrow(() -> new IllegalStateException(s.id() + " has no transcription: alias"));
            var defaults = Json.obj("words", ModelCatalog.declared(s).contains(Capability.WORD_TIMES),
                    "fast", s.id().equals(FAST_TRANSCRIPTION));
            var languages = SpeechRecognition.Recogniser.of(s).languages();
            if (!languages.isEmpty())
                defaults.put("languages", languages.entrySet().stream().map(e -> Json.obj("code", e.getKey(), "name", e.getValue())).toList());
            out.add(new Model(id, Kind.transcription, s.title(), s.engine(), parts(s), defaults, s.license()));
        }
        return out;
    }

    /**
     * "vision:qwen3-vl-4b", from QWEN3_VL_4B: the catalogue set's own vision: alias, found by its GGUF (so Qwen3.5's is
     * "vision:qwen3.5-4b", which the enum's name can't spell), else the name's.
     */
    static String visionId(LlamaModel.Weights w) {
        return org.fornax4j.hub.ModelCatalog.of(org.fornax4j.hub.ModelSet.Kind.VISION).stream()
                .filter(m -> m.part("gguf").map(p -> p.primary().repo().equals(w.repo) && p.primary().file().equals(w.modelFile)).orElse(false))
                .flatMap(m -> m.aliases().stream()).filter(a -> a.startsWith("vision:")).findFirst()
                .orElse("vision:" + w.name().toLowerCase().replace('_', '-'));
    }

    private static Model preset(String id, Kind kind, String name, String engine, Map<String, Object> defaults, Part... parts) {
        return new Model(id, kind, name, engine, List.of(parts), defaults, null);
    }

    /** A catalogue set's parts, each its primary source as found here. */
    private List<Part> parts(ModelSet set) {
        return set.parts().stream().map(p -> part(p.role(), p.primary().repo(), p.primary().file())).toList();
    }

    private Part part(String role, String repo, String file) {
        Path p = find(repo, file);
        if (p == null) p = inFolders(repo, file);
        return new Part(role, repo, file, p);
    }

    /** In a folder named for its repo, or at its path in the repo unless its name could be another model's. */
    private Path inFolders(String repo, String file) {
        String name = repo.substring(repo.lastIndexOf('/') + 1);
        List<String> places = new ArrayList<>();
        for (String base : List.of("", "models/")) {   // ComfyUI's own root keeps its files in models/
            places.add(base + repo + "/" + file);
            places.add(base + name + "/" + file);
        }
        if (!ModelFolders.nameless(file)) places.add(file);
        for (Path d : folders) {
            boolean itself = d.toAbsolutePath().normalize().endsWith(name);   // the repo's folder; d may be "."
            if (itself && Files.isRegularFile(d.resolve(file))) return d.resolve(file);
            for (String place : places) {
                Path p = d.resolve(place);
                if (Files.isRegularFile(p)) return p;
            }
        }
        return null;
    }

    /** The first of two places a file may be in, as HfCache.requireAny has it. */
    private Part anyPart(String role, String repo1, String file1, String repo2, String file2) {
        Path p = find(repo1, file1);
        if (p != null) return new Part(role, repo1, file1, p);
        Path q = find(repo2, file2);
        return q != null ? new Part(role, repo2, file2, q) : new Part(role, repo1, file1, null);
    }

    // HfCache.find, on this catalogue's root: the file the catalogue pins, as the hub's status has it
    private Path find(String repo, String file) { return HfCache.find(root, repo, file).orElse(null); }
}
