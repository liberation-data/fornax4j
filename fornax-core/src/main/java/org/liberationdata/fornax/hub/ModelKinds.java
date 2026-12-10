package org.liberationdata.fornax.hub;

import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.ModelSet.Kind;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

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
     * {@link GgufHeader#embedding}); image or video generation for an image or video model's architecture
     * ({@link GgufHeader#IMAGE_ARCHITECTURES}, {@link GgufHeader#VIDEO_ARCHITECTURES}), speech for a speech model's
     * or by its model card's tags ({@link GgufHeader#speech}); chat for a language model llama.cpp's chat path loads
     * ({@link GgufHeader#languageModel}: a tokenizer, and none of those architectures). Empty for an encoder that other
     * models use ({@link GgufHeader#encoderOnly}), for a header that says none of these (no tokenizer: an architecture
     * not known here), and for no header at all.
     */
    public static Optional<Capability> use(Map<String, Object> header) {
        if (header.isEmpty()) return Optional.empty();
        if (GgufHeader.stems(header)) return Optional.of(Capability.STEMS);
        if (GgufHeader.reranker(header)) return Optional.of(Capability.RERANK);
        if (GgufHeader.embedding(header).orElse(false)) return Optional.of(Capability.EMBEDDING);
        String arch = GgufHeader.architecture(header).orElse("");
        if (GgufHeader.IMAGE_ARCHITECTURES.contains(arch)) return Optional.of(Capability.IMAGE);
        if (GgufHeader.VIDEO_ARCHITECTURES.contains(arch)) return Optional.of(Capability.VIDEO);
        if (GgufHeader.speech(header)) return Optional.of(Capability.SPEECH);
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
     * in the same snapshot says. Empty when none of these tells, and for a use no kind names (a reranker, a stems.cpp
     * model: {@link #kind(Capability)}).
     */
    public static Optional<Kind> kind(String repo, String file, Path onDisk) {
        var set = set(repo, file);
        if (set.isPresent()) return Optional.of(set.get().kind());
        return use(repo, file, onDisk).flatMap(ModelKinds::kind);
    }

    /**
     * What a repo's file is for, by the rule above, but for a catalogue set's file, which is the set's to say: its
     * header's use for a GGUF on disk, else its snapshot's description; empty when neither tells. A GGUF whose header
     * says chat is speech, or transcription, when a projector beside it makes speech or only transcribes it
     * ({@link #speechProjector}), as llama.cpp tells a TTS model on a chat model's architecture whose card doesn't say
     * (#711).
     */
    public static Optional<Capability> use(String repo, String file, Path onDisk) {
        if (onDisk == null) return Optional.empty();
        if (GgufFiles.isGguf(file)) {
            var byHeader = use(repo + ":" + file, GgufHeader.read(onDisk));
            if (byHeader.equals(Optional.of(Capability.CHAT))) {
                var byProjector = speechProjector(onDisk.toAbsolutePath().getParent());
                if (byProjector.isPresent()) return byProjector;
            }
            if (byHeader.isPresent()) return byHeader;
        }
        return config(snapshot(onDisk, file));
    }

    /**
     * What a projector in a folder ({@link GgufFiles#isAuxiliary}) makes of the GGUF beside it when it is no chat
     * model's ({@link GgufHeader#onlySpeech}): speech, for one that makes audio; transcription, for one that only hears
     * it. Empty for none, and for a folder that can't be read. Only what was pulled is read: nothing is fetched.
     */
    static Optional<Capability> speechProjector(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return Optional.empty();
        try (var files = Files.list(dir)) {
            return files.filter(f -> GgufFiles.isAuxiliary(String.valueOf(f.getFileName()))).map(GgufHeader::read)
                    .filter(GgufHeader::onlySpeech).findFirst()
                    .map(h -> Boolean.TRUE.equals(h.get("clip.has_gen_audio_encoder")) ? Capability.SPEECH : Capability.TRANSCRIPTION);
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** The snapshot a repo's file is in: its path on disk less the folders of its path in the repo. */
    static Path snapshot(Path onDisk, String file) {
        Path root = onDisk.toAbsolutePath().getParent();
        for (int i = Path.of(file).getNameCount(); i > 1 && root != null; i--) root = root.getParent();
        return root;
    }

    /** The catalogue's kind for a use: none for reranking or stem separation, which no catalogue kind names. */
    public static Optional<Kind> kind(Capability use) {
        return Optional.ofNullable(switch (use) {
            case CHAT -> Kind.CHAT;
            case EMBEDDING -> Kind.EMBEDDING;
            case IMAGE, IMAGE_EDIT -> Kind.IMAGE;
            case VIDEO -> Kind.VIDEO;
            case SPEECH -> Kind.SPEECH;
            case TRANSCRIPTION -> Kind.TRANSCRIPTION;
            case SONG -> Kind.SONG;
            default -> null;
        });
    }
}
