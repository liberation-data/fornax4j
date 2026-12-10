package org.liberationdata.fornax.hub;

import org.liberationdata.fornax.api.Capability;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * A model as Fornax loads it: a named set of files, each in a role. An image model is not one file but a diffusion model,
 * a VAE and a text encoder, often from different Hugging Face repos; LTX-2.5 is five. Naming the set, rather than each
 * file, lets {@link FornaxHub} pull, report and evict the model as one thing, and lets the CLI, Fornax Studio and other
 * apps share one list of them ({@link ModelCatalog}).
 *
 * @param id      the name to ask for it by, such as {@code "flux2-klein"}
 * @param kind    what it makes, which says which engine and window it belongs to; null only for files pulled by
 *                reference whose kind can't be told ({@link ModelKinds#kind}), or a reranker's or stems model's, which
 *                no kind names: such a set records no kind rather than a wrong one (#707)
 * @param title   a name for people, such as {@code "FLUX.2 [klein] base 4B"}
 * @param engine  the native engine that runs it, such as {@code "stable-diffusion.cpp"}
 * @param parts   its files, in the order the engine is given them
 * @param license the weights' license, where it limits what may be done with them or what they make, or for the ONNX
 *                vision models ({@link ModelCatalog#ONNX_COMMUNITY_LICENSE}); null otherwise
 * @param gated   whether a repo it comes from asks you to accept its terms first, so pulling it needs a token
 * @param aliases other names it is known by (Fornax Studio's ids, such as {@code "image:flux2-klein"})
 * @param capabilities what the catalogue says the model can do, known before it is downloaded, so a listing can show it
 *                and a request it can't serve is refused before a download; empty where the catalogue doesn't say
 *                (a model pulled by its repo). In {@link Capability}'s order.
 */
public record ModelSet(String id, Kind kind, String title, String engine, List<Part> parts, String license,
                       boolean gated, List<String> aliases, Set<Capability> capabilities) {

    /**
     * What a model makes. {@link #noun()} names a kind in words, the same way wherever Fornax names one (the CLI, the
     * server, the hub's messages, an app naming the models it loaded).
     */
    public enum Kind {
        /** A chat model: a language model that reads text and answers in text. */
        CHAT,
        /** A vision-language model: a language model that also reads images, and answers about them in text. */
        VISION,
        /**
         * A text embedding model: it turns text into a vector, for search and retrieval (RAG), served at
         * {@code /v1/embeddings}. Not a chat model: llama.cpp loads it to pool its output, not to answer.
         */
        EMBEDDING,
        /**
         * A reranker: it scores how well each document answers a query, served at {@code /v1/rerank}. Not a chat model:
         * llama.cpp loads it to pool its output through a classifier head, not to answer.
         */
        RERANK,
        /** A speech model: it speaks text aloud. */
        SPEECH,
        /** A speech-to-text model: it writes down what is said in a recording. */
        TRANSCRIPTION,
        /** An image model: it draws an image from a prompt, or edits one. */
        IMAGE,
        /** A song model: it makes a song, music and vocals, from a style and lyrics. */
        SONG,
        /** A video model: it makes a clip from a prompt, or from a first frame. */
        VIDEO,
        /** An object detector: it finds the things a text names in an image, each as a box with a score. Not a language model. */
        DETECTION,
        /** A segmentation model: it outlines the thing a box (or point) marks in an image, as a mask. Not a language model. */
        SEGMENTATION,
        /**
         * A voice activity detector: it finds where a recording has speech, so a transcription model hears only that.
         * A companion to a speech-to-text model, not a model asked for on its own.
         */
        VAD;

        /** This kind in words: "chat model", "vision-language model", "object detector", "segmentation model". */
        public String noun() {
            return switch (this) {
                case CHAT -> "chat model";
                case VISION -> "vision-language model";
                case EMBEDDING -> "embedding model";
                case RERANK -> "reranker";
                case SPEECH -> "speech model";
                case TRANSCRIPTION -> "speech-to-text model";
                case IMAGE -> "image model";
                case SONG -> "song model";
                case VIDEO -> "video model";
                case DETECTION -> "object detector";
                case SEGMENTATION -> "segmentation model";
                case VAD -> "voice activity detector";
            };
        }

        /** {@link #noun()} with its article: "a chat model", "an image model", "an object detector". */
        public String aNoun() {
            String n = noun();
            return ("aeiou".indexOf(n.charAt(0)) >= 0 ? "an " : "a ") + n;
        }
    }

    /**
     * Where a file comes from: a path in a Hugging Face repo at a revision (a branch, tag or commit; usually
     * {@code "main"}). A 40-character commit pins the file; a branch follows the repo. With the file's sha256 as well,
     * a download is checked against it rather than against the hash the Hub gives at the time, and the blob of that
     * hash, already in the cache from another commit of the repo, is the file too ({@link ModelCatalog}'s are all so).
     *
     * @param sha256 the file's sha256 at {@code revision}, which must then be a commit, in lower-case hex; null to take
     *               the Hub's. Only for an LFS file (weights): the Hub names a small file in git by its git sha1, so a pull
     *               of one with a sha256 is refused
     */
    public record Source(String repo, String file, String revision, String sha256) {
        public Source {
            Objects.requireNonNull(repo, "repo");
            Objects.requireNonNull(file, "file");
            if (revision == null || revision.isBlank()) revision = "main";
            if (!repo.matches("(?!\\.{1,2}/)[\\w.-]+/(?!\\.{1,2}$)[\\w.-]+"))   // it names folders, so no . or ..
                throw new IllegalArgumentException("not an org/name repo: " + repo);
            if (file.startsWith("/") || file.contains("..")) throw new IllegalArgumentException("not a path in a repo: " + file);
            if (revision.startsWith("/") || revision.contains("..") || revision.contains("\\"))   // it names refs/<revision>
                throw new IllegalArgumentException("not a revision: " + revision);
            if (sha256 != null && !CacheLayout.isSha256(sha256)) throw new IllegalArgumentException("not a sha256: " + sha256);
            if (sha256 != null && !CacheLayout.isCommit(revision))   // a branch's file changes: no one hash is it
                throw new IllegalArgumentException("a sha256 needs a commit, not " + revision + ": " + repo + " " + file);
        }

        public Source(String repo, String file, String revision) { this(repo, file, revision, null); }

        public Source(String repo, String file) { this(repo, file, "main"); }

        /** Whether this is one file for good: at a commit, with the sha256 it has there. */
        public boolean pinned() { return CacheLayout.isCommit(revision) && sha256 != null; }

        /**
         * This file in the Hugging Face cache at {@code cacheRoot}, as {@link FornaxHub#status} finds it there: at a
         * commit, that snapshot's, or another's that links to the blob of its sha256; at a branch, the snapshot the
         * branch's ref names, then {@code main}'s, then any. Empty when it isn't there. Model folders aren't searched.
         */
        public Optional<Path> in(Path cacheRoot) { return new CacheLayout(cacheRoot).find(this); }

        /** The last segment of {@link #file}: {@code "flux2-vae.safetensors"} of {@code "split_files/vae/flux2-vae.safetensors"}. */
        public String fileName() { return file.substring(file.lastIndexOf('/') + 1); }
    }

    /**
     * One file a model needs, by role. The first source is the one {@link FornaxHub#pull} downloads; the others are the
     * same file published in other repos, accepted when one of them is already on disk (Qwen-Image's text encoder is
     * also in the HunyuanVideo repo, and a machine with either need not download it again).
     *
     * @param role what the engine uses the file for: {@code diffusion_model}, {@code vae}, {@code llm}, {@code mmproj}...
     */
    public record Part(String role, List<Source> sources) {
        public Part {
            Objects.requireNonNull(role, "role");
            sources = List.copyOf(sources);
            if (sources.isEmpty()) throw new IllegalArgumentException(role + ": a part needs a source");
        }

        public static Part of(String role, String repo, String file) { return new Part(role, List.of(new Source(repo, file))); }

        public static Part anyOf(String role, Source... sources) { return new Part(role, List.of(sources)); }

        /** The source that is downloaded when none is on disk. */
        public Source primary() { return sources.get(0); }

        /** Whether this part is the file {@code repo}/{@code file} under any of its sources. */
        public boolean uses(String repo, String file) {
            return sources.stream().anyMatch(s -> s.repo().equals(repo) && s.file().equals(file));
        }
    }

    public ModelSet {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(engine, "engine");
        parts = List.copyOf(parts);
        aliases = List.copyOf(aliases);
        capabilities = Collections.unmodifiableSet(capabilities.isEmpty() ? EnumSet.noneOf(Capability.class)
                : EnumSet.copyOf(capabilities));
        if (parts.isEmpty()) throw new IllegalArgumentException(id + " has no parts");
        if (parts.stream().map(Part::role).distinct().count() != parts.size())
            throw new IllegalArgumentException(id + " has two parts in the same role");
    }

    /** A set the catalogue declares no {@link #capabilities} for, as before they were declared. */
    public ModelSet(String id, Kind kind, String title, String engine, List<Part> parts, String license, boolean gated,
                    List<String> aliases) {
        this(id, kind, title, engine, parts, license, gated, aliases, Set.of());
    }

    /**
     * A set with no license note, not gated, no aliases and no capabilities; see {@link #withLicense},
     * {@link #withGated}, {@link #withAliases} and {@link #withCapabilities}.
     */
    public static ModelSet of(String id, Kind kind, String title, String engine, Part... parts) {
        return new ModelSet(id, kind, title, engine, List.of(parts), null, false, List.of(), Set.of());
    }

    /**
     * The published module (as {@code org.fornax4j:<module>}) whose engine runs this set in-process: what an app adds to
     * run it, which may differ for one use (songs: ACE-Step's or YuE2's; transcription: Whisper's or llama.cpp's
     * Qwen3-ASR). llama.cpp is bound twice: fornax-tts has its own for speech. Null for an engine no published module
     * binds (#580).
     */
    public String module() {
        return switch (engine) {
            case "llama.cpp" -> kind == Kind.SPEECH ? "fornax-tts" : "fornax-llama";
            case "stable-diffusion.cpp" -> "fornax-sd";
            case "acestep.cpp" -> "fornax-acestep";
            case "yue2.cpp" -> "fornax-yue2";
            case "whisper.cpp" -> "fornax-whisper";
            case "onnxruntime" -> "fornax-onnx";
            default -> null;
        };
    }

    public ModelSet withLicense(String license) { return new ModelSet(id, kind, title, engine, parts, license, gated, aliases, capabilities); }

    public ModelSet withGated(boolean gated) { return new ModelSet(id, kind, title, engine, parts, license, gated, aliases, capabilities); }

    public ModelSet withAliases(String... aliases) { return new ModelSet(id, kind, title, engine, parts, license, gated, List.of(aliases), capabilities); }

    /** This set with these capabilities in place of its own; a capability named twice is listed once. */
    public ModelSet withCapabilities(Capability... capabilities) {
        Set<Capability> declared = EnumSet.noneOf(Capability.class);
        Collections.addAll(declared, capabilities);
        return new ModelSet(id, kind, title, engine, parts, license, gated, aliases, declared);
    }

    /** The part in {@code role}. */
    public Optional<Part> part(String role) { return parts.stream().filter(p -> p.role().equals(role)).findFirst(); }

    /**
     * The same model without one of its parts, as a set of its own: LTX-2.5 without its audio VAE makes silent video
     * and needs less memory. The id and title get the suffixes; aliases are dropped, since they name the whole set, and
     * the capabilities kept, as dropping a part such as an audio VAE leaves what the model does: a caller dropping one a
     * trait needs (a vision set's mmproj) gives it its own with {@link #withCapabilities}. Such a set isn't the
     * catalogue's, so {@link ModelCatalog#declared} gives it none either way.
     */
    public ModelSet without(String role, String idSuffix, String titleSuffix) {
        if (part(role).isEmpty()) throw new IllegalArgumentException(id + " has no " + role);
        List<Part> rest = new ArrayList<>(parts);
        rest.removeIf(p -> p.role().equals(role));
        return new ModelSet(id + idSuffix, kind, title + titleSuffix, engine, rest, license, gated, List.of(), capabilities);
    }

    /** Whether {@code name} is this set's id or one of its aliases, ignoring case. */
    public boolean isNamed(String name) {
        return id.equalsIgnoreCase(name) || aliases.stream().anyMatch(a -> a.equalsIgnoreCase(name));
    }
}
