package org.fornax4j.hub;

import org.fornax4j.api.Capability;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
 * @param optional groups of files the set can do without, pulled only when asked for by name ({@link #including}): a
 *                companion model the set's own engine never loads, such as FLUX 3 Image Klein's prompt upsampler. They
 *                are not among {@link #parts}, so whatever loads, requires, sizes or offers the set as it is (the
 *                server, Fornax Studio, a pull without them) leaves them out without having to know of them; what
 *                should see them asks for them ({@link #allParts}, {@link #including}, {@link #group}).
 * @param fineTune what a community fine-tune of a catalogue set was assembled from ({@link FineTunes}): its base set,
 *                its repo and commit, its variant and the roles kept from the base; null for any other set. A fine-tune
 *                behaves as its base wherever the catalogue keys behaviour on a set ({@link ModelCatalog#base}).
 * @param chatDefaults what a chat with the model is asked with where the request sets none ({@link ChatDefaults}): a
 *                catalogue model's own sampling, such as MedGemma's frequency penalty; {@link ChatDefaults#NONE} (never
 *                null) for one that has none, as most have. Read through {@link ModelCatalog#chatDefaults}, which gives
 *                a fine-tune its base's.
 */
public record ModelSet(String id, Kind kind, String title, String engine, List<Part> parts, String license,
                       boolean gated, List<String> aliases, Set<Capability> capabilities, List<OptionalGroup> optional,
                       FineTune fineTune, ChatDefaults chatDefaults) {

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
        /** A video model: it makes a clip from a prompt, or from a first or end frame. */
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

        /**
         * The most a CPU-light model's files may take ({@link #cpuLight(long)}): 1 GB. The catalogue's embedding models
         * and its reranker are 25 MB (all-MiniLM-L6-v2) to 639 MB (Qwen3 Reranker 0.6B), so each fits with room for a
         * larger quant of one of them; anything past it is slow enough on a CPU to want the GPU.
         */
        public static final long CPU_LIGHT_MAX_BYTES = 1_000_000_000L;

        /**
         * Whether a model of this kind whose files take {@code bytes} is CPU-light (#1436): small and fast enough on a
         * CPU that, on a machine with no GPU, it loads there, saying so, where every other model is refused. Embedding
         * models and rerankers, of at most {@link #CPU_LIGHT_MAX_BYTES}; false for a size not known (negative).
         */
        public boolean cpuLight(long bytes) {
            // tiny speech models may join them (#1435), each kind with its own cap if it needs one
            return (this == EMBEDDING || this == RERANK) && bytes >= 0 && bytes <= CPU_LIGHT_MAX_BYTES;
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
            if (!isRepoPath(file)) throw new IllegalArgumentException("not a path in a repo: " + file);
            if (revision.startsWith("/") || revision.contains("..") || revision.contains("\\"))   // it names refs/<revision>
                throw new IllegalArgumentException("not a revision: " + revision);
            if (sha256 != null && !CacheLayout.isSha256(sha256)) throw new IllegalArgumentException("not a sha256: " + sha256);
            if (sha256 != null && !CacheLayout.isCommit(revision))   // a branch's file changes: no one hash is it
                throw new IllegalArgumentException("a sha256 needs a commit, not " + revision + ": " + repo + " " + file);
        }

        public Source(String repo, String file, String revision) { this(repo, file, revision, null); }

        /**
         * Whether {@code path} can name a file in a repo, as a source's {@link #file} must: relative, and without
         * {@code ..}, as it names a file under a snapshot's folder. A Hub's list is checked by it before any request for
         * a path in it ({@link FineTuneResolver}). Relative on Windows too, where a repo's {@code C:/x} or {@code \x},
         * legal names in git, would resolve outside the snapshot: no backslash, and no drive.
         */
        static boolean isRepoPath(String path) {
            return !path.startsWith("/") && !path.contains("..") && !path.contains("\\") && !path.matches("(?s)[A-Za-z]:.*");
        }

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

    /**
     * Files a set can do without, pulled together when asked for by {@link #name}: a companion model that runs beside
     * the set's own, on its own engine, such as FLUX 3 Image Klein's prompt upsampler (a vision-language model in
     * llama.cpp that rewrites the prompt before stable-diffusion.cpp draws). A group is all or nothing, as a set is.
     *
     * @param name    the name it is asked for by, such as {@code "pup"} ({@code fornax pull flux3-klein --with pup})
     * @param title   a name for people
     * @param kind    what its model is, which may differ from the set's
     * @param engine  the native engine that runs it
     * @param license its files' license where it differs from the set's or should be said; null otherwise
     * @param parts   its files; their roles are the set's too, so no group's role is another's or a part's
     */
    public record OptionalGroup(String name, String title, Kind kind, String engine, String license, List<Part> parts) {
        public OptionalGroup {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(engine, "engine");
            parts = List.copyOf(parts);
            if (!name.matches("[a-z0-9][a-z0-9-]*")) throw new IllegalArgumentException("not a group name: " + name);
            if (parts.isEmpty()) throw new IllegalArgumentException(name + ": an optional group needs a part");
        }
    }

    /**
     * What a fine-tune set ({@link FineTunes}) was assembled from, as its manifest records it.
     *
     * @param base    the catalogue set's id it is a fine-tune of, such as {@code "ltx-2.5-distilled"}
     * @param repo    the Hugging Face repo its own parts come from
     * @param revision the revision its reference names ({@code @v2}), null for the default branch
     * @param commit  the commit that revision named when the set was assembled: every part of the repo is at it
     * @param variant the precision its reference picks ({@code q8_0}, {@code fp8}), in lower case; null for none
     * @param kept    the roles whose part is the base's though the repo has one ({@code --keep})
     */
    public record FineTune(String base, String repo, String revision, String commit, String variant, List<String> kept) {
        public FineTune {
            Objects.requireNonNull(base, "base");
            Objects.requireNonNull(repo, "repo");
            Objects.requireNonNull(commit, "commit");
            if (!CacheLayout.isCommit(commit)) throw new IllegalArgumentException("not a commit: " + commit);
            kept = List.copyOf(kept);
        }

        /** The reference that names the set: {@code <base>+<owner>/<repo>[@revision][:variant]}. */
        public FineTuneRef reference() { return new FineTuneRef(base, repo, revision, variant); }

        /**
         * What {@code fornax pull} takes to pull this set again as it was kept: its reference, and {@code --keep} with
         * its kept roles, as a pull without them takes the repo's part for each and replaces the set.
         */
        public String pullArgs() { return reference() + (kept.isEmpty() ? "" : " --keep " + String.join(",", kept)); }
    }

    /**
     * The sampling a chat with a catalogue model is asked with where its request sets none: the model's own default,
     * where greedy or plain sampling is known to go wrong with it. MedGemma 1.5 4B's is a frequency penalty of 0.3, as
     * greedy it can list "Cannot assess for ..." lines until the token cap (#832). Applied by the runtime that runs the
     * model: a chat in-process and a server's {@code /v1/chat/completions} through {@link #applyTo}, while
     * {@code fornax chat} and {@code fornax see}, which call the engine itself, put
     * {@link #frequencyPenalty(Double, boolean)} in its options. A model's default applies only when the request sets
     * none, and only to free text; an explicit value always wins, and an explicit 0 means off.
     *
     * @param frequencyPenalty OpenAI's {@code frequency_penalty}, from -2 to 2, for a request that sets none and
     *                         constrains its output by nothing ({@link #constrained}); null for none
     */
    public record ChatDefaults(Double frequencyPenalty) {
        /** No defaults: every request as it is sent. */
        public static final ChatDefaults NONE = new ChatDefaults(null);

        public ChatDefaults {
            if (frequencyPenalty != null && !(Math.abs(frequencyPenalty) <= org.fornax4j.api.internal.Requests.MAX_PENALTY))
                throw new IllegalArgumentException("frequencyPenalty is from -2 to 2, not " + frequencyPenalty);
        }

        /** Whether there are none: {@link #applyTo} gives every request as it is. */
        public boolean isEmpty() { return frequencyPenalty == null; }

        /**
         * The frequency penalty a request is run with: its own ({@code asked}) where it sets one, 0 included; else this
         * default, for free text; else none (null). A constrained request ({@code constrained}: a JSON schema, a
         * grammar, a JSON response format, tools it may call) never takes the default, as a count-based penalty on
         * JSON would shift the keys and digits the constraint makes it repeat.
         */
        public Double frequencyPenalty(Double asked, boolean constrained) {
            return asked != null || constrained ? asked : frequencyPenalty;
        }

        /**
         * {@code request} (an engine's {@code chatJson} request, or an OpenAI chat completions body: the keys read are
         * the same) with these defaults where it sets none ({@link #frequencyPenalty(Double, boolean)}): a new map when
         * one is added, else {@code request} itself.
         */
        public Map<String, Object> applyTo(Map<String, Object> request) {
            if (isEmpty() || request.get("frequency_penalty") != null) return request;
            Double penalty = frequencyPenalty(null, constrained(request));
            if (penalty == null) return request;
            Map<String, Object> out = new LinkedHashMap<>(request);
            out.put("frequency_penalty", penalty);
            return out;
        }

        /**
         * Whether a request constrains its output, so that a model's default sampling is not for it: by a JSON schema
         * ({@code json_schema}: fornax-api's {@code responseSchema}, and a server's {@code response_format} of
         * {@code json_schema} or {@code json_object}, as the engine is sent them), a {@code grammar}, a
         * {@code response_format} other than {@code text} (an OpenAI body not yet turned into the engine's), or tools
         * it may call ({@code tools} with a {@code tool_choice} other than {@code none}), whose calls are JSON a grammar
         * writes.
         */
        public static boolean constrained(Map<String, ?> request) {
            if (request.get("json_schema") != null || request.get("grammar") != null) return true;
            if (request.get("response_format") instanceof Map<?, ?> format && !"text".equals(format.get("type"))) return true;
            return request.get("tools") instanceof List<?> tools && !tools.isEmpty() && !"none".equals(request.get("tool_choice"));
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
        optional = optional == null ? List.of() : List.copyOf(optional);
        chatDefaults = chatDefaults == null ? ChatDefaults.NONE : chatDefaults;
        if (parts.isEmpty()) throw new IllegalArgumentException(id + " has no parts");
        List<String> roles = new ArrayList<>(parts.stream().map(Part::role).toList());
        for (OptionalGroup g : optional) roles.addAll(g.parts().stream().map(Part::role).toList());
        if (roles.stream().distinct().count() != roles.size())
            throw new IllegalArgumentException(id + " has two parts in the same role");
        if (optional.stream().map(OptionalGroup::name).distinct().count() != optional.size())
            throw new IllegalArgumentException(id + " has two optional groups of the same name");
    }

    /** A set with no {@link #chatDefaults}, as every set was before there were any. */
    public ModelSet(String id, Kind kind, String title, String engine, List<Part> parts, String license, boolean gated,
                    List<String> aliases, Set<Capability> capabilities, List<OptionalGroup> optional, FineTune fineTune) {
        this(id, kind, title, engine, parts, license, gated, aliases, capabilities, optional, fineTune, ChatDefaults.NONE);
    }

    /** A set that is no fine-tune ({@link #fineTune}), as every set was before there were any. */
    public ModelSet(String id, Kind kind, String title, String engine, List<Part> parts, String license, boolean gated,
                    List<String> aliases, Set<Capability> capabilities, List<OptionalGroup> optional) {
        this(id, kind, title, engine, parts, license, gated, aliases, capabilities, optional, null);
    }

    /** A set with no {@link #optional} groups, as before there were any. */
    public ModelSet(String id, Kind kind, String title, String engine, List<Part> parts, String license, boolean gated,
                    List<String> aliases, Set<Capability> capabilities) {
        this(id, kind, title, engine, parts, license, gated, aliases, capabilities, List.of());
    }

    /** A set the catalogue declares no {@link #capabilities} for, as before they were declared. */
    public ModelSet(String id, Kind kind, String title, String engine, List<Part> parts, String license, boolean gated,
                    List<String> aliases) {
        this(id, kind, title, engine, parts, license, gated, aliases, Set.of());
    }

    /**
     * A set with no license note, not gated, no aliases, no capabilities and no chat defaults; see {@link #withLicense},
     * {@link #withGated}, {@link #withAliases}, {@link #withCapabilities} and {@link #withChatDefaults}.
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

    public ModelSet withLicense(String license) { return new ModelSet(id, kind, title, engine, parts, license, gated, aliases, capabilities, optional, fineTune, chatDefaults); }

    public ModelSet withGated(boolean gated) { return new ModelSet(id, kind, title, engine, parts, license, gated, aliases, capabilities, optional, fineTune, chatDefaults); }

    public ModelSet withAliases(String... aliases) { return new ModelSet(id, kind, title, engine, parts, license, gated, List.of(aliases), capabilities, optional, fineTune, chatDefaults); }

    /** This set with these {@link #chatDefaults} in place of its own ({@link ChatDefaults#NONE} for none). */
    public ModelSet withChatDefaults(ChatDefaults chatDefaults) {
        return new ModelSet(id, kind, title, engine, parts, license, gated, aliases, capabilities, optional, fineTune, chatDefaults);
    }

    /** This set with one more {@link #optional} group. */
    public ModelSet withOptional(OptionalGroup group) {
        List<OptionalGroup> groups = new ArrayList<>(optional);
        groups.add(group);
        return new ModelSet(id, kind, title, engine, parts, license, gated, aliases, capabilities, groups, fineTune, chatDefaults);
    }

    /** The optional group of this name. */
    public Optional<OptionalGroup> optionalGroup(String name) {
        return optional.stream().filter(g -> g.name().equals(name)).findFirst();
    }

    /**
     * Every file the set knows of: its {@link #parts}, then its optional groups' (each group in order). For what must
     * know a file is the set's whether or not it was pulled: the catalogue's pin for it ({@link ModelCatalog#source}),
     * and a listing that would otherwise show a group's file as a model of its own. Not for loading or sizing the set.
     */
    public List<Part> allParts() {
        List<Part> all = new ArrayList<>(parts);
        for (OptionalGroup g : optional) all.addAll(g.parts());
        return List.copyOf(all);
    }

    /**
     * The set with the named optional groups' files among its {@link #parts}, after its own, for {@link FornaxHub} to
     * plan, pull or report them with the set as one thing ({@code fornax pull flux3-klein --with pup}). The id stays
     * the set's, so its messages name it and {@link FornaxHub#evict} sees itself in the catalogue; the groups taken in
     * leave {@link #optional}. No names: this set.
     *
     * @throws IllegalArgumentException for a name that is none of its groups, naming those it has
     */
    public ModelSet including(Collection<String> groups) {
        if (groups.isEmpty()) return this;
        List<Part> all = new ArrayList<>(parts);
        List<OptionalGroup> rest = new ArrayList<>();
        Set<String> wanted = new LinkedHashSet<>(groups);
        for (OptionalGroup g : optional) {
            if (wanted.remove(g.name())) all.addAll(g.parts());
            else rest.add(g);
        }
        if (!wanted.isEmpty()) throw new IllegalArgumentException(id + " has no optional " + String.join(", ", wanted)
                + (optional.isEmpty() ? "; it has no optional parts" : "; it has " + groupNames()));
        return new ModelSet(id, kind, title, engine, all, license, gated, aliases, capabilities, rest, fineTune, chatDefaults);
    }

    /**
     * The set with every optional group among its parts ({@link #including}): what removing the set removes, so that
     * {@code fornax rm} leaves no group's files behind without a set to name them.
     */
    public ModelSet includingAll() { return including(optional.stream().map(OptionalGroup::name).toList()); }

    /**
     * One optional group as a set of its own, to ask {@link FornaxHub#status} whether it is on disk or to
     * {@link FornaxHub#require} its files before running it. Its id is the set's with {@code +name}
     * ({@code flux3-klein+pup}); its kind, title, engine and license the group's.
     *
     * @throws IllegalArgumentException for a name that is none of its groups
     */
    public ModelSet group(String name) {
        OptionalGroup g = optionalGroup(name).orElseThrow(() -> new IllegalArgumentException(id + " has no optional "
                + name + (optional.isEmpty() ? "" : "; it has " + groupNames())));
        return new ModelSet(id + "+" + g.name(), g.kind(), g.title(), g.engine(), g.parts(), g.license(), gated,
                List.of(), Set.of());
    }

    /** The optional groups' names, for messages: "pup". */
    public String groupNames() { return String.join(", ", optional.stream().map(OptionalGroup::name).toList()); }

    /** This set with these capabilities in place of its own; a capability named twice is listed once. */
    public ModelSet withCapabilities(Capability... capabilities) {
        Set<Capability> declared = EnumSet.noneOf(Capability.class);
        Collections.addAll(declared, capabilities);
        return new ModelSet(id, kind, title, engine, parts, license, gated, aliases, declared, optional, fineTune, chatDefaults);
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
        return new ModelSet(id + idSuffix, kind, title + titleSuffix, engine, rest, license, gated, List.of(), capabilities,
                optional, fineTune, chatDefaults);
    }

    /** Whether {@code name} is this set's id or one of its aliases, ignoring case. */
    public boolean isNamed(String name) {
        return id.equalsIgnoreCase(name) || aliases.stream().anyMatch(a -> a.equalsIgnoreCase(name));
    }
}
