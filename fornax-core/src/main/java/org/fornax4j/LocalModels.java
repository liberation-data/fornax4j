package org.fornax4j;

import org.fornax4j.api.Capability;
import org.fornax4j.hub.FineTuneRef;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufFiles;
import org.fornax4j.hub.GgufHeader;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelKinds;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.ModelReferences;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.PullListener;
import org.fornax4j.hub.PullPlan;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Models by name, found with {@link FornaxHub} and leased from a {@link ModelPool}: the part of serving models that
 * doesn't depend on any engine. The OpenAI server and the engine modules' in-process providers (fornax-api's
 * {@code spi.LocalProvider}, #324) both take a name from a caller, need to know what it is for, whether they may
 * serve it, where its files are (downloading them the first time, when allowed), and then a loaded model shared
 * within a memory budget; this is that, once, so neither depends on the other and they say the same things.
 *
 * <p>A name is a catalogue alias ({@code qwen3-4b}, {@code flux2-klein}, {@code kokoro}, {@code whisper-base.en}), an
 * {@code org/name[:TAG]} reference to one GGUF (or whisper.cpp) file, a path to one, or, for embeddings and
 * reranking, one of the models known by name (the caller's embedding models, the catalogue's rerankers). Each is
 * found for a use, one of {@link #USES}: one GGUF may be loaded
 * for chat and for embeddings, so the use is part of the model's key in the pool. A reranker and a stem-separation
 * model are the exceptions ({@link #EXCLUSIVE}): each GGUF is for its own use alone, and is refused for any other, as
 * any other model is for theirs.
 *
 * <p>What can't be served is an exception the caller turns into its own error: {@link UnknownModelException} for a
 * name that names nothing here, {@link IllegalArgumentException} for a request about a model that is there but
 * can't be used so, {@link UncheckedIOException} for the Hub or the disk failing, and {@link IllegalStateException}
 * from {@link Found#file} for a broken catalogue entry.
 * Loading the model is the caller's ({@link #lease}), as only the engine module knows how.
 */
public final class LocalModels {
    /** What each use is called in a message: also the uses this finds models for. */
    private static final Map<Capability, String> WHAT = new EnumMap<>(Map.of(
            Capability.CHAT, "chat",
            Capability.EMBEDDING, "embeddings",
            Capability.RERANK, "reranking",
            Capability.IMAGE, "image generation",
            Capability.SPEECH, "speech",
            Capability.TRANSCRIPTION, "transcription",
            Capability.STEMS, "stem separation",
            Capability.SONG, "song generation",
            Capability.VIDEO, "video generation",
            Capability.DETECTION, "detection"));
    /**
     * The catalogue kind whose models each use takes (chat's with vision's). Embeddings' and reranking's sets are found
     * by name, not as sets ({@link #BY_FILE}).
     */
    private static final Map<Capability, Kind> KIND = new EnumMap<>(Map.of(
            Capability.CHAT, Kind.CHAT,
            Capability.EMBEDDING, Kind.EMBEDDING,
            Capability.RERANK, Kind.RERANK,
            Capability.IMAGE, Kind.IMAGE,
            Capability.SPEECH, Kind.SPEECH,
            Capability.TRANSCRIPTION, Kind.TRANSCRIPTION,
            Capability.SONG, Kind.SONG,
            Capability.VIDEO, Kind.VIDEO,
            Capability.DETECTION, Kind.DETECTION));
    /** The uses a model is found for: {@link #find} refuses the other capabilities, which are traits, not uses. */
    public static final Set<Capability> USES = Collections.unmodifiableSet(WHAT.keySet());
    /**
     * The uses whose models are one GGUF named by reference or path (or, for embeddings and reranking, known by name),
     * never found as a catalogue set: the catalogue's chat models are no pooled use's (llama.cpp's embeddings output),
     * it has no stem-separation models, and its embedding and reranker sets are the models known by name
     * ({@link LocalRuntime#EMBEDDINGS}, {@link LocalRuntime#RERANKERS}), found by their pinned reference as any
     * caller's are.
     */
    private static final Set<Capability> BY_FILE = Collections.unmodifiableSet(
            EnumSet.of(Capability.EMBEDDING, Capability.RERANK, Capability.STEMS));
    /**
     * The uses whose models are for nothing else, and which take no other model: a reranker, which llama.cpp would load
     * for chat and answer nonsense with, and a stems.cpp GGUF, which no other engine loads at all. Told apart by what
     * {@link #use(String)} says a model is, so a model of one is refused for any other use before it is loaded.
     */
    static final Set<Capability> EXCLUSIVE = Collections.unmodifiableSet(EnumSet.of(Capability.RERANK, Capability.STEMS));

    /**
     * How a refusal names what serves the models and what to do about one that isn't served, which differs by caller:
     * a server's operator restarts it with other flags, an application changes its configuration.
     *
     * @param serves     what serves the models, as a message's subject: "this server", "this application"
     * @param howToServe what to do to serve the model named, a sentence: "Start it with -m qwen3-4b, ...", given its
     *                   name and the name it is downloaded by, which {@code fornax pull} takes (for an embedding model
     *                   known by name that isn't the catalogue's set of that name, its reference; else the name)
     * @param whereListed where the models here are listed, a sentence: "GET /v1/models lists what is here"
     */
    public record Wording(String serves, BiFunction<String, String, String> howToServe, String whereListed) {
        /** Each is required: a null would surface only in a refusal, as a NullPointerException in its place. */
        public Wording {
            Objects.requireNonNull(serves, "serves");
            Objects.requireNonNull(howToServe, "howToServe");
            Objects.requireNonNull(whereListed, "whereListed");
        }

        /**
         * For a model loaded in this process, which loads what is downloaded: fornax pull downloads one by its alias or
         * reference, and an embedding model known by name by its reference unless it is the catalogue's set of that
         * name, which pull takes by name.
         */
        public static final Wording IN_PROCESS = new Wording("this application",
                (name, download) -> "Download it first: fornax pull " + download,
                "Fornax.models() lists what is here");
    }

    private final FornaxHub hub;
    private final Wording wording;
    private final ModelPool pool;
    private final List<String> configured;
    private final boolean allowDownloads;
    /**
     * The models known by name, to their {@code org/name[@revision]:file} references: the caller's embedding models, in
     * its order, then the catalogue's rerankers ({@link LocalRuntime#RERANKERS}). One map, as each is found, downloaded
     * and listed the same way whatever its use ({@link #byNameUse}).
     */
    private final Map<String, String> byName;
    /** The use each name {@link #byName} knows is for: embeddings or reranking. */
    private final Map<String, Capability> byNameUses;
    /**
     * The sha256 of each of those references pinned to a commit, by reference: the caller's for its embedding models,
     * as the references are, and the catalogue's for its rerankers ({@link LocalRuntime#RERANKER_SHA256}).
     */
    private final Map<String, String> sha256;
    private final PullListener pulls;
    private final Consumer<String> log;
    private final Map<String, Found> found = new ConcurrentHashMap<>();
    /** The models downloaded because a caller asked ({@link #requested(String)}): served as {@link #configured} are. */
    private final Set<String> requested = new java.util.concurrent.CopyOnWriteArraySet<>();
    /** The use a model's own file gave, by name, once the file is here: it doesn't change after. */
    private final Map<String, Capability> read = new ConcurrentHashMap<>();
    /**
     * What a model's own file says it is, by name, when that is no model to run by reference ({@link #noUse}): an
     * encoder for another model to use, an image, video or speech model's file, or one whose header doesn't say.
     */
    private final Map<String, String> noUse = new ConcurrentHashMap<>();
    /** The GGUF models in the hub's cache that run by reference, which {@link #here} lists and {@link #find} serves (#747). */
    private final CachedGgufs cached;
    /** The SHA-256s of files on disk that {@link Resolved.File#sha256()} was asked for: no other SHA-256 is worked out. */
    private final FileHashes hashes = new FileHashes();

    /**
     * Checks each model before it is leased or pinned ({@link #lease}, {@link #pin}), refusing by throwing: its runtime's
     * check, which counts it as a use of the runtime and, with a {@link Gate}, that the gate decided on it
     * ({@link LocalRuntime#gate}); nothing with no runtime. Gives the model as it is
     * leased: with a gate, a variant ({@link Found#withFile}) keyed by its file's contents as well as its path.
     */
    volatile java.util.function.UnaryOperator<Found> admit = f -> f;
    /**
     * With a {@link Gate}, a model's GGUF, given for its header to be read ({@link #gguf}: its chat template, for its
     * traits or a call's tools): the file of the files INFO was decided on, refusing by throwing
     * ({@link LocalRuntime#gate}); without a gate, as {@link #onDiskGguf} finds it; null with no runtime.
     */
    volatile java.util.function.BiFunction<String, Capability, Optional<Path>> readable;
    /** Told of each model as it is leased or pinned, once {@link #admit} lets it: for tests. */
    volatile Consumer<Found> leasing = f -> {};

    /** A model name, found: its key in the pool, its files by role, and its catalogue set (null for a file or reference). */
    public record Found(String key, String id, Capability use, Map<String, Path> files, ModelSet set) {
        /** The file in this role, which the loader needs: a set without it is a broken catalogue entry, not a bad request. */
        public Path file(String role) {
            Path p = files.get(role);
            if (p == null) throw new IllegalStateException(id + " has no " + role + " among " + files.keySet());
            return p;
        }

        /**
         * This model with {@code file} in {@code role} in place of its own (an image set with another text encoder,
         * #758): another model to the pool, its key this one's with the file's real path after it
         * ({@link #VARIANT}), so a call with it and one without never share a loaded model, and two with the same file,
         * however each named it, do. Its id is this one's, the model it is a variant of, as the log and a refusal name it.
         *
         * @throws IllegalStateException for a role this model has no file in
         * @throws UncheckedIOException  when the file's real path can't be read (it is gone)
         */
        public Found withFile(String role, Path file) {
            file(role);
            Path real;
            try { real = file.toRealPath(); }
            catch (IOException e) { throw new UncheckedIOException(file + ": " + e.getMessage(), e); }
            Map<String, Path> replaced = new LinkedHashMap<>(files);
            replaced.put(role, real);
            return new Found(variantKey(key, role, real), id, use, Collections.unmodifiableMap(replaced), set);
        }
    }

    /**
     * What a variant's pool key ({@link Found#withFile}) has after its model's: {@code IMAGE:flux2-klein (with llm
     * /models/encoder.gguf)}. The listings ({@link #here}) leave such a key out, as no name a request may give is its id:
     * it is loaded for the requests that ask for its file, and unloaded as any other model is, by the pool.
     */
    public static final String VARIANT = " (with ";

    /**
     * The pool key of the model keyed {@code key} with the file whose real path is {@code real} in {@code role} in place
     * of its own ({@link #VARIANT}): {@link Found#withFile}'s, and Fornax4j Studio's for its own pool, so that every
     * pool over these models keys a variant alike, and {@link #variantOf} reads any of them back.
     */
    public static String variantKey(String key, String role, Path real) { return key + VARIANT + role + " " + real + ")"; }

    /**
     * {@link #variantKey(String, String, Path)} with the file's SHA-256 after its path: a variant's key where a
     * {@link Gate} decides on models, so that the file rewritten where it is is another model to the pool.
     */
    static String variantKey(String key, String role, Path real, String sha256) {
        return key + VARIANT + role + " " + real + " sha256:" + sha256 + ")";
    }

    /**
     * The key of the model a variant's key ({@link #variantKey}) is a variant of, which unloading that model unloads it
     * with and which a listing or a refusal names it by, as the variant's own key has a path in it; any other key as it is.
     */
    public static String variantOf(String key) {
        int at = key.indexOf(VARIANT);
        return at < 0 ? key : key.substring(0, at);
    }

    /**
     * @param configured     the models this was started with, which may be named whether or not they are downloaded
     * @param allowDownloads whether a name not among them, and not downloaded, may be: it is downloaded on first use
     * @param embeddings     the embedding models known by name, each to its {@code org/name[@revision]:file}
     *                       reference ({@code qwen3-embedding-0.6b}); the caller's, as only the engine module knows its
     *                       weights. The catalogue's rerankers ({@link LocalRuntime#RERANKERS}) are known by name too
     * @param embeddingSha256 the sha256 of each of those references that is pinned to a commit, by reference
     *                       ({@link LocalRuntime#EMBEDDING_SHA256}): a download of it is checked against that, and the
     *                       file under another commit, linked to the blob of that hash, is it too
     * @param log            where "downloading ..." and "loading ..." go
     * @param wording        how its refusals name the caller ({@link Wording#IN_PROCESS} for one in this process)
     * @throws IllegalArgumentException for an embedding reference that doesn't name its file, or a sha256 that isn't
     *                                  one, is for a reference that isn't at a commit, or is for none of the
     *                                  references; or an embedding model named as a reranker known by name is
     * @throws NullPointerException     for a null argument: each is used only later, in a download, a load or a refusal
     */
    public LocalModels(FornaxHub hub, ModelPool pool, List<String> configured, boolean allowDownloads,
                       Map<String, String> embeddings, Map<String, String> embeddingSha256, PullListener pulls,
                       Consumer<String> log, Wording wording) {
        for (String reference : embeddingSha256.keySet())   // a typo would drop the check without a word
            if (!embeddings.containsValue(reference))
                throw new IllegalArgumentException("a sha256 for " + reference
                        + ", which isn't an embedding model's reference");
        Map<String, String> hashes = new java.util.HashMap<>(embeddingSha256);
        hashes.putAll(LocalRuntime.RERANKER_SHA256);
        this.sha256 = Map.copyOf(hashes);
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, Capability> uses = new java.util.HashMap<>();
        for (var e : embeddings.entrySet()) {
            names.put(e.getKey(), e.getValue());
            uses.put(e.getKey(), Capability.EMBEDDING);
        }
        for (var e : LocalRuntime.RERANKERS.entrySet()) {
            if (names.keySet().stream().anyMatch(e.getKey()::equalsIgnoreCase))
                throw new IllegalArgumentException(e.getKey() + " is a reranker known by name, not an embedding model");
            names.put(e.getKey(), e.getValue());
            uses.put(e.getKey(), Capability.RERANK);
        }
        for (var e : names.entrySet()) {
            if (ModelRef.tryParse(e.getValue()).filter(r -> r.tag() != null).isEmpty())
                throw new IllegalArgumentException(e.getKey() + ": " + e.getValue()
                        + " isn't an org/name[@revision]:file reference");
            source(e.getValue());   // a bad hash fails here, not on the model's first use
        }
        this.hub = Objects.requireNonNull(hub, "hub");
        this.pool = Objects.requireNonNull(pool, "pool");
        this.configured = List.copyOf(configured);
        this.allowDownloads = allowDownloads;
        this.byName = Collections.unmodifiableMap(names);
        this.byNameUses = Map.copyOf(uses);
        this.pulls = Objects.requireNonNull(pulls, "pulls");
        this.log = Objects.requireNonNull(log, "log");
        this.wording = Objects.requireNonNull(wording, "wording");
        this.cached = new CachedGgufs(hub.cacheRoot());
    }

    // ---- what a model is for ----

    /**
     * What a model is for: embeddings or reranking for a model known by name ({@code bge-m3}, whose name doesn't say
     * so), else as {@link #use(String, Optional)} says with the GGUF it names when that is here to read: a path, or a
     * reference already in the cache.
     */
    public Capability use(String name) {
        Capability byNameUse = byNameUse(name);
        if (byNameUse != null) return byNameUse;
        Capability known = read.get(name);
        if (known != null) return known;
        Optional<Path> gguf = ModelCatalog.byName(name).isPresent() ? Optional.empty() : onDisk(name);
        if (gguf.isEmpty()) return use(name, Map.of());   // until it is downloaded, the name decides, and may be wrong
        return remember(name, ModelKinds.beside(GgufHeader.read(gguf.get()), gguf.get()));
    }

    /**
     * What the GGUF a name was fetched to says it is for, remembered as {@link #use(String)}'s answer: a reference on
     * a branch or tag ({@code @main}) has a file the cache alone can't name, so only whoever fetched it can read it.
     */
    public Capability reread(String name, Path gguf) {
        if (ModelCatalog.byName(name).isPresent()) return use(name, Map.of());   // its header isn't read
        return remember(name, ModelKinds.beside(GgufHeader.read(gguf), gguf));
    }

    /**
     * What {@link #noUse} said of a name's own file when {@link #use(String)} or {@link #reread} last read it: empty for
     * a model to run, and for one whose file hasn't been read (not here yet, or a catalogue set's).
     */
    public Optional<String> noUseOf(String name) { return Optional.ofNullable(noUse.get(name)); }

    /** What a name's own file, whose header this is, says it is for, and whether it is one to run at all, remembered. */
    private Capability remember(String name, Map<String, Object> header) {
        Capability use = use(name, header);
        noUse(header).ifPresentOrElse(e -> noUse.put(name, e), () -> noUse.remove(name));
        read.put(name, use);
        return use;
    }

    /**
     * What a GGUF is, as a refusal says it, when its header says it is an encoder for another model to use
     * ({@link GgufHeader#encoderOnly}), not a model of its own: such a file has no use here, chat or any other, as it
     * has no decoder and pools nothing. A text encoder that image and video models use (UMT5-XXL's {@code t5encoder})
     * would otherwise be taken for a chat model, as nothing else in its header says what it is (#590). Empty for any
     * other header.
     */
    public static Optional<String> encoder(Map<String, Object> header) {
        return GgufHeader.encoderOnly(header).map(arch -> encoderWords(arch, false));
    }

    /**
     * {@link #encoder} said of several GGUFs that share this header's architecture, as a repo's quantizations do:
     * "text encoders that image and video models use (t5encoder), not models to run on their own" (#594). Empty for
     * any other header.
     */
    public static Optional<String> encoders(Map<String, Object> header) {
        return GgufHeader.encoderOnly(header).map(arch -> encoderWords(arch, true));
    }

    /**
     * What an encoder that pools nothing ({@link GgufHeader#unpooled}) is, as a refusal and {@code fornax list} say it.
     */
    public static String unpooled(String arch) {
        return "an embedding or reranking model's encoder (" + arch + ") whose GGUF sets no pooling type, so llama.cpp"
                + " pools nothing with it: it neither embeds, reranks nor chats; a conversion that sets its pooling type"
                + " (llama.cpp's convert_hf_to_gguf.py, now) runs";
    }

    private static String encoderWords(String arch, boolean several) {
        String own = several ? ", not models to run on their own" : ", not a model to run on its own";
        return switch (arch) {
            case "t5encoder" -> (several ? "text encoders" : "a text encoder") + " that image and video models use (t5encoder)" + own;
            default -> (several ? "encoders" : "an encoder") + " that other models use (" + arch + ": a vision or audio model's"
                    + " projector, or an image model's text encoder)" + own;
        };
    }

    /**
     * What a GGUF is, as a refusal says it, when its header says it is no model to run by reference, for chat or any
     * other use: an encoder for another model ({@link #encoder}); an embedding or reranking model's encoder whose GGUF
     * sets no pooling type ({@link GgufHeader#unpooled}, #748); an image or video model's weights, or a text-to-speech
     * model's or a speech-recognition model's (by the projector beside it: {@link ModelKinds#beside}), which only a
     * catalogue set of their kind runs, with the files beside them (#707, #706, #736); or a header that
     * says nothing {@link ModelKinds#use(Map)} knows (no tokenizer, an architecture not known here), which is said to
     * be unknown rather than taken for chat. Empty for a model to run, and for no header at all (a file not here yet).
     */
    public static Optional<String> noUse(Map<String, Object> header) {
        var encoder = encoder(header);
        if (encoder.isPresent() || header.isEmpty()) return encoder;
        var unpooled = GgufHeader.unpooled(header);
        if (unpooled.isPresent()) return Optional.of(unpooled(unpooled.get()));
        String arch = GgufHeader.architecture(header).orElse(null);
        var use = ModelKinds.use(header);
        if (use.isEmpty())
            return Optional.of("a GGUF whose header doesn't say what it is for (" + (arch == null ? "no architecture"
                    : "architecture " + arch) + ", no tokenizer), so not a language model to chat with; Fornax4j can't"
                    + " tell what runs it");
        return switch (use.get()) {
            case IMAGE, VIDEO -> Optional.of("the weights of an image or video model (" + arch + "), which run only as"
                    + " part of a catalogue set, beside its text encoder and VAE, not on their own: image generation takes "
                    + ids(Kind.IMAGE) + "; video generation takes " + ids(Kind.VIDEO));
            case SPEECH -> Optional.of("a text-to-speech model (" + arch + "), which speaks only with its projector, as"
                    + " a catalogue set, not on its own: speech takes " + ids(Kind.SPEECH));
            // only a speech-recognition projector beside a language model says this (ModelKinds.beside)
            case TRANSCRIPTION -> Optional.of("a speech-recognition model (" + arch + "), which hears only with its"
                    + " projector, as a catalogue set, not on its own: transcription takes " + ids(Kind.TRANSCRIPTION));
            default -> Optional.empty();
        };
    }

    /**
     * What a model is for: its catalogue kind; else, for a GGUF, what its header says by the rule every caller shares
     * ({@link ModelKinds#use(Map)}): stem separation for a stems.cpp header, reranking or embeddings by its pooling
     * type, image, video or speech for such a model's architecture, chat only for a language model llama.cpp's chat path
     * loads (a tokenizer, and none of those architectures: #707, #706); a language model without a pooling type is for
     * embeddings when its name says so, as before, but an embedding or reranking model's encoder without one pools
     * nothing, and {@link #noUse} refuses it (#748). Else, when there's no header to read, stem separation for a name
     * that says "demucs" or reranking for one that says "rerank"; else embeddings for a name that says so, else chat,
     * which the header, once the file is here, may correct. A reranker is its own use, not chat: its GGUF is a language
     * model's with a classifier head, which llama.cpp would load for chat and answer nonsense with.
     *
     * <p>A header {@link #noUse} names (an encoder for another model, an image, video or speech model's file, or one
     * that says nothing known) is no model to run by reference: what this says of it is the nearest use only (its
     * kind's, or, for an encoder or an unknown header, what its name says), and {@link #find} refuses it for every use,
     * and {@link #here} doesn't list it. A caller that lists files or says what one is asks {@link #noUse} first.
     */
    public static Capability use(String name, Optional<Path> gguf) {
        if (ModelCatalog.byName(name).isPresent()) return use(name, Map.of());   // its header isn't read
        // read once, for every question
        return use(name, gguf.map(p -> ModelKinds.beside(GgufHeader.read(p), p)).orElse(Map.of()));
    }

    /**
     * {@link #use(String, Optional)} for a GGUF's metadata already read ({@link GgufHeader#read}; empty for none): as
     * Fornax4j Studio's lookup of a reference has it from the start of the file on the Hub, before it is downloaded, so
     * that it says the kind the listing will once it is.
     */
    public static Capability use(String name, Map<String, Object> header) {
        var set = ModelCatalog.byName(name);
        if (set.isPresent()) return switch (set.get().kind()) {
            case EMBEDDING -> Capability.EMBEDDING;
            case RERANK -> Capability.RERANK;
            case IMAGE -> Capability.IMAGE;
            case SPEECH -> Capability.SPEECH;
            case TRANSCRIPTION -> Capability.TRANSCRIPTION;
            case SONG -> Capability.SONG;
            case VIDEO -> Capability.VIDEO;
            case DETECTION -> Capability.DETECTION;
            default -> Capability.CHAT;
        };
        return ModelKinds.use(name, header).orElse(Capability.CHAT);   // the rule every caller shares
    }

    /** The GGUF a path or reference names, if it is on disk: the path's file, or the reference's in the cache. Never fetched. */
    public Optional<Path> onDisk(String name) {
        return ModelReferences.isPath(name) ? Optional.of(Path.of(name)).filter(Files::isRegularFile)
                : ModelRef.tryParse(name).flatMap(hub::cached);
    }

    // ---- names ----

    private static String canonical(String name) {
        return ModelCatalog.byName(name).map(ModelSet::id).orElse(name.strip());
    }

    /**
     * The name a model is kept by: a catalogue alias as its id, and a model known by name (an embedding model, a
     * reranker) as that name, in whatever case they were given (else {@code QWEN3-4B} and {@code qwen3-4b} would be
     * loaded twice); a reference or a path as given, as the Hub and the filesystem may care about its case.
     */
    public String canonical(String name, Capability use) {
        if (ModelReferences.isPath(name)) return name;
        if (use == Capability.EMBEDDING || use == Capability.RERANK) {   // aliases aren't embeddings
            String known = byNameKey(name);
            return known != null && byNameUses.get(known) == use ? known : name;
        }
        return canonical(name);
    }

    /** The name a model known by name ({@link #byName}) goes by, for this name in any case; null for none. */
    private String byNameKey(String name) {
        return byName.keySet().stream().filter(name::equalsIgnoreCase).findFirst().orElse(null);
    }

    /** What a model known by name ({@link #byName}) is for, by its name in any case: null for one it doesn't know. */
    private Capability byNameUse(String name) {
        String known = byNameKey(name);
        return known == null ? null : byNameUses.get(known);
    }

    /** Whether a name, as {@link #canonical} gives it, is a model known by name for this use. */
    private boolean knownByName(Capability use, String name) {
        return byName.containsKey(name) && byNameUses.get(name) == use;
    }

    /** The names known by name for a use, in order: "qwen3-embedding-0.6b, bge-m3". */
    private List<String> namesFor(Capability use) {
        return byName.keySet().stream().filter(n -> byNameUses.get(n) == use).toList();
    }

    /** A model's key in the pool: {@code EMBEDDING:qwen3-embedding-0.6b}. */
    public static String key(Capability use, String id) { return use + ":" + id; }

    /** The model found for use by this id (as {@link #canonical} gives it) with its files, if one has been. */
    public Optional<Found> found(Capability use, String id) { return Optional.ofNullable(found.get(key(use, id))); }

    // ---- finding ----

    /**
     * The model a name names, for use. With {@code fetch}, its files too, downloaded the first time; without, only
     * checked (no network, nothing loaded), so a caller can refuse a request before it starts answering.
     *
     * @throws UnknownModelException    for a name that names nothing here, or that this doesn't serve
     * @throws IllegalArgumentException for a model that can't be used so (another kind, a set named by path, a file
     *                                  that isn't a GGUF, an encoder for another model: {@link #encoder}), or a use
     *                                  not among {@link #USES}
     * @throws UncheckedIOException     when the Hub or the disk fails
     */
    public Found find(String model, Capability use, boolean fetch) {
        if (!USES.contains(use))
            throw new IllegalArgumentException(use + " isn't a use a model is found for; those are " + USES);
        String name = canonical(model, use);
        Found known = found.get(key(use, name));   // a name found once needs no hub (nor its progress line) again
        if (known != null) return known;
        Capability actual = knownUse(name);   // before anything is fetched
        checkNoUse(name);
        checkExclusive(name, use, actual);
        Found f = locate(name, use, fetch);
        if (fetch) found.put(key(use, name), f);
        return f;
    }

    /**
     * Refuses a model of an {@link #EXCLUSIVE} use (a reranker, a stem-separation model) for any other use, and any
     * other model for one of those uses, by what {@code actual} says the model is (null: nothing says yet, so nothing
     * is refused). llama.cpp would load a reranker for chat and answer nonsense, and refuses one for embeddings, or
     * another model for reranking, only once it has loaded it; stems.cpp and llama.cpp refuse each other's GGUFs only as
     * they load them.
     *
     * @throws IllegalArgumentException naming the model and what it is for instead
     */
    private void checkExclusive(String name, Capability use, Capability actual) {
        if (actual == null || actual == use || !EXCLUSIVE.contains(actual) && !EXCLUSIVE.contains(use)) return;
        if (EXCLUSIVE.contains(actual))
            throw new IllegalArgumentException(name + " is " + noun(actual) + ", which " + what(use) + " can't use: it "
                    + (actual == Capability.RERANK ? "scores documents against a query" : "splits a song into stems")
                    + " (" + what(actual) + ")");
        throw new IllegalArgumentException(name + " isn't " + noun(use) + " (it is for " + what(actual) + "); " + takes(use));
    }

    /**
     * Refuses a model whose own file, read once it is on disk ({@link #use(String)}, {@link #reread}), is no model to
     * run by reference ({@link #noUse}), for every use: llama.cpp would load a text encoder for chat, with nothing to
     * answer with, and an image or video model's file fail as it loaded (#707).
     *
     * @throws IllegalArgumentException saying what the model is
     */
    private void checkNoUse(String name) {
        String what = noUse.get(name);
        if (what != null) throw new IllegalArgumentException(name + " is " + what);
    }

    /** An exclusive use's model, as a refusal names it: "a reranker", "a stem-separation model". */
    private static String noun(Capability use) { return use == Capability.RERANK ? "a reranker" : "a stem-separation model"; }

    /**
     * What a model is for, where more than its name says so: a model known by name, or a GGUF on disk, by its
     * header ({@link #use(String)}); else null. A catalogue alias is left to {@link #locate}, which refuses one of
     * another kind with what the use takes; a reference not downloaded yet has only its name, which may be wrong.
     */
    private Capability knownUse(String name) {
        Capability byNameUse = byNameUse(name);
        if (byNameUse != null) return byNameUse;
        if (ModelCatalog.byName(name).isPresent() || onDisk(name).isEmpty()) return null;
        return use(name);
    }

    /**
     * What a use whose models are named by file takes ({@link #BY_FILE}), for a refusal: "reranking takes
     * qwen3-reranker-0.6b, or a reranker GGUF by org/name:TAG or path", the models known by name first.
     */
    private String takes(Capability use) {
        return switch (use) {
            case RERANK -> "reranking takes " + named(use) + "a reranker GGUF by org/name:TAG or path";
            case STEMS -> "stem separation takes a stems.cpp GGUF (such as HTDemucs) by org/name:TAG or path";
            default -> "embeddings take " + named(use) + "an embedding GGUF by org/name:TAG or path";
        };
    }

    /** The models known by name for a use, as {@link #takes} starts its list: "bge-m3, or ", or nothing for none. */
    private String named(Capability use) {
        List<String> names = namesFor(use);
        return names.isEmpty() ? "" : String.join(", ", names) + ", or ";
    }

    private Found locate(String name, Capability use, boolean fetch) {
        String transcriptionRole = "model";
        // needs a catalogue set, not one file
        boolean needsSet = use == Capability.IMAGE || use == Capability.SPEECH || use == Capability.SONG
                || use == Capability.VIDEO || use == Capability.DETECTION;
        if (ModelReferences.isPath(name)) {
            if (needsSet)
                throw new IllegalArgumentException(name + ": " + what(use) + " needs several files; name one by its alias: "
                        + ids(KIND.get(use)));
            if (!servable(name)) throw notServed(name, "isn't one " + wording.serves() + " was started with");
            return new Found(key(use, name), name, use,
                    Map.of(use == Capability.TRANSCRIPTION ? transcriptionRole : "gguf", Path.of(name)), null);
        }
        String ref = name;
        boolean knownByName = knownByName(use, name);
        if (knownByName) ref = byName.get(name);
        var alias = ModelCatalog.byName(name);
        if (alias.isPresent() && !BY_FILE.contains(use)) {
            ModelSet m = alias.get();
            if (!fits(m.kind(), use))
                throw new IllegalArgumentException(m.id() + " is " + m.kind().aNoun() + "; " + what(use) + " takes "
                        + ids(KIND.get(use)));
            if (!servable(name) && !hub.status(m).available()) throw notServed(m.id(), "isn't downloaded");
            return new Found(key(use, m.id()), m.id(), use, fetch ? pull(m) : Map.of(), m);
        }
        // an embedding set this wasn't given by name (a caller's own embeddings): unknown here, not of the wrong kind
        if (alias.isPresent() && !knownByName && alias.get().kind() == Kind.EMBEDDING && use == Capability.EMBEDDING)
            throw new UnknownModelException("no model " + alias.get().id() + " here: it isn't among the embedding models "
                    + wording.serves() + " knows by name; " + takes(use) + " (" + wording.whereListed() + ")");
        if (alias.isPresent() && !knownByName)
            throw new IllegalArgumentException(alias.get().id() + " is " + alias.get().kind().aNoun() + "; " + takes(use));
        if (ModelRef.tryParse(ref).isEmpty())
            throw new UnknownModelException("no model " + name + ": name a catalogue alias, an org/name:TAG reference or a path "
                    + "(" + wording.whereListed() + ")");
        if (needsSet)
            throw new IllegalArgumentException(name + ": " + what(use) + " loads a model set from the catalogue ("
                    + ids(KIND.get(use)) + "), not a reference");
        Optional<Path> downloaded = knownByName ? fileByName(name) : servable(name) ? Optional.empty() : inCache(name);
        if (!servable(name) && downloaded.isEmpty()) {
            // a branch's file is the one the Hub names now, which the cache can't say: on disk or not, that name isn't served
            var branch = knownByName ? Optional.<ModelRef>empty() : ModelRef.tryParse(name).filter(ModelRef::onBranch);
            throw notServed(name, branch.isPresent() ? "is on a branch or tag, whose file only the Hub can name, so it is"
                    + " served from the cache only as " + new ModelRef(branch.get().repo(), null, branch.get().tag())
                    + " (or at a commit)"
                    : knownByName || ModelRef.tryParse(name).isPresent() ? "isn't downloaded"
                    : "isn't one " + wording.serves() + " was started with");
        }
        if (!fetch) return new Found(key(use, name), name, use, Map.of(), null);
        // the file found, which may be the pinned one under another commit: fetching the reference would want the Hub
        if (downloaded.isPresent())
            return new Found(key(use, name), name, use,
                    Map.of(use == Capability.TRANSCRIPTION ? transcriptionRole : "gguf", downloaded.get()), null);
        Map<String, Path> files;
        // a pinned one is pulled as its Source, so the download is checked against its sha256, not the Hub's hash
        ModelSet.Source pinned = knownByName ? sourceByName(name).filter(ModelSet.Source::pinned).orElse(null) : null;
        try {   // fetch's IllegalArgumentException (a URL, a tag of several files) is the name's
            files = pinned == null ? hub.fetch(ref, pulls) : hub.pull(byNameSet(name, ref, pinned), pulls);
        }
        catch (HubException e) {
            if (e.reason() == HubException.Reason.NOT_FOUND) throw new UnknownModelException(name + ": " + e.getMessage(), e);
            throw new UncheckedIOException(name + ": " + e.getMessage(), e);
        } catch (IOException e) { throw new UncheckedIOException(name + ": " + e, e); }
        String role = use == Capability.TRANSCRIPTION ? (files.containsKey("gguf") ? "gguf" : transcriptionRole) : "gguf";
        if (!files.containsKey(role)) throw new IllegalArgumentException(name + " isn't a GGUF model (it names " + files.keySet() + ")");
        // fetched just now, so its header is here to read: an encoder, a reranker or stems model named for chat, or a
        // model that isn't one named for reranking or stem separation, is refused
        if (use != Capability.TRANSCRIPTION) {
            Capability actual = reread(name, files.get(role));
            checkNoUse(name);
            checkExclusive(name, use, actual);
        }
        return new Found(key(use, name), name, use,
                Map.of(use == Capability.TRANSCRIPTION ? transcriptionRole : "gguf", files.get(role)), null);
    }

    /**
     * The model a name names, for use, with its files, only if they are on disk already ({@link #downloaded}): what an
     * explicit load or pin takes, which never downloads, as does a call where models load only when told to
     * ({@link LocalRuntime#forCall}). Refused as {@link #find} refuses the name, and else, when it
     * isn't downloaded, with an {@link UnknownModelException} that says so: for a reference on a branch or tag
     * ({@code @main}), whose file only the Hub can name, that it is named without the revision or at a commit.
     *
     * @throws UnknownModelException    for a name that names nothing here, or a model that isn't downloaded
     * @throws IllegalArgumentException as {@link #find} throws it
     * @throws UncheckedIOException     when the disk fails
     */
    public Found findDownloaded(String model, Capability use) {
        Found f = find(model, use, false);   // its refusals first: a name of the wrong kind says so, not "not downloaded"
        if (!f.files().isEmpty()) return f;   // found with its files before
        if (!downloaded(model, use)) {
            String ref = downloadName(f.id());
            // a branch's file is the one the Hub names now, which the cache can't say: that name never loads from disk
            var branch = ModelRef.tryParse(ref).filter(ModelRef::onBranch);
            if (branch.isEmpty()) throw notOnDisk(f.id(), ref);
            ref = new ModelRef(branch.get().repo(), null, branch.get().tag()).toString();
            throw new UnknownModelException("no model " + f.id() + " on disk here: on a branch or tag, its file is the one"
                    + " the Hub names now, and loading or pinning a model (or using one where models load only when told"
                    + " to) never asks the Hub. Name it as " + ref + " (or at a commit) once it is downloaded: fornax pull "
                    + ref + ". " + wording.whereListed());
        }
        return find(model, use, true);   // on disk: its files, without the Hub
    }

    /**
     * {@link #findDownloaded}'s refusal of a model that isn't on disk, where nothing is downloaded: downloaded by
     * {@code ref}.
     */
    private UnknownModelException notOnDisk(String id, String ref) {
        return new UnknownModelException("no model " + id + " on disk here: it isn't downloaded, and loading or pinning a"
                + " model (or using one where models load only when told to) never downloads it. Download it first: fornax"
                + " pull " + ref + ". " + wording.whereListed());
    }

    /**
     * The files of a catalogue set that an engine runs beside a model, not as one, and that no use finds
     * ({@link #USES}): a voice activity detector ({@code silero-vad}, {@link Kind#VAD}) for a live transcription. Found
     * as {@link #find} finds a catalogue set: downloaded first, if need be, where downloads are allowed (or this was
     * started with it, or a caller asked for it), and refused as a model not served is otherwise; without
     * {@code fetch}, only if it is on disk already, as {@link #findDownloaded} finds a model where nothing is downloaded.
     *
     * @param id   the set's id, as the engine names it
     * @param kind its kind, which the engine checks it is: a mistaken id is the engine's error, not the caller's
     * @throws UnknownModelException    when it isn't on disk and may not be downloaded, saying how to download it
     * @throws IllegalStateException    for an id the catalogue hasn't, or a set of another kind
     * @throws UncheckedIOException     when the Hub or the disk fails
     */
    public Map<String, Path> companion(String id, Kind kind, boolean fetch) {
        ModelSet m = ModelCatalog.byName(id).filter(s -> s.kind() == kind)
                .orElseThrow(() -> new IllegalStateException("the catalogue has no " + kind + " set " + id));
        var status = hub.status(m);
        if (status.available()) return status.paths();
        if (!servable(m.id())) throw notServed(m.id(), "isn't downloaded");
        if (!fetch) throw notOnDisk(m.id(), m.id());
        return pull(m);
    }

    /**
     * The model a name names, for use, with its files, if they are on disk, found as {@link #findDownloaded} finds it
     * (so sized as a load sizes it) but not kept: a listing that sizes every model on disk leaves what a later load or
     * {@link #downloaded} finds as it was. Empty for one not wholly on disk. Its files are read from the disk alone,
     * never through {@link #find}'s fetch, so a file gone between a listing's {@link #here} and this (deleted, evicted)
     * makes the model unsized, never a download: a listing must not be able to start one.
     *
     * @throws UnknownModelException    for a name that names nothing here, or that this doesn't serve
     * @throws IllegalArgumentException as {@link #find} throws it
     * @throws UncheckedIOException     when the disk fails
     */
    public Optional<Found> onDiskWithFiles(String model, Capability use) {
        Found f = find(model, use, false);
        if (!f.files().isEmpty()) return Optional.of(f);
        return filesOnDisk(f).map(files -> new Found(f.key(), f.id(), use, files, f.set()));
    }

    /**
     * The files a model found without them ({@link #find} without {@code fetch}) would be found with, by the same
     * roles, if every one is on disk; else empty. From the disk alone, as {@link #downloaded} checks it.
     */
    private Optional<Map<String, Path>> filesOnDisk(Found f) {
        if (f.set() != null) {
            var status = hub.status(f.set());
            return status.available() ? Optional.of(status.paths()) : Optional.empty();
        }
        Optional<Path> file = knownByName(f.use(), f.id()) ? fileByName(f.id()) : onDisk(f.id());
        if (f.use() == Capability.TRANSCRIPTION) return file.map(p -> Map.of("model", p));
        // as locate refuses a reference's file that isn't a GGUF: a load would, so it has no size to list
        return file.filter(p -> GgufFiles.isGguf(p.getFileName().toString())).map(p -> Map.of("gguf", p));
    }

    /**
     * Whether the model a name names for use is on disk: a path's file, a model known by name's, a catalogue set's
     * every file, or a reference's file in the cache. Nothing is fetched.
     */
    public boolean downloaded(String model, Capability use) {
        String name = canonical(model, use);
        if (found(use, name).isPresent()) return true;   // found only with its files, which are here
        if (ModelReferences.isPath(name)) return onDisk(name).isPresent();
        if (knownByName(use, name)) return fileByName(name).isPresent();
        var set = ModelCatalog.byName(name);
        if (set.isPresent() && !BY_FILE.contains(use)) return hub.status(set.get()).available();
        return onDisk(name).isPresent();
    }

    /**
     * The catalogue set a name names for use while it isn't wholly on disk, found without files (nothing is fetched),
     * whether or not it would be downloaded here: what the catalogue says of a model before its download is weighed by
     * ({@link LocalRuntime#estimate}). Empty for a name that names no catalogue set, one of a kind the use doesn't
     * take (as {@link #find} refuses it), a use whose models are named by file, or a set wholly on disk.
     */
    public Optional<Found> notDownloaded(String model, Capability use) {
        if (!USES.contains(use)) return Optional.empty();
        return ModelCatalog.byName(canonical(model, use)).filter(m -> fits(m.kind(), use))
                .filter(m -> !hub.status(m).available())
                .map(m -> new Found(key(use, m.id()), m.id(), use, Map.of(), m));
    }

    /**
     * The file of a model known by name (an embedding model, a reranker), if it is downloaded: at the commit its
     * reference pins, where it pins one ({@code bge-m3}), as another commit's file isn't the one a load would fetch, or
     * under another commit as the blob of the sha256 it was given for that reference; else in any snapshot;
     * then, by file name, in the model folders ({@link FornaxHub#find(ModelSet.Part)}), whatever version that file is.
     * The name may be in any case, as {@link #canonical} takes it; empty for a name that isn't one.
     */
    public Optional<Path> fileByName(String name) {
        return sourceByName(name).flatMap(s -> hub.find(new ModelSet.Part("gguf", List.of(s))));
    }

    /**
     * The file of a model known by name, if it is downloaded: what {@link #fileByName} gives, under the name this had
     * when it found only embedding models' files (it finds the reranker's too now).
     *
     * @deprecated use {@link #fileByName}, which this calls; to be removed in a later minor release
     */
    @Deprecated
    public Optional<Path> embeddingFile(String name) {
        return fileByName(name);
    }

    /** The file on the Hub of a model known by name: its reference's, with the sha256 it pins, if any. */
    private Optional<ModelSet.Source> sourceByName(String name) {
        return Optional.ofNullable(byNameKey(name)).map(byName::get).map(this::source);
    }

    /**
     * A model known by name as the set a download of it fetches: its one file, by the name in its own case, of its
     * use's kind ({@code EMBEDDING}, {@code RERANK}).
     */
    private ModelSet byNameSet(String name, String title, ModelSet.Source file) {
        String known = byNameKey(name);
        return ModelSet.of(known, KIND.get(byNameUses.get(known)), title, "llama.cpp",
                new ModelSet.Part("gguf", List.of(file)));
    }

    /** A reference's file on the Hub, with its sha256 if one is given for it. */
    private ModelSet.Source source(String reference) {
        ModelRef r = ModelRef.parse(reference);
        return new ModelSet.Source(r.repo(), r.tag(), r.revision(), sha256.get(reference));
    }

    /**
     * The GGUF a reference names in the cache, which is served without downloads allowed or the server started with it,
     * as a catalogue set already downloaded is (#747): what is put in the cache, by {@code fornax pull} or any other
     * Hugging Face tool, is there to use, and {@link #here} lists it. Found on disk, and served from there, never
     * fetched: a file gone since is refused as not served, not downloaded. Not for a reference on a branch or tag
     * ({@code @main}), whose file only the Hub can name, nor for a file that isn't a GGUF (a whisper.cpp {@code .bin}),
     * which the listing doesn't name either.
     */
    private Optional<Path> inCache(String name) {
        return ModelRef.tryParse(name).filter(r -> !r.onBranch()).flatMap(hub::cached)
                .filter(p -> GgufFiles.isGguf(p.getFileName().toString()));
    }

    /**
     * Whether a name may be served whether or not it is downloaded: downloads are allowed, or this was started with it,
     * or it was downloaded here when asked to ({@link #requested}).
     */
    private boolean servable(String name) {
        if (allowDownloads) return true;
        String c = canonical(name);
        for (String n : configured) if (canonical(n).equalsIgnoreCase(c)) return true;
        for (String n : requested) if (canonical(n).equalsIgnoreCase(c)) return true;
        return false;
    }

    // ---- downloads asked for ----

    /**
     * The set a download of {@code name} fetches, by {@code fornax pull}'s rules: a catalogue alias (its every file),
     * a model known by name (its reference, at the commit and sha256 it pins, if any), a fine-tune of a catalogue set
     * ({@code ltx-2.5-distilled+owner/repo:q8_0}, assembled and checked from its repo if not yet pulled:
     * {@link FornaxHub#set}), or an {@code org/name[@revision][:TAG]} reference, which the Hub resolves to its file (so
     * this may ask the Hub). Never a path or a URL: a download fetches from the Hub into the cache, nowhere else.
     *
     * @throws IllegalArgumentException for a path or a URL, and as {@link FornaxHub#fineTune} refuses a fine-tune (a
     *                                  base no fine-tune can be of, several variants and none named, a misfit)
     * @throws UnknownModelException    for a name that is none of these, as {@link #find} refuses it, or a reference
     *                                  whose repo, revision or file isn't on the Hub
     * @throws IOException              as the Hub fails ({@link HubException} for a gated repo, offline, ...)
     */
    public ModelSet downloadable(String name) throws IOException {
        Objects.requireNonNull(name, "name");
        String n = name.strip();
        var alias = ModelCatalog.byName(n);
        if (alias.isPresent()) return alias.get();
        var pinned = sourceByName(n);
        if (pinned.isPresent()) return byNameSet(n, n, pinned.get());
        if (ModelReferences.isPath(n))
            throw new IllegalArgumentException(n + " is a path: only a catalogue alias or an org/name:TAG reference is downloaded");
        if (FineTuneRef.looksLike(n)) {   // as fornax pull takes one: its + isn't an org/name reference's
            try { return hub.set(n).orElseThrow(); }
            catch (HubException e) {
                if (e.reason() == HubException.Reason.NOT_FOUND) throw new UnknownModelException(n + ": " + e.getMessage(), e);
                throw e;
            }
        }
        var ref = ModelRef.tryParse(n);   // a URL is refused here, with the reference to use instead
        if (ref.isEmpty()) {
            if (n.contains("://")) ModelRef.parse(n);   // throws, saying why (a Hub URL names the reference to use)
            throw new UnknownModelException("no model " + n + " to download: name a catalogue alias or an org/name:TAG reference");
        }
        try { return hub.resolve(ref.get()); }
        catch (HubException e) {
            if (e.reason() == HubException.Reason.NOT_FOUND) throw new UnknownModelException(n + ": " + e.getMessage(), e);
            throw e;
        }
    }

    /**
     * Serves a model downloaded here because a caller asked for it ({@link #downloadable}), as if it had been started
     * with it: requests may name it and it is listed, though downloads aren't allowed. For the life of this: a host
     * that keeps it for its next start is told through {@link LocalRuntime#requested}.
     */
    public void requested(String name) { requested.add(name.strip()); }

    private UnknownModelException notServed(String name, String why) {
        return new UnknownModelException("no model " + name + " here: it " + why + ", and " + wording.serves() + " only serves the "
                + "models it was started with and models already downloaded (catalogue models, and GGUFs in the Hugging Face cache by "
                + "org/name:TAG reference). "
                + wording.howToServe().apply(name, downloadName(name)) + ". "
                + wording.whereListed());
    }

    /**
     * The name {@code fornax pull} downloads a model by: a model known by name by that name where it is the
     * catalogue's set of the same file ({@link LocalRuntime#EMBEDDINGS}, {@link LocalRuntime#RERANKERS}), which pull
     * takes as it takes any alias; by its reference where it isn't (a caller's own, which pull doesn't know); any other
     * model by its name.
     */
    private String downloadName(String name) {
        String ref = byName.get(name);
        if (ref == null) return name;
        boolean catalogue = ref.equals(LocalRuntime.EMBEDDINGS.get(name))
                || ref.equals(LocalRuntime.RERANKERS.get(name));
        return catalogue ? name : ref;
    }

    private Map<String, Path> pull(ModelSet m) {
        try {
            var status = hub.status(m);
            if (status.available()) return status.paths();
            log.accept("downloading " + m.id() + ": " + m.title());
            return hub.pull(m, pulls);
        } catch (IOException e) { throw new UncheckedIOException(m.id() + ": " + e.getMessage(), e); }
    }

    // ---- resolving ----

    /**
     * The model a name names, for use, resolved to its files ({@link Resolved}) without downloading or loading anything,
     * so that a caller can decide on the model itself, however it was named, before either. Refused as {@link #find}
     * refuses the name. A path is resolved to the file it names, and a split GGUF's first file to its later files
     * beside it too ({@link Resolved.File}: by its content hash in the Hub cache, else by its real path); any other name to the files a download of it fetches (a
     * catalogue set's, a model known by name's reference's, or the files a reference's tag picks), each as the disk has
     * it or, for one not downloaded, as the Hub names it now: its commit and hash, asked for as a download asks for them.
     * So only a model not wholly on disk asks the Hub, as {@link #find} would to download it, and never with
     * {@code fetch} false, where a model not on disk is refused as {@link #findDownloaded} refuses it. No SHA-256 is
     * worked out here (it is when {@link Resolved.File#sha256()} is asked for it); only a small file copied into its
     * snapshot where links fail is read, for git's hash of it.
     *
     * @param fetch whether the model may be downloaded when it is found ({@link #find(Resolved)}): false where models
     *              load only when told to, and nothing is downloaded
     * @throws UnknownModelException    as {@link #find} and {@link #findDownloaded} throw it, or for a reference whose
     *                                  repo, revision or file isn't on the Hub
     * @throws IllegalArgumentException as {@link #find} throws it, or for a reference whose file isn't a GGUF (but for
     *                                  transcription)
     * @throws UncheckedIOException     when the Hub or the disk fails
     */
    public Resolved resolve(String model, Capability use, boolean fetch) {
        Found f = find(model, use, false);   // its refusals first, with no network
        if (!fetch && !downloaded(model, use)) findDownloaded(model, use);   // throws, saying it isn't on disk
        String name = canonical(model, use);
        String role = use == Capability.TRANSCRIPTION ? "model" : "gguf";
        if (ModelReferences.isPath(name)) {
            Resolved.File main = onDisk(role, Path.of(name), null);
            List<Resolved.File> files = new java.util.ArrayList<>(List.of(main));
            // the files that load: a split GGUF's later files are found beside the path it is loaded from, by that
            // path's name (whatever the name given, or a link, says), as the engine finds them
            Path loaded = main.onDisk().orElseThrow();
            String loadedName = String.valueOf(loaded.getFileName());
            List<String> parts = GgufFiles.allParts(List.of(loadedName));
            if (parts.get(0).equals(loadedName))
                for (String later : parts.subList(1, parts.size())) {
                    Resolved.File part = onDisk(later, loaded.resolveSibling(later), null);
                    files.add(part.as(part.path().orElse(later)));   // in the role its reference gives it
                }
            return new Resolved(model, use, files, f, null, true);
        }
        if (!fetch && !f.files().isEmpty() && filesOnDisk(f).isEmpty())   // found before, gone since: not resolved to a download
            throw notOnDisk(f.id(), downloadName(f.id()));
        ModelSet set;
        if (f.set() != null) set = f.set();
        else if (knownByName(use, f.id())) set = byNameSet(f.id(), byName.get(f.id()), sourceByName(f.id()).orElseThrow());
        else {
            try { set = hub.resolve(ModelRef.parse(f.id())); }   // the cache's, else the Hub's list, as a fetch has it
            catch (IOException e) { throw hubFailure(f.id(), e); }
        }
        List<Resolved.File> files = resolveFiles(set, f.id(), false);
        if (f.set() == null && use == Capability.TRANSCRIPTION && files.get(0).role().equals("gguf")) {
            files = new java.util.ArrayList<>(files);   // in the role finding it, or its path, gives it
            files.set(0, files.get(0).as("model"));
        }
        if (f.set() == null && use != Capability.TRANSCRIPTION && !files.get(0).role().equals("gguf"))
            throw new IllegalArgumentException(f.id() + " isn't a GGUF model (it names "
                    + files.stream().map(Resolved.File::role).toList() + ")");
        return new Resolved(model, use, files, f, set, false);
    }

    /**
     * The files a download of {@code set} fetches ({@link LocalRuntime#download}), resolved as {@link #resolve} resolves
     * a model's, for {@code use}: what a {@link Gate} decides a download, or its cancel, on. Never found: a download
     * isn't a call.
     *
     * @throws UncheckedIOException when the Hub or the disk fails
     */
    Resolved resolveDownload(ModelSet set, Capability use) { return resolveDownload(set, use, false); }

    /**
     * {@link #resolveDownload}; {@code fromPins}: a file the catalogue pins to a commit and SHA-256 that isn't in the
     * cache is resolved from that pin alone, never asking the Hub ({@link FornaxHub#planFromPins}), as what decides
     * without fetching needs: an import ({@link LocalRuntime#importModel}), which places only the pinned bytes, so the
     * gate decides it on an offline machine as on one online, and a cancel ({@link LocalRuntime#cancel}).
     *
     * @throws UncheckedIOException when the Hub (for a file not pinned) or the disk fails
     */
    Resolved resolveDownload(ModelSet set, Capability use, boolean fromPins) {
        return new Resolved(set.id(), use, resolveFiles(set, set.id(), fromPins), null, set, false);
    }

    /**
     * The files a download of {@code set} would fetch, resolved from the disk and the catalogue alone, asking the Hub
     * nothing: each part on disk as it is there, each other part as its source pins it (its commit and SHA-256, which a
     * download is checked against, so it is the file a download would fetch). What a {@link Gate} decides an estimate
     * of a catalogue model not downloaded on ({@link LocalRuntime#estimate}), which mustn't touch the network. Empty
     * for a set with a part not on disk that its source doesn't pin.
     *
     * @throws UncheckedIOException when the disk fails
     */
    Optional<Resolved> resolvePinned(ModelSet set, Capability use) {
        List<Resolved.File> out = new java.util.ArrayList<>();
        for (var p : hub.status(set).parts()) {
            String role = p.part().role();
            if (p.state() == org.fornax4j.hub.ModelStatus.State.PRESENT) { out.add(onDisk(role, p.path(), p.part())); continue; }
            ModelSet.Source s = p.part().primary();
            if (!s.pinned()) return Optional.empty();
            out.add(Resolved.File.hub(role, s.repo(), s.revision(), s.file(), Resolved.By.SHA256, s.sha256(), null, hashes));
        }
        return Optional.of(new Resolved(set.id(), use, out, null, set, false));
    }

    /**
     * A file on disk, in {@code role}, resolved as {@link #resolve} resolves a path's ({@link Resolved.File}: by its
     * content hash in the Hub cache, else by its real path), as a file run beside a model: what a {@link Gate} decides a
     * file put in place of a model's own ({@link Found#withFile}) on.
     */
    Resolved resolveFile(String role, Path file) {
        return new Resolved(file.toString(), null, List.of(onDisk(role, file, null)), null, null, true);
    }

    /**
     * The files of the optional group {@code group} of the catalogue set {@code id} names ({@link ModelSet#group}: an
     * image set's prompt upsampler), resolved from the disk alone as {@link #resolve} resolves a model's, as files run
     * beside a model: what a {@link Gate} decides them on ({@link LocalRuntime#groupForCall}). Never downloaded.
     *
     * @throws IllegalArgumentException for an id that is no catalogue set, or a set without the group
     * @throws UnknownModelException    for a group not all on disk
     * @throws UncheckedIOException     when the disk fails
     */
    Resolved resolveGroup(String id, String group) {
        ModelSet set = ModelCatalog.byName(id).orElseThrow(() -> new IllegalArgumentException(id + " is no catalogue set"))
                .group(group);
        if (!hub.status(set).available())
            throw new UnknownModelException(set.id() + " isn't all on disk here, and is never downloaded for a call");
        Resolved r = new Resolved(set.id(), null, resolveFiles(set, set.id(), false), null, set, false);
        requireOnDisk(r);
        return r;
    }

    /**
     * The files of a catalogue set that an engine runs beside a model ({@link #companion}), resolved as
     * {@link #resolve} resolves a model: refused as {@link #companion} refuses it, and found with
     * {@link #files(Resolved)}.
     *
     * @throws UnknownModelException as {@link #companion} throws it
     * @throws IllegalStateException for an id the catalogue hasn't, or a set of another kind
     * @throws UncheckedIOException  when the Hub or the disk fails
     */
    public Resolved resolveCompanion(String id, Kind kind, boolean fetch) {
        ModelSet m = ModelCatalog.byName(id).filter(s -> s.kind() == kind)
                .orElseThrow(() -> new IllegalStateException("the catalogue has no " + kind + " set " + id));
        if (!hub.status(m).available()) {
            if (!servable(m.id())) throw notServed(m.id(), "isn't downloaded");
            if (!fetch) throw notOnDisk(m.id(), m.id());
        }
        return new Resolved(m.id(), null, resolveFiles(m, m.id(), false), null, m, false);
    }

    /**
     * The model resolved ({@link #resolve}), found with the files it was resolved to: those on disk as they were
     * resolved, and those that weren't downloaded now ({@link #files(Resolved)}), checked against what was resolved. No
     * name is looked up again, so the files found are the files resolved. Its id and its key in the pool are those
     * {@link #find} gives the name it was resolved from: the pool keys a model by name, so two equal values resolved
     * from two names are two entries in it, and a value resolved at a new commit leases what is loaded under its name
     * at an older one (a runtime with a {@link Gate} keys it by what it resolved to instead:
     * {@link LocalRuntime#forCall(Resolved)}). A path's file is its real path (a split GGUF's first file by its name, beside its later files),
     * and a reference downloaded now is refused, as {@link #find} refuses one, when its header says it is no model for
     * the use.
     *
     * @throws IllegalArgumentException for files resolved beside a model ({@link #resolveCompanion}), and as
     *                                  {@link #find} refuses a reference downloaded now
     * @throws UncheckedIOException     as {@link #files(Resolved)} throws it
     */
    public Found find(Resolved r) {
        Found base = r.found();
        if (base == null) throw new IllegalArgumentException(r.name() + " was resolved as files beside a model, not as one");
        Capability use = base.use();
        boolean downloads = !r.onDisk();
        Map<String, Path> files = files(r);
        if (base.set() == null && downloads && use != Capability.TRANSCRIPTION) {   // here just now, so its header is here to read
            Capability actual = reread(base.id(), files.get(r.files().get(0).role()));
            checkNoUse(base.id());
            checkExclusive(base.id(), use, actual);
        }
        Found f = found(base, r, files);
        found.putIfAbsent(base.key(), f);
        return f;
    }

    /**
     * The model resolved, wholly on disk, with the files it was resolved to, as {@link #find(Resolved)} finds it but not
     * kept, as {@link #onDiskWithFiles} isn't: for what its files say of it to be read.
     */
    Found foundOnDisk(Resolved r) {
        if (r.found() == null) throw new IllegalArgumentException(r.name() + " was resolved as files beside a model, not as one");
        requireOnDisk(r);
        return found(r.found(), r, files(r));
    }

    /** The model {@code base} names, with {@code files}, those {@code r} was resolved to. */
    private static Found found(Found base, Resolved r, Map<String, Path> files) {
        Capability use = base.use();
        if (base.set() != null) return new Found(base.key(), base.id(), use, files, base.set());
        Path main = files.get(r.files().get(0).role());
        return new Found(base.key(), base.id(), use, Map.of(use == Capability.TRANSCRIPTION ? "model" : "gguf", main), null);
    }

    /**
     * The files resolved ({@link #resolve}, {@link #resolveCompanion}), by role: those on disk as they were resolved;
     * the others downloaded now, at the commit they were resolved at, and checked against the hash they were resolved
     * with before they are given: the Hub must name that hash for the file still, and the download must have it
     * ({@link FornaxHub#pull}). A file found in their place that has another hash (one put in a model folder
     * meanwhile) is refused, never given. A file the Hub keeps in git, downloaded here, is read once more (it is small)
     * so that its bytes, not only its blob's name, have the git hash it was resolved with, as
     * {@link Resolved.File#sha256()} checks it. Files on disk when resolved are given as they are, read for nothing:
     * their {@link Resolved.File#contentId()} reads and checks them when asked.
     *
     * @throws UnknownModelException for a file no longer on the Hub
     * @throws UncheckedIOException  when the Hub or the disk fails, or a file doesn't match what was resolved (a
     *                               {@link HubException} of {@link HubException.Reason#CHECKSUM_MISMATCH}, as its cause)
     */
    public Map<String, Path> files(Resolved r) {
        Map<String, Path> out = new LinkedHashMap<>();
        Map<String, Resolved.File> missing = new LinkedHashMap<>();
        for (Resolved.File f : r.files()) {
            out.put(f.role(), f.onDisk().orElse(null));
            if (f.onDisk().isEmpty()) missing.put(f.role(), f);
        }
        if (missing.isEmpty()) return Collections.unmodifiableMap(out);
        List<ModelSet.Part> parts = missing.values().stream().map(LocalModels::pinned).toList();
        ModelSet pinned = new ModelSet(r.name(), r.set() == null ? null : r.set().kind(), r.name(), "files", parts, null,
                false, List.of());
        log.accept("downloading " + r.name());
        Map<String, Path> got;
        try { got = hub.pull(pinned, pulls); }
        catch (IOException e) { throw hubFailure(r.name(), e); }
        for (var e : missing.entrySet()) {
            Resolved.File want = e.getValue();
            Path file = got.get(e.getKey());
            Resolved.File have = onDisk(e.getKey(), file, null);
            if (!have.id().equals(want.id()) && !want.id().equals(contentId(have, want.by())))
                throw new UncheckedIOException(new HubException(HubException.Reason.CHECKSUM_MISMATCH,
                    want.named(), r.name() + ": " + file + " isn't the file " + want.id() + " was resolved to"));
            if (have.by() == Resolved.By.GIT_SHA1) have.sha256();   // its bytes, not only its blob's name
            out.put(e.getKey(), file);
        }
        return Collections.unmodifiableMap(out);
    }

    /** A file resolved, as a part to download at the commit it was resolved at, checked against the hash it was resolved with. */
    private static ModelSet.Part pinned(Resolved.File f) {
        return new ModelSet.Part(f.role(), List.of(
                new ModelSet.Source(f.named(), f.path().orElseThrow(), f.commit().orElseThrow(), f.knownSha256())));
    }

    /**
     * The set a download resolved ({@link #resolveDownload}) fetches, with each file of it the Hub names at a commit
     * pinned to that commit and hash ({@link #files(Resolved)} pins them alike): a branch or tag that moves after it was
     * resolved isn't followed, and a file the Hub then gives with another hash is refused, never downloaded.
     */
    ModelSet pinned(Resolved r) {
        ModelSet set = r.set();
        Map<String, Resolved.File> byRole = new java.util.HashMap<>();
        r.files().forEach(f -> byRole.put(f.role(), f));
        List<ModelSet.Part> parts = set.parts().stream().map(p -> {
            Resolved.File f = byRole.get(p.role());
            return f == null || f.named() == null || f.path().isEmpty() || f.commit().isEmpty() ? p : pinned(f);
        }).toList();
        return new ModelSet(set.id(), set.kind(), set.title(), set.engine(), parts, set.license(), set.gated(),
                set.aliases(), set.capabilities(), set.optional(), set.fineTune(), set.chatDefaults());
    }

    /**
     * Refuses what was resolved when a file of it isn't on disk, as {@link #findDownloaded} refuses a model that isn't
     * downloaded: where nothing is downloaded, finding it must not download it.
     *
     * @throws UnknownModelException for files not all on disk, saying how to download them
     */
    void requireOnDisk(Resolved r) {
        if (r.onDisk()) return;
        String id = r.found() == null ? r.name() : r.found().id();
        throw notOnDisk(id, r.found() == null ? id : downloadName(id));
    }

    /**
     * Each file of a set, as {@link FornaxHub#plan} has it: as it is on disk, or as the Hub names it now (a request
     * each, for a file not on disk, as a pull makes them); {@code fromPins}, a pinned file not on disk as its pin
     * names it, without a request ({@link FornaxHub#planFromPins}).
     */
    private List<Resolved.File> resolveFiles(ModelSet set, String name, boolean fromPins) {
        PullPlan plan;
        try { plan = fromPins ? hub.planFromPins(set) : hub.plan(set); }
        catch (IOException e) { throw hubFailure(name, e); }
        List<Resolved.File> out = new java.util.ArrayList<>();
        for (PullPlan.Item i : plan.items()) {
            String role = i.part().role();
            if (!i.needed()) { out.add(onDisk(role, i.present(), i.part())); continue; }
            // an LFS file's etag is its SHA-256; a git file's is git's own hash of it
            out.add(Resolved.File.hub(role, i.source().repo(), i.commit(), i.source().file(),
                    Resolved.isSha256(i.etag()) ? Resolved.By.SHA256 : Resolved.By.GIT_SHA1, i.etag(), null, hashes));
        }
        return out;
    }

    /**
     * A file on disk, known by what it holds where the Hub cache says so without reading it: a blob of the cache (under
     * its real root) is named for its hash, a SHA-256 or, for a file the Hub keeps in git, git's (whose bytes are checked
     * against that name when its SHA-256 is first asked for, {@link Resolved.File#sha256()}). A copy in a snapshot,
     * where links fail, is known by git's hash when it is small enough to be a git file and the cache has its blob by
     * that hash (a pull keeps it; a tool that moves the blob into the snapshot leaves none, and such a copy is known by
     * its SHA-256); else by its SHA-256, worked out when asked. Any other file is known by its real path. Where it came
     * from is the snapshot entry it is, when it is one: its repo, its commit (a file of {@code part} pinned to a commit,
     * found as its pinned blob in another snapshot, is at the commit pinned) and its path there.
     *
     * <p>A blob's name is taken as its hash without reading it. That holds for a blob Fornax4j's own download wrote,
     * which checked its bytes against the name; a blob written into the cache by another tool, or a git-kept file whose
     * download didn't know its size, is taken by its name all the same, so whoever can write the cache as the server's
     * OS user is trusted for what it holds.
     *
     * @throws UncheckedIOException when the file isn't there, or isn't a regular file
     */
    private Resolved.File onDisk(String role, Path file, ModelSet.Part part) {
        Path real, entry, root;
        try {
            real = FileHashes.regularFile(file);
            Path parent = file.toAbsolutePath().getParent();
            entry = parent == null ? real : parent.toRealPath().resolve(file.getFileName());   // the link named, not its blob
        } catch (IOException e) { throw new UncheckedIOException(file + ": " + e.getMessage(), e); }
        try { root = hub.cacheRoot().toRealPath(); }
        catch (IOException e) { return Resolved.File.local(role, real, hashes); }   // no cache: not of it
        // a path at its real path, as found by it, but a split GGUF's file by its name, which finds its later files
        // beside it (a link to its blob in the cache isn't); a set's file as the set has it
        Path at = part != null ? file : GgufFiles.allParts(List.of(String.valueOf(entry.getFileName()))).size() > 1
                && !real.getFileName().equals(entry.getFileName()) ? entry : real;
        String repo = null, commit = null, inRepo = null;
        Path rel = entry.startsWith(root) ? root.relativize(entry) : null;
        String dir = rel == null ? "" : rel.getName(0).toString();
        int split = dir.indexOf("--", "models--".length());
        if (rel != null && rel.getNameCount() >= 4 && dir.startsWith("models--") && split > 0
                && rel.getName(1).toString().equals("snapshots") && Resolved.isGitSha1(rel.getName(2).toString())) {
            repo = dir.substring("models--".length(), split) + "/" + dir.substring(split + 2);
            commit = rel.getName(2).toString();
            inRepo = rel.subpath(3, rel.getNameCount()).toString().replace(java.io.File.separatorChar, '/');
            for (ModelSet.Source s : part == null ? List.<ModelSet.Source>of() : part.sources())
                if (s.pinned() && s.repo().equalsIgnoreCase(repo) && s.file().equals(inRepo)) commit = s.revision();
        }
        String blob = FileHashes.blobName(real, root).orElse("");
        if (Resolved.isSha256(blob) || Resolved.isGitSha1(blob))
            return Resolved.File.hub(role, repo, commit, inRepo, blob.length() == 64 ? Resolved.By.SHA256
                    : Resolved.By.GIT_SHA1, blob, at, hashes);
        if (repo == null || !real.equals(entry)) return Resolved.File.local(role, real, hashes);
        String git = gitCopy(real, root.resolve(dir).resolve("blobs"));   // a copy in its snapshot
        return Resolved.File.hub(role, repo, commit, inRepo, git != null ? Resolved.By.GIT_SHA1 : Resolved.By.SHA256,
                git, at, hashes);
    }

    /**
     * The id a file outside the Hub cache would have as a file of the Hub known {@code by} its content hash, read from
     * it now: a file found in a model folder in place of a download is the file resolved when its bytes are. Null for
     * none: a file of the cache, one too large to be a git file, or {@code by} a path.
     */
    private static String contentId(Resolved.File have, Resolved.By by) {
        if (have.by() != Resolved.By.PATH) return null;
        Path file = have.onDisk().orElseThrow();
        try {
            return switch (by) {
                case SHA256 -> "sha256:" + have.sha256().orElseThrow();
                case GIT_SHA1 -> Files.size(file) > Resolved.GIT_FILE_MAX ? null : "git-sha1:" + FileHashes.gitSha1(file);
                case PATH -> null;
            };
        } catch (IOException e) { throw new UncheckedIOException(file + ": " + e.getMessage(), e); }
    }

    /** Git's hash of a copy, when it is small enough to be a file the Hub keeps in git and {@code blobs} has it; else null. */
    private static String gitCopy(Path copy, Path blobs) {
        try {
            if (Files.size(copy) > Resolved.GIT_FILE_MAX) return null;
            String sha1 = FileHashes.gitSha1(copy);
            return Files.isRegularFile(blobs.resolve(sha1)) ? sha1 : null;
        } catch (IOException e) { throw new UncheckedIOException(copy + ": " + e.getMessage(), e); }
    }

    /** The Hub's or the disk's failure for a name, as {@link #locate} throws it. */
    private static RuntimeException hubFailure(String name, IOException e) {
        if (e instanceof HubException h && h.reason() == HubException.Reason.NOT_FOUND)
            return new UnknownModelException(name + ": " + e.getMessage(), e);
        return new UncheckedIOException(name + ": " + e.getMessage(), e);
    }

    /** The hashes {@link Resolved.File#sha256()} works out, for tests that nothing more is hashed. */
    FileHashes hashes() { return hashes; }

    // ---- what is here ----

    /** A model {@link #here} lists: its name, what it is found for, its traits for that ({@link #traits}), and whether it is loaded now. */
    public record Here(String id, Capability use, Set<Capability> traits, boolean loaded) {}

    /**
     * The models here for these uses, each once: those loaded now or loading, then the catalogue's downloaded models of the
     * kinds these uses take (none of a kind no use takes, such as detection's; its embedding and reranker sets are
     * listed as the models known by name, which they are), then the models known by name (embedding models, rerankers)
     * that are downloaded, then those downloaded because a caller asked ({@link #requested(String)}), then every other
     * GGUF model in the hub's cache that runs by reference, by that reference ({@link CachedGgufs}: pulled with
     * {@code fornax pull org/name:TAG} or by any other Hugging Face tool, #747), unless a model listed before it is the
     * same file by another name (a reference by its quant, {@code org/name:Q4_K_M}, a pool's or a caller's). The
     * server's {@code /v1/models} and the in-process providers' {@code Fornax.models()} list these, so the two list the
     * same models; each adds its own (the server, the models it was started with).
     */
    public List<Here> here(Set<Capability> uses) { return here(uses, null); }

    /**
     * {@link #here(Set)}, a chat model's traits with what its template can do, read by {@code template} from its GGUF
     * ({@link #template}), or as the catalogue declares them ({@link #traits(String, Capability, ModelSet, Function)});
     * null for an engine that reads no templates: an in-process provider's listing, which gives each model's traits as
     * they are.
     */
    public List<Here> here(Set<Capability> uses, Function<Path, Set<Capability>> template) {
        Map<String, Here> out = new LinkedHashMap<>();
        for (var e : pool.entries()) {
            if (!e.loaded() && !e.loading()) continue;   // a load under way is listed too, as loading
            if (e.key().contains(VARIANT)) continue;   // a model with another file in place of its own: no name to list
            int colon = e.key().indexOf(':');
            Capability use = Capability.valueOf(e.key().substring(0, colon));
            String id = e.key().substring(colon + 1);
            // the pool may be shared with another LocalModels: the catalogue's set, not this one's finds
            if (uses.contains(use))
                out.putIfAbsent(id, new Here(id, use, traits(id, use, ModelCatalog.byName(id).orElse(null), template),
                        e.loaded()));
        }
        for (ModelSet m : ModelCatalog.withSaved()) {   // a fine-tune a pull kept, by its reference, beside its base
            if (out.containsKey(m.id())) continue;
            Capability use = use(m.id(), Optional.empty());
            if (uses.contains(use) && fits(m.kind(), use) && hub.status(m).available())
                out.put(m.id(), new Here(m.id(), use, traits(m.id(), use, m, template), false));
        }
        for (String name : byName.keySet()) {
            Capability use = byNameUses.get(name);
            if (uses.contains(use) && !out.containsKey(name) && fileByName(name).isPresent())
                out.put(name, new Here(name, use, traits(use, null), false));
        }
        for (String name : requested) {   // downloaded when asked (a reference among them): served, so listed
            Capability use = use(name);
            if (noUse.containsKey(name)) continue;   // no use to list it for: an encoder, an image model's file, ...
            String id = canonical(name, use);
            if (uses.contains(use) && !out.containsKey(id))
                out.put(id, new Here(id, use, traits(id, use, ModelCatalog.byName(id).orElse(null), template), false));
        }
        Set<Path> listedFiles = null;   // read only if the cache has a model to list
        for (CachedGgufs.Listed c : cached.scan()) {
            String id = c.reference();
            if (!uses.contains(c.use()) || out.containsKey(id)) continue;
            if (listedFiles == null) listedFiles = files(out.values());
            if (!listedFiles.add(c.file())) continue;   // listed already, by another name
            // as the scan read its header now, which a request for it then needn't read again
            read.put(id, c.use());
            noUse.remove(id);
            out.put(id, new Here(id, c.use(), traits(id, c.use(), null, template), false));
        }
        return List.copyOf(out.values());
    }

    /**
     * The files of these models that are on disk as one GGUF ({@link #gguf}), as the disk has them
     * ({@link CachedGgufs#real}): what a model in the cache is compared with, so the same file isn't listed twice. Not
     * a catalogue set's, whose files the cache's listing leaves out already.
     */
    private Set<Path> files(java.util.Collection<Here> listed) {
        Set<Path> out = new java.util.HashSet<>();
        for (Here h : listed) {
            if (ModelCatalog.byName(h.id()).isPresent()) continue;
            try { onDiskGguf(h.id(), h.use()).map(CachedGgufs::real).ifPresent(out::add); }
            catch (RuntimeException e) { /* nothing to compare: its name is its own */ }
        }
        return out;
    }

    /**
     * A model's traits for a use, from its catalogue set (null for a file or reference): a vision model's chat takes
     * images too, and a set of a kind the use doesn't take (a song model named for chat) has none, as nothing can be
     * asked of it. An image set that takes reference images ({@link ModelCatalog#takesRefImages}) edits them too
     * ({@link Capability#IMAGE_EDIT}), and one that needs one to edit ({@link ModelCatalog#needsRefImage}) has only
     * that: it draws nothing from a prompt alone. A transcription model whisper.cpp runs times its words
     * ({@link Capability#WORD_TIMES}) and takes a language ({@link Capability#LANGUAGE}): a whisper.cpp file (the only
     * transcription model by file or reference) or a set that isn't {@link #textOnly}, as the catalogue declares for
     * its own. A text-only set takes a language where the catalogue declares it does, as only the engine's recogniser
     * knows (LFM3-Audio's prompt names one; Qwen3-ASR detects it itself). One mapping, so a model has the same traits
     * in-process as on a server.
     */
    public static Set<Capability> traits(Capability use, ModelSet set) {
        if (use == Capability.TRANSCRIPTION && (set == null || set.kind() == Kind.TRANSCRIPTION && !textOnly(set)))
            return Collections.unmodifiableSet(
                    EnumSet.of(Capability.TRANSCRIPTION, Capability.WORD_TIMES, Capability.LANGUAGE));
        if (use == Capability.TRANSCRIPTION && textOnly(set)
                && ModelCatalog.declared(set).contains(Capability.LANGUAGE))
            return Collections.unmodifiableSet(EnumSet.of(Capability.TRANSCRIPTION, Capability.LANGUAGE));
        if (set == null || BY_FILE.contains(use)) return Collections.unmodifiableSet(EnumSet.of(use));
        if (use == Capability.IMAGE && ModelCatalog.needsRefImage(set)) return Set.of(Capability.IMAGE_EDIT);
        if (use == Capability.IMAGE && ModelCatalog.takesRefImages(set))
            return Collections.unmodifiableSet(EnumSet.of(Capability.IMAGE, Capability.IMAGE_EDIT));
        if (use == Capability.CHAT && set.kind() == Kind.VISION)
            return Collections.unmodifiableSet(EnumSet.of(Capability.CHAT, Capability.VISION));
        return fits(set.kind(), use) ? Collections.unmodifiableSet(EnumSet.of(use)) : Set.of();
    }

    /**
     * A model's kind, as a Fornax4j Server's {@code GET /v1/models} says it and fornax-api's {@code ModelInfo.kind}
     * gives it: {@code embedding} or {@code rerank} by its use, else its catalogue set's kind ({@code chat},
     * {@code vision}, {@code image}, {@code song}, ...), else its use's name, lowercase. One mapping, so a model has the
     * same kind in-process as on a server.
     */
    public static String kind(String name, Capability use) {
        if (use == Capability.EMBEDDING) return "embedding";
        if (use == Capability.RERANK) return "rerank";
        return ModelCatalog.byName(name).map(s -> s.kind().name().toLowerCase(Locale.ROOT))
                .orElse(use.name().toLowerCase(Locale.ROOT));
    }

    /**
     * {@link #traits(Capability, ModelSet, Set, boolean)} for an engine that reads chat templates, as llama.cpp does.
     */
    public static Set<Capability> traits(Capability use, ModelSet set, Set<Capability> template) {
        return traits(use, set, template, true);
    }

    /**
     * {@link #traits(Capability, ModelSet)}, with what a chat model's template can do ({@code TOOLS},
     * {@code GENERIC_TOOLS}, {@code THINKING}), which only the language engine can read from its GGUF
     * ({@code JsonChat.templateTraits}). Added only for chat, only to a model something can be asked of (an embedding
     * model's GGUF may have a template too, and a set of a kind chat doesn't take has no traits at all), and only where
     * the engine reads templates ({@code readsTemplates}): jitllm calls no tools and doesn't think, whatever the
     * template says. There, a catalogue set's chat traits are what the catalogue declares for it
     * ({@link #declares}), whether its GGUF is on disk or not, so they are known before a download and include what no
     * file says ({@code OCR}, {@code TRANSLATION}, {@code AUDIO_INPUT}); any other model's are llama.cpp's reading of
     * its template, what it accepts. Both the server's {@code /v1/models} and the in-process providers come here, so
     * neither lists a trait the other doesn't.
     *
     * <p>Such a chat model decides too ({@link Capability#DECIDE}): the engine that reads templates as llama.cpp does is
     * llama.cpp, which scores a label as any chat model's answer, so it is no trait of the model or its catalogue
     * entry, and is added here rather than declared for each set. jitllm, which reads none, doesn't decide.
     */
    public static Set<Capability> traits(Capability use, ModelSet set, Set<Capability> template, boolean readsTemplates) {
        Set<Capability> traits = traits(use, set);
        if (use != Capability.CHAT || traits.isEmpty() || !readsTemplates) return traits;
        EnumSet<Capability> t = EnumSet.copyOf(declares(use, set) ? ModelCatalog.declared(set) : traits);
        if (!declares(use, set)) t.addAll(template);
        t.add(Capability.DECIDE);   // llama.cpp scores any chat model's answers: see the Javadoc
        return Collections.unmodifiableSet(t);
    }

    /**
     * Whether a chat model's traits are the catalogue's ({@link ModelCatalog#declared}) rather than read from its
     * template: a catalogue set's, for chat. Its template is then never read, but in a test that keeps the two equal.
     */
    public static boolean declares(Capability use, ModelSet set) {
        return use == Capability.CHAT && set != null && !ModelCatalog.declared(set).isEmpty();
    }

    /**
     * A model's traits for a use, with its template's ({@link #template}, read by {@code template}; null for an engine
     * that reads none) once its GGUF is on disk, or the catalogue's ({@link #declares}), without reading it: what
     * {@link #here} lists, and what the server's {@code /v1/models} gives for the models it was started with too, so
     * the two agree.
     */
    public Set<Capability> traits(String id, Capability use, ModelSet set, Function<Path, Set<Capability>> template) {
        if (template == null) return traits(use, set, Set.of(), false);
        if (declares(use, set)) return traits(use, set, Set.of(), true);
        return traits(use, set, template(id, use, template).orElse(Set.of()), true);
    }

    /**
     * What the chat template of a model's GGUF can do, read by {@code read} (the language engine's
     * {@code templateTraits}); none for any use but chat, or where {@code read} is null (an engine that reads none). Empty while a chat model's GGUF isn't on disk (it is downloaded
     * by its first call): its template can't be read until then, so a caller that keeps the traits asks again later.
     */
    public Optional<Set<Capability>> template(String id, Capability use, Function<Path, Set<Capability>> read) {
        if (use != Capability.CHAT || read == null) return Optional.of(Set.of());
        return gguf(id, use).map(read);
    }

    /**
     * The model's GGUF, if it is on disk: a path, a model found for a request, a model known by name, or a cached
     * catalogue or Hub file. Nothing is fetched. Given for its header to be read: with a {@link Gate}, the file INFO is
     * decided on first ({@link #readable}), and empty for a model it can't resolve.
     */
    public Optional<Path> gguf(String id, Capability use) {
        var read = readable;
        return read == null ? onDiskGguf(id, use) : read.apply(id, use);
    }

    /** {@link #gguf}, read from nothing: where the file is, for a listing to compare. */
    Optional<Path> onDiskGguf(String id, Capability use) {
        if (ModelReferences.isPath(id)) return onDisk(id);
        String name = canonical(id, use);
        Found f = found(use, name).orElse(null);
        if (f != null && f.files().containsKey("gguf")) return Optional.of(f.file("gguf"));
        if (knownByName(use, name)) return fileByName(name);
        var set = ModelCatalog.byName(name);
        if (set.isPresent())
            return set.get().parts().stream().filter(p -> p.role().equals("gguf")).findFirst().flatMap(hub::find);
        return onDisk(name);
    }

    /**
     * What changes when a file does (its size and modification time), for a cache of what was read from it, so a file
     * replaced while the process runs is read again; empty when it can't be read, which a cache doesn't keep.
     */
    public static String stamp(Path p) {
        try { return Files.size(p) + ":" + Files.getLastModifiedTime(p).toMillis(); }
        catch (IOException e) { return ""; }
    }

    // ---- leasing ----

    /**
     * The model, from the pool: loaded with {@code loader} now unless it already is, logging "loading ...". Its size in
     * the pool's budget is {@link #sizeBytes}: its files' and {@code extraBytes}, what loading it takes besides (a
     * language model's KV cache for its slots, a song set's working memory), which only the engine module can work out.
     *
     * @param slots requests it takes at once ({@link ModelPool#acquire(String, long, int, Supplier)})
     * @throws UncheckedIOException when the files can't be sized or the loader fails reading them; the latter's message
     *                              starts with the model's id
     */
    public <M extends AutoCloseable> ModelPool.Lease<M> lease(Found f, long extraBytes, int slots, Function<Found, M> loader) {
        return lease(f, extraBytes, slots, ModelPool.Admission.ON_DEMAND, loader);
    }

    /**
     * {@link #lease(Found, long, int, Function)}, loaded as {@code admission} allows:
     * {@link ModelPool.Admission#EXISTING} for a call where models load only when told to, which loads nothing.
     *
     * @throws NoRoomException as {@link ModelPool#acquire(String, long, int, ModelPool.Admission, Supplier)} throws it
     */
    public <M extends AutoCloseable> ModelPool.Lease<M> lease(Found f, long extraBytes, int slots,
                                                              ModelPool.Admission admission, Function<Found, M> loader) {
        return lease(f, extraBytes, slots, admission, null, false, null, null, loader);
    }

    /**
     * {@link #lease(Found, long, int, ModelPool.Admission, Function)}, loaded as {@code variant} if this loads it, and
     * with {@code mustMatch} refused for a model loaded, or loading, as another
     * ({@link ModelPool#acquire(String, long, int, ModelPool.Admission, Object, boolean, Supplier)}), telling
     * {@code waiting} (null for no one) if it waits its turn for a model in use
     * ({@link ModelPool#acquire(String, long, int, ModelPool.Admission, Object, boolean, Runnable, Supplier)}), and
     * {@code loading} (null for no one) as its load begins, with what was unloaded for it ({@link ModelPool.Loading}).
     *
     * @throws VariantMismatchException with {@code mustMatch}, for a model loaded as another variant
     */
    <M extends AutoCloseable> ModelPool.Lease<M> lease(Found f, long extraBytes, int slots,
                                                       ModelPool.Admission admission, Object variant, boolean mustMatch,
                                                       Runnable waiting, Consumer<? super ModelPool.Loading> loading,
                                                       Function<Found, M> loader) {
        f = admit.apply(f);
        leasing.accept(f);
        long size = sizeBytes(f, extraBytes);
        try {
            return pool.acquire(f.key(), size, slots, admission, variant, mustMatch, waiting, loading, logged(f, loader));
        }
        catch (UncheckedIOException e) { throw named(f, e); }
    }

    /**
     * Pins the model ({@link ModelPool#pin}), loading it first unless it is loaded (making room as a lease does), sized
     * and logged as {@link #lease(Found, long, int, Function)} sizes and logs it.
     *
     * @throws NoRoomException as {@link ModelPool#pin} throws it: it doesn't fit even with the idle unpinned models
     *                         unloaded, or would take the pinned models over the pin cap
     */
    public <M extends AutoCloseable> void pin(Found f, long extraBytes, int slots, Function<Found, M> loader) {
        pin(f, extraBytes, slots, null, false, null, loader);
    }

    /**
     * {@link #pin(Found, long, int, Function)}, loaded as {@code variant} if this loads it, and with {@code mustMatch}
     * not pinning a model loaded, or loading, as another ({@link ModelPool#pin(String, long, int, Object, boolean,
     * Supplier)}), telling {@code loading} (null for no one) as its load begins, if it loads it.
     *
     * @throws VariantMismatchException with {@code mustMatch}, for a model loaded as another variant
     */
    <M extends AutoCloseable> void pin(Found f, long extraBytes, int slots, Object variant, boolean mustMatch,
                                       Consumer<? super ModelPool.Loading> loading, Function<Found, M> loader) {
        f = admit.apply(f);
        leasing.accept(f);
        long size = sizeBytes(f, extraBytes);
        try { pool.pin(f.key(), size, slots, variant, mustMatch, loading, logged(f, loader)); }
        catch (UncheckedIOException e) { throw named(f, e); }
    }

    /**
     * What loading the model claims of the pool's budget: its files ({@link #diskBytes}) and {@code extraBytes}. The one
     * sum {@link #lease} and {@link #pin} size a model by, and the listings' {@code size_bytes} too
     * ({@link LocalRuntime#sizes}), so that what a client is told a model takes is what a load or a refusal says.
     *
     * @throws UncheckedIOException when a file can't be sized (it is gone)
     */
    public static long sizeBytes(Found f, long extraBytes) { return diskBytes(f) + extraBytes; }

    /**
     * The bytes of the model's files on disk ({@link ModelPool#sizeOf}): a stat each, so cheap enough for every listing.
     *
     * @throws UncheckedIOException when a file can't be sized (it is gone)
     */
    public static long diskBytes(Found f) { return ModelPool.sizeOf(f.files().values().toArray(Path[]::new)); }

    private <M extends AutoCloseable> Supplier<M> logged(Found f, Function<Found, M> loader) {
        return () -> {
            log.accept("loading " + f.id() + " for " + what(f.use()));
            return loader.apply(f);
        };
    }

    private static UncheckedIOException named(Found f, UncheckedIOException e) {
        return new UncheckedIOException(f.id() + ": " + e.getMessage(), e.getCause());
    }

    // ---- uses and kinds ----

    private static boolean fits(Kind kind, Capability use) {
        return !BY_FILE.contains(use) && (kind == KIND.get(use) || use == Capability.CHAT && kind == Kind.VISION);
    }

    private static String what(Capability use) { return WHAT.get(use); }

    /** The catalogue's ids of a kind (chat's with vision's): "flux2-klein, qwen-image, qwen-image-edit". */
    public static String ids(Kind kind) {
        return String.join(", ", ModelCatalog.all().stream()
                .filter(m -> m.kind() == kind || kind == Kind.CHAT && m.kind() == Kind.VISION).map(ModelSet::id).toList());
    }

    /**
     * Whether a set transcribes as text alone, with no times: Qwen3-ASR's and LFM3-Audio's, through llama.cpp, which take
     * no prompt (Qwen3-ASR detects the language itself; LFM3-Audio may be told it). Whisper's (whisper.cpp) time each segment and word, for verbose_json, srt
     * and vtt. One test, so that {@code fornax transcribe} and the server's route tell them apart alike.
     */
    public static boolean textOnly(ModelSet m) { return m.kind() == Kind.TRANSCRIPTION && !m.engine().equals("whisper.cpp"); }

    /**
     * The catalogue's transcription sets that give text alone ({@link #textOnly}: "qwen3-asr-0.6b, qwen3-asr-1.7b,
     * lfm3-audio-asr"), or
     * those that time their words (Whisper's), for a refusal that names what to use instead.
     */
    public static String transcriptionIds(boolean textOnly) {
        return String.join(", ", ModelCatalog.of(Kind.TRANSCRIPTION).stream().filter(m -> textOnly(m) == textOnly)
                .map(ModelSet::id).toList());
    }
}
