package org.liberationdata.fornax.hub;

import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.ModelSet.Kind;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * What a repo's file is, for a file named by reference ({@code org/name:file}) rather than by a catalogue alias: the
 * one rule {@code fornax pull}, {@link FornaxHub#resolve}, {@code fornax list}, the server's and the in-process
 * providers' {@code LocalModels} and Fornax4j Studio's lookup all go by (#707). In this order:
 * <ol>
 *   <li>a catalogue set that uses the file ({@link #set}): that set's kind;</li>
 *   <li>a GGUF's header ({@link #use(Map)}): a language model llama.cpp's chat path loads, an embedding model, a
 *       reranker or a stems.cpp model by what the header says; an image, video or speech model by its architecture;</li>
 *   <li>for a file that isn't a GGUF, the repo's own description of itself in the files pulled beside it
 *       ({@link #config}): diffusers' {@code model_index.json}, or {@code config.json}'s {@code architectures};</li>
 *   <li>else nothing: what can't be told is said to be unknown, never taken for chat.</li>
 * </ol>
 * Nothing it says is stored: each listing and each load asks again, so a file pulled before this rule reads as it says
 * now.
 */
public final class ModelKinds {
    private ModelKinds() {}

    /** The most of a repo's {@code config.json} or {@code model_index.json} read: a few KB, as the Hub's are. */
    static final long MAX_CONFIG_BYTES = 1 << 20;

    /**
     * The catalogue set that uses a repo's file, of any kind: one whose model it is (its first part) before one that
     * only uses it (a text encoder that image and video sets share), in the catalogue's order.
     */
    public static Optional<ModelSet> set(String repo, String file) {
        var all = ModelCatalog.all();
        return all.stream().filter(m -> m.parts().get(0).uses(repo, file)).findFirst()
                .or(() -> all.stream().filter(m -> m.parts().stream().anyMatch(p -> p.uses(repo, file))).findFirst());
    }

    /**
     * What a GGUF's header ({@link GgufHeader#read}) says it is for: stem separation for stems.cpp's
     * ({@link GgufHeader#stems}); reranking or embeddings by its pooling type ({@link GgufHeader#reranker},
     * {@link GgufHeader#embedding}), and embeddings for an encoder of theirs that pools nothing
     * ({@link GgufHeader#unpooled}), which {@code LocalModels.noUse} refuses; image or video generation for an image or
     * video model's architecture
     * ({@link GgufHeader#IMAGE_ARCHITECTURES}, {@link GgufHeader#VIDEO_ARCHITECTURES}), speech for a speech model's
     * or by its model card's tags ({@link GgufHeader#speech}); speech or transcription for a language model whose
     * header {@link #beside} marked for the projector beside it ({@link #PROJECTOR}); chat for a language model
     * llama.cpp's chat path loads
     * ({@link GgufHeader#languageModel}: a tokenizer, and none of those architectures). Empty for an encoder that other
     * models use ({@link GgufHeader#encoderOnly}), for a header that says none of these (no tokenizer: an architecture
     * not known here), and for no header at all.
     */
    public static Optional<Capability> use(Map<String, Object> header) {
        if (header.isEmpty()) return Optional.empty();
        if (GgufHeader.stems(header)) return Optional.of(Capability.STEMS);
        if (GgufHeader.reranker(header)) return Optional.of(Capability.RERANK);
        if (GgufHeader.embedding(header).orElse(false)) return Optional.of(Capability.EMBEDDING);
        // an embedding model's encoder that pools nothing: no chat model, whatever its tokenizer (#748)
        if (GgufHeader.unpooled(header).isPresent()) return Optional.of(Capability.EMBEDDING);
        String arch = GgufHeader.architecture(header).orElse("");
        if (GgufHeader.IMAGE_ARCHITECTURES.contains(arch)) return Optional.of(Capability.IMAGE);
        if (GgufHeader.VIDEO_ARCHITECTURES.contains(arch)) return Optional.of(Capability.VIDEO);
        if (GgufHeader.speech(header)) return Optional.of(Capability.SPEECH);
        if (header.get(PROJECTOR) instanceof Capability byProjector) return Optional.of(byProjector);
        if (GgufHeader.languageModel(header)) return Optional.of(Capability.CHAT);
        return Optional.empty();
    }

    /**
     * {@link #use(Map)} for a model by name, the one rule {@code LocalModels} and the kind of a pulled file share: what
     * the header says, but for a language model whose pooling type isn't there to say it is no embedding model, which
     * a name that says "embed" makes one, and a name that says "whisper" (not a {@code .gguf}) transcription; with no
     * header to read, a name that says "demucs" (stem separation), "rerank", "embed" or "whisper" says so, only the
     * model's own name for the first two, not a path's folders or a reference's org (llama.cpp reranks only by a
     * header's rank pooling and stems.cpp separates only what its header says, so a header here without either is
     * neither). Empty when nothing says; a caller that must name a use takes chat then.
     */
    public static Optional<Capability> use(String name, Map<String, Object> header) {
        var byHeader = use(header);
        if (byHeader.isPresent() && byHeader.get() != Capability.CHAT) return byHeader;
        // a language model whose pooling type says it isn't an embedding model (none, or rank) is for chat
        if (byHeader.isPresent() && GgufHeader.embedding(header).isPresent()) return byHeader;
        if (header.isEmpty()) {
            String own = ownName(name);
            if (own.contains("demucs")) return Optional.of(Capability.STEMS);
            if (own.contains("rerank")) return Optional.of(Capability.RERANK);
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.contains("embed")) return Optional.of(Capability.EMBEDDING);
        if (lower.contains("whisper") && !lower.endsWith(".gguf")) return Optional.of(Capability.TRANSCRIPTION);
        return byHeader;
    }

    /**
     * The part of a name that names the model, lower-cased: a path's file name, not its folders (a chat GGUF kept in
     * {@code ~/rerank-tests/}); a reference's repository name and tag, not its org (a chat model published by an org
     * named for reranking); else the name.
     */
    private static String ownName(String name) {
        if (ModelReferences.isPath(name)) return String.valueOf(Path.of(name).getFileName()).toLowerCase(Locale.ROOT);
        return ModelRef.tryParse(name).map(r -> r.repo().substring(r.repo().indexOf('/') + 1) + ":" + java.util.Objects.toString(r.tag(), ""))
                .orElse(name).toLowerCase(Locale.ROOT);
    }

    /**
     * What a repo's own description of itself says its model is for, from the snapshot it was pulled to: diffusers'
     * {@code model_index.json}, by its pipeline's class ({@code LTXPipeline}, {@code WanPipeline} and any
     * {@code ...VideoPipeline} make video; any other pipeline, but an audio one's, images); else {@code config.json}'s
     * first {@code architectures} entry (a Whisper model's transcribes; a {@code ...ForCausalLM} is a language model;
     * a {@code ...ForSequenceClassification} a cross-encoder, which reranks). Empty when neither file is there or says.
     * Only what was pulled is read: nothing is fetched.
     */
    static Optional<Capability> config(Path snapshot) {
        if (snapshot == null) return Optional.empty();
        if (read(snapshot.resolve("model_index.json")) instanceof Map<?, ?> index
                && index.get("_class_name") instanceof String pipeline) {
            if (pipeline.contains("Audio") || pipeline.contains("Music")) return Optional.empty();
            boolean video = pipeline.contains("Video") || pipeline.startsWith("LTX") || pipeline.startsWith("Wan")
                    || pipeline.startsWith("Mochi") || pipeline.startsWith("Allegro");
            return Optional.of(video ? Capability.VIDEO : Capability.IMAGE);
        }
        if (read(snapshot.resolve("config.json")) instanceof Map<?, ?> config
                && config.get("architectures") instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof String arch) {
            if (arch.startsWith("Whisper")) return Optional.of(Capability.TRANSCRIPTION);
            if (arch.endsWith("ForCausalLM")) return Optional.of(Capability.CHAT);
            if (arch.endsWith("ForSequenceClassification")) return Optional.of(Capability.RERANK);
        }
        return Optional.empty();
    }

    /** A small JSON file's document, or null when it isn't there, is too large or isn't JSON. */
    private static Object read(Path file) {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_CONFIG_BYTES) return null;
            return Json.parse(Files.readString(file));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * The kind of a repo's file, by the rule above: its catalogue set's; else the kind of what its header says it is
     * for, when it is a GGUF on disk ({@code onDisk}, null when it isn't there yet); else what the repo's description
     * in the same snapshot says. Empty when none of these tells, and for a use no kind names (a stems.cpp model:
     * {@link #kind(Capability)}).
     */
    public static Optional<Kind> kind(String repo, String file, Path onDisk) {
        var set = set(repo, file);
        if (set.isPresent()) return Optional.of(set.get().kind());
        return use(repo, file, onDisk).flatMap(ModelKinds::kind);
    }

    /**
     * What a repo's file is for, by the rule above, but for a catalogue set's file, which is the set's to say: its
     * header's use for a GGUF on disk, with what a speech projector beside it says ({@link #beside}), else its
     * snapshot's description; empty when neither tells.
     */
    public static Optional<Capability> use(String repo, String file, Path onDisk) {
        if (onDisk == null) return Optional.empty();
        if (GgufFiles.isGguf(file)) {
            var byHeader = use(repo + ":" + file, beside(GgufHeader.read(onDisk), onDisk));
            if (byHeader.isPresent()) return byHeader;
        }
        return config(snapshot(onDisk, file));
    }

    /**
     * The key {@link #beside} adds to a language model's header for the use a speech projector beside its GGUF gives
     * it: {@link Capability#SPEECH} or {@link Capability#TRANSCRIPTION}. No GGUF key starts {@code fornax.}.
     */
    public static final String PROJECTOR = "fornax.speech_projector";

    /**
     * A GGUF's header ({@link GgufHeader#read}), with what a projector beside the file says when it makes speech or
     * only transcribes it ({@link #speechProjector}): a TTS or speech-recognition model on a chat model's architecture
     * whose card doesn't say so ({@link GgufHeader#speech}) is told by its projector, as llama.cpp tells it (#711).
     * {@link #use(Map)} then says speech or transcription, and every caller that goes by the header ({@code fornax
     * list}, {@code LocalModels}, Fornax4j Studio's chat models) says the same of it (#736). The header as it is for
     * any other: no header, one that isn't a language model's, or none of these projectors beside it.
     *
     * <p>Beside is the GGUF's own folder, and in a Hugging Face snapshot each folder above it up to the snapshot's
     * root, as a repo with a folder for each quantization keeps one projector at its root, and the same folders in the
     * repo's other snapshots, as a projector pulled after the repo's main moved is in another. In a folder of one's own,
     * not a snapshot, a projector belongs to the GGUF only when it is the folder's one model ({@link GgufFiles#models}):
     * with several, which it is for can't be told.
     */
    public static Map<String, Object> beside(Map<String, Object> header, Path gguf) {
        return beside(header, gguf, GgufHeader::read);
    }

    /** {@link #beside(Map, Path)}, each projector's header read by {@code read}, as a caller that keeps headers has it. */
    public static Map<String, Object> beside(Map<String, Object> header, Path gguf, Function<Path, Map<String, Object>> read) {
        if (gguf == null || !GgufHeader.languageModel(header) || GgufHeader.speech(header)) return header;
        var projector = speechProjector(gguf, read);
        if (projector.isEmpty()) return header;
        var out = new LinkedHashMap<>(header);
        out.put(PROJECTOR, projector.get());
        return Collections.unmodifiableMap(out);
    }

    /**
     * What a projector beside a GGUF ({@link #beside}; {@link GgufFiles#isAuxiliary}) makes of it when it is no chat
     * model's ({@link GgufHeader#onlySpeech}): speech, for one that makes audio; transcription, for one that only hears
     * it. Empty for none, and for a folder that can't be read. Only what was pulled is read: nothing is fetched.
     */
    static Optional<Capability> speechProjector(Path gguf, Function<Path, Map<String, Object>> read) {
        Path file = gguf.toAbsolutePath(), dir = file.getParent();
        Path root = snapshotRoot(file);
        if (root == null) return dir == null ? Optional.empty() : speechProjector(dir, false, read);
        List<Path> snapshots = snapshots(root);
        for (; dir != null; dir = dir.getParent()) {
            Path folder = root.relativize(dir);
            for (Path snapshot : snapshots) {   // its own first: a projector pulled at another revision is the repo's too
                var found = speechProjector(snapshot.resolve(folder), true, read);
                if (found.isPresent()) return found;
            }
            if (dir.equals(root)) break;
        }
        return Optional.empty();
    }

    /** A snapshot's root, then the repo's other snapshots, as they are on disk. */
    private static List<Path> snapshots(Path root) {
        var out = new java.util.ArrayList<Path>(List.of(root));
        try (var all = Files.list(root.getParent())) {
            all.filter(p -> !p.equals(root) && Files.isDirectory(p)).sorted().forEach(out::add);
        } catch (IOException | RuntimeException e) {
            // its own snapshot alone
        }
        return out;
    }

    /** {@link #speechProjector(Path, Function)} in one folder; {@code snapshot} when it is in a Hugging Face snapshot. */
    private static Optional<Capability> speechProjector(Path dir, boolean snapshot, Function<Path, Map<String, Object>> read) {
        if (!Files.isDirectory(dir)) return Optional.empty();
        List<Path> files;
        try (var list = Files.list(dir)) {
            files = list.filter(f -> GgufFiles.isGguf(String.valueOf(f.getFileName()))).toList();
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
        if (!snapshot && GgufFiles.models(files.stream().map(f -> String.valueOf(f.getFileName())).toList()).size() > 1)
            return Optional.empty();   // a folder of one's own with several models: whose projector it is can't be told
        try {
            return files.stream().filter(f -> GgufFiles.isAuxiliary(String.valueOf(f.getFileName()))).map(read)
                    .filter(GgufHeader::onlySpeech).findFirst()
                    .map(h -> Boolean.TRUE.equals(h.get("clip.has_gen_audio_encoder")) ? Capability.SPEECH : Capability.TRANSCRIPTION);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * The root of the Hugging Face snapshot a file is in ({@code .../models--org--name/snapshots/<revision>}), by its
     * path as given, not its link's target (a blob); null for a file in no snapshot. A folder of one's own that happens
     * to be named {@code snapshots} isn't one, or the folders beside it would be taken for the repo's other revisions.
     */
    static Path snapshotRoot(Path file) {
        for (Path p = file.getParent(); p != null && p.getParent() != null && p.getParent().getParent() != null; p = p.getParent())
            if (String.valueOf(p.getParent().getFileName()).equals("snapshots")
                    && String.valueOf(p.getParent().getParent().getFileName()).startsWith("models--")) return p;
        return null;
    }

    /** The snapshot a repo's file is in: its path on disk less the folders of its path in the repo. */
    static Path snapshot(Path onDisk, String file) {
        Path root = onDisk.toAbsolutePath().getParent();
        for (int i = Path.of(file).getNameCount(); i > 1 && root != null; i--) root = root.getParent();
        return root;
    }

    /** The catalogue's kind for a use: none for stem separation, which no catalogue kind names. */
    public static Optional<Kind> kind(Capability use) {
        return Optional.ofNullable(switch (use) {
            case CHAT -> Kind.CHAT;
            case EMBEDDING -> Kind.EMBEDDING;
            case RERANK -> Kind.RERANK;
            case IMAGE, IMAGE_EDIT -> Kind.IMAGE;
            case VIDEO -> Kind.VIDEO;
            case SPEECH -> Kind.SPEECH;
            case TRANSCRIPTION -> Kind.TRANSCRIPTION;
            case SONG -> Kind.SONG;
            case DETECTION -> Kind.DETECTION;
            default -> null;
        });
    }
}
