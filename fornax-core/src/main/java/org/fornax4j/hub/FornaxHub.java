package org.fornax4j.hub;

import org.fornax4j.HfCache;
import org.fornax4j.MemoryCheck;
import org.fornax4j.internal.CatalogueFigures;
import org.fornax4j.internal.Sizes;
import org.fornax4j.hub.HubException.Reason;
import org.fornax4j.hub.HubHttp.Cancel;
import org.fornax4j.hub.HubHttp.RemoteFile;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;
import org.fornax4j.hub.ModelStatus.PartStatus;
import org.fornax4j.hub.ModelStatus.State;
import org.fornax4j.hub.ModelStatus.Where;
import org.fornax4j.hub.PullProgress.Phase;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Fornax's own model download and cache: one mechanism for the CLI, Fornax Studio and apps, in place of a lookup each.
 *
 * <ul>
 *   <li><b>Find</b> a {@link ModelSet}'s files: the Hugging Face cache first, then the configured
 *       {@link ModelFolders} (a ComfyUI models folder, say), so weights already on the machine are used where they
 *       are.</li>
 *   <li><b>Pull</b> what is missing into the Hugging Face cache, in the layout {@code huggingface_hub} uses, so Python
 *       tools see the files too. A pull resumes an interrupted download, checks each file's hash against the Hub's
 *       (or, for a {@link Source} that names its sha256, against that), reports progress, can be cancelled, waits
 *       for another process downloading the same file instead of downloading it twice, sends a token for gated repos,
 *       and checks free disk space before it starts. Beside a GGUF it downloads from a repo outside the catalogue it
 *       pulls the repo's model card too ({@link #pullCard}), which says what a header can't.</li>
 *   <li><b>Status</b>: each part present, partly downloaded or missing, from the disk alone.</li>
 *   <li><b>Evict</b> a set's files from the cache, keeping blobs that another snapshot or set still uses.</li>
 * </ul>
 *
 * <pre>{@code
 * FornaxHub hub = FornaxHub.standard();
 * ModelSet flux = ModelCatalog.require("flux2-klein");
 * Map<String, Path> files = hub.pull(flux, p -> System.out.printf("%s %.0f%%%n", p.part().role(), p.fraction() * 100));
 * Path vae = files.get("vae");
 * }</pre>
 *
 * A FornaxHub holds no open resources and is safe to share between threads.
 */
public final class FornaxHub {
    private static final Duration LOCK_POLL = Duration.ofMillis(200);
    private static final long PROGRESS_EVERY_NANOS = 100_000_000L;

    /** What {@link CacheLayout#link} copies at a time where links fail; a copy's first chunk is always reported. */
    static final int COPY_CHUNK = 1 << 20;

    private final CacheLayout cache;

    /** The cache's layout, for tests in this package. */
    CacheLayout cacheLayout() { return cache; }
    private final ModelFolders folders;
    private final HubHttp http;
    private final long reserveBytes;
    /** The usable bytes on the filesystem of a folder that exists: the disk's, or a test's own figure. */
    private final java.util.function.ToLongFunction<Path> freeSpace;
    private final boolean offline;
    /** What makes this hub offline, as a refusal says it; null for online. */
    private final String offlineWhy;
    private final List<ModelSet> catalogue;
    private final RepoIndex index;
    /** The fine-tunes pulls have kept ({@link FineTunes}), in {@code sets/} of the builder's {@link Builder#home}. */
    private final FineTunes fineTunes;
    /** The repos and commits whose model card this hub has asked the Hub for, found or not: each is asked for once. */
    private final Set<String> cardsAsked = ConcurrentHashMap.newKeySet();

    /** What this hub was built with, its own copy: for {@link #forShared}. */
    private final Builder settings;

    private FornaxHub(Builder b) {
        this.settings = b.copy();
        this.cache = new CacheLayout(b.cacheRoot != null ? b.cacheRoot : HfCache.root());
        this.folders = b.folders != null ? b.folders : ModelFolders.configured();
        // refused at the Hub's first use, not here: what is on disk is still served. How it is made offline, as a Hub
        // it can't reach says it: the environment's HF_HUB_OFFLINE where the builder wasn't given offline, else what
        // it was given with it (the shared server's config), else the app's offline(true)
        RepoIndex.Endpoint endpoint = RepoIndex.Endpoint.of(() -> b.endpoint != null ? RepoIndex.endpoint(b.endpoint) : RepoIndex.endpoint(),
                b.offline == null ? RepoIndex.GO_OFFLINE_ENV : b.goOffline != null ? b.goOffline : GO_OFFLINE_GIVEN);
        HubToken.Found found = b.token != null ? null : HubToken.found().orElse(null);   // found once, as it is built
        java.util.function.Supplier<HubToken.Found> token = b.token != null ? b.token : () -> found;
        HttpClient client = b.httpClient != null ? b.httpClient : HubHttp.defaultClient();
        this.http = new HubHttp(endpoint, token, client, b.retryDelay);
        this.reserveBytes = b.reserveBytes;
        this.freeSpace = b.freeSpace;
        this.offline = b.offline != null ? b.offline : envFlag("HF_HUB_OFFLINE");
        this.offlineWhy = !offline ? null : b.offline == null ? RepoIndex.OFFLINE_ENV
                : b.offlineWhy != null ? b.offlineWhy : RepoIndex.OFFLINE_GIVEN;
        this.catalogue = b.catalogue != null ? List.copyOf(b.catalogue) : ModelCatalog.all();
        this.index = new RepoIndex(endpoint, token, offlineWhy, client);   // one client: the builder's, if given
        this.fineTunes = new FineTunes(b.sets != null ? b.sets : b.home != null ? b.home.resolve("sets") : FornaxHome.sets());
    }

    /**
     * The usual hub: the cache {@link HfCache#root()} names, the {@link ModelFolders#configured()} folders,
     * {@code HF_ENDPOINT} (default https://huggingface.co), the token {@link HubToken#find()} finds, and
     * {@code HF_HUB_OFFLINE}.
     */
    public static FornaxHub standard() { return builder().build(); }

    public static Builder builder() { return new Builder(); }

    public Path cacheRoot() { return cache.root(); }

    /**
     * The index this hub asks the Hub with: its endpoint, its token and its offline setting, as its pulls have them. So
     * a caller that reads a repo's files first ({@code fornax pull}) sends the token the download will (#1261).
     */
    public RepoIndex index() { return index; }

    /**
     * A hub like this one, built with the same settings, but for the shared server (#1261): on the Hugging Face cache
     * {@code cacheRoot}, with the token in {@code tokenFile} alone ({@link Builder#tokenFile}), the fine-tune sets
     * in {@code sets} ({@link Builder#sets}) and the model folders {@code folders}; and, unless this hub's builder was
     * given them, the Hub at {@value #DEFAULT_ENDPOINT}, online. How the shared server reads the account's cache,
     * token, sets and folders, and asks the one Hub, whatever the environment that started it says, rather than
     * {@link HfCache#root()}'s, {@code HF_TOKEN}, {@link FornaxHome#sets()}, {@code FORNAX_MODEL_DIRS},
     * {@code HF_ENDPOINT} and {@code HF_HUB_OFFLINE}. Not the Hub or offline setting its config names
     * ({@code hub-endpoint}, {@code offline}): {@link #forSharedUnlessGiven} takes those (#1274).
     */
    public FornaxHub forShared(Path cacheRoot, Path tokenFile, Path sets, ModelFolders folders) {
        Builder b = shared(cacheRoot, tokenFile, sets, folders, false);
        if (b.endpoint == null) b.endpoint(URI.create(DEFAULT_ENDPOINT));
        if (b.offline == null) b.offline(false);
        return b.build();
    }

    /**
     * {@link #forShared}, but each of the cache, the token, the fine-tune sets, the model folders, the Hub and the
     * offline setting this hub's builder was given ({@link Builder#cacheRoot}, {@link Builder#token(String)} or
     * {@link Builder#tokenFile}, {@link Builder#sets} or {@link Builder#home}, {@link Builder#modelFolders},
     * {@link Builder#endpoint}, {@link Builder#offline}) is kept: the shared server's locations, {@code l}, take the
     * place of only what its app left to the defaults, which would be the environment's: its model cache's {@code hub}
     * folder and {@code token} file, its model folders, its Hub, and its offline setting, a refusal for which names the
     * file ({@link org.fornax4j.api.SharedLocations#offlineWhy}), as a Hub it can't reach says to set it there; and
     * {@code sets}, the shared server's ({@link FornaxHome#sharedSets}). How a {@code FornaxServer} built for the
     * shared server's data directory takes them (#1273, #1274): what its builder was given, then
     * {@code shared-server.properties}, then the account's defaults.
     */
    public FornaxHub forSharedUnlessGiven(org.fornax4j.api.SharedLocations l, Path sets) {
        Builder b = shared(l.hubCache(), l.tokenFile(), sets, new ModelFolders(l.modelDirs()), true);
        if (b.endpoint == null) b.endpoint(l.hubEndpoint());
        if (b.offline == null) {
            b.offline(l.offline(), l.offlineWhy());
            b.goOffline = "with " + org.fornax4j.api.SharedLocations.OFFLINE + " = true in "
                    + (l.configFile() != null ? l.configFile() : org.fornax4j.api.SharedLocations.FILE);
        }
        return b.build();
    }

    private Builder shared(Path cacheRoot, Path tokenFile, Path sets, ModelFolders folders, boolean keepGiven) {
        java.util.Objects.requireNonNull(folders, "folders");
        Builder b = settings.copy();
        if (!keepGiven || b.cacheRoot == null) b.cacheRoot(cacheRoot);
        if (!keepGiven || b.token == null) b.tokenFile(tokenFile);
        if (!keepGiven || b.sets == null && b.home == null) b.sets(sets);
        if (!keepGiven || b.folders == null) b.modelFolders(folders);
        return b;
    }

    /** How a hub its app built {@link Builder#offline(boolean) offline(...)} is made offline, as a Hub it can't reach says it. */
    static final String GO_OFFLINE_GIVEN = "with the app's hub built offline(true)";

    /**
     * The Hub asked when {@code HF_ENDPOINT} is unset, and by the shared server when its config names no
     * {@code hub-endpoint} (#1274).
     */
    public static final String DEFAULT_ENDPOINT = org.fornax4j.api.SharedLocations.DEFAULT_HUB_ENDPOINT;

    /**
     * Whether this hub sends the Hub a token: the one its builder was given, or with none given, the one
     * {@link HubToken#find()} found ({@code HF_TOKEN}, or the token file {@code hf auth login} writes); for a
     * {@linkplain Builder#token(java.util.function.Supplier, String) token that changes}, whether it gives one now. An
     * app that is refused can then tell a token's refusal from a repo's.
     */
    public boolean sendsToken() { return http.hasToken(); }

    public ModelFolders modelFolders() { return folders; }

    /** Whether this hub asks the Hub nothing ({@link Builder#offline}). */
    public boolean offline() { return offline; }

    /**
     * The Hub this hub asks ({@link Builder#endpoint}, else {@code HF_ENDPOINT}, else {@value #DEFAULT_ENDPOINT}), as
     * {@link RepoIndex#endpoint(URI)} has it: without a trailing {@code /}, a user name or a password.
     *
     * @throws IllegalArgumentException for one it can't use, as each use of the Hub throws, saying why without
     *         repeating it
     */
    public URI endpoint() { return http.endpoint().get(); }

    // ---- find ----

    /** The part's file: any source in the Hugging Face cache, then any in the model folders. */
    public Optional<Path> find(Part part) { return locate(part).map(Located::path); }

    /** One file: in the Hugging Face cache, then the model folders. */
    public Optional<Path> find(String repo, String file) { return find(Part.of("", repo, file)); }

    /**
     * Every part's file, by role, or an IllegalStateException naming the missing ones and how to fetch them. For an
     * app about to load the model, where a missing file is a setup error.
     */
    public Map<String, Path> require(ModelSet set) {
        Map<String, Path> out = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        String where = "";
        for (Part p : set.parts()) {
            Optional<Path> f = find(p);
            if (f.isPresent()) { out.put(p.role(), f.get()); continue; }
            missing.add(p.role() + " (" + p.primary().repo() + " " + p.primary().file() + ")");
            where += folders.whereToPut(p.primary());
        }
        if (!missing.isEmpty()) throw new IllegalStateException(set.id() + " is missing " + String.join(", ", missing)
                + " in " + cache.root() + (folders.dirs().isEmpty() ? "" : " and " + folders.dirs())
                + ". Pull it with FornaxHub.pull, or `fornax pull " + (set.fineTune() != null ? set.fineTune().pullArgs() : pullArgs(set.id()))
                + "`." + where);
        return out;
    }

    /** What {@code fornax pull} takes for a set's id: an optional group's set ({@link ModelSet#group}) by its set and name. */
    static String pullArgs(String id) {
        if (FineTuneRef.looksLike(id)) return id;   // a fine-tune is pulled by its reference
        int plus = id.indexOf('+');
        return plus < 0 ? id : id.substring(0, plus) + " --with " + id.substring(plus + 1);
    }

    private record Located(Path path, Where where) {}

    private Optional<Located> locate(Part part) {
        for (Source s : part.sources()) {
            Optional<Path> p = cache.find(s);
            if (p.isPresent()) return Optional.of(new Located(p.get(), Where.HF_CACHE));
        }
        return folders.find(part).map(p -> new Located(p, Where.MODEL_FOLDER));
    }

    // ---- by reference ----

    /**
     * Whether s names a model to {@link #fetch} rather than a file: it isn't an existing path, and it is a catalogue
     * alias ({@code qwen3-4b}) or reads as a {@link ModelRef} ({@code owner/repo:Q4_K_M}, but not
     * {@code folder/model.gguf}, which is a path that isn't there).
     */
    public boolean isReference(String s) {
        if (s == null || s.isBlank()) return false;
        try { if (Files.exists(Path.of(s))) return false; } catch (java.nio.file.InvalidPathException notAPath) { /* "a:b" on Windows */ }
        return alias(s).isPresent() || FineTuneRef.looksLike(s) || ModelRef.looksLikeReference(s);
    }

    /**
     * A model by name, its files downloaded into the cache if they aren't already there, by role. The name is a
     * catalogue alias ({@code qwen3-4b}, {@code qwen3-vl-4b}: every file the set needs, such as a {@code "gguf"}
     * and its {@code "mmproj"}), a fine-tune of a catalogue set ({@link FineTuneRef},
     * {@code ltx-2.5-distilled+owner/repo:q8_0}: as {@link #set} finds it, kept once pulled), or a {@link ModelRef}
     * ({@code owner/repo[@revision][:tag]}: the file the tag picks,
     * as {@code "gguf"}, or {@code "model"} for a file that isn't a GGUF, with any further parts of a split GGUF
     * under their paths). A model already in the cache needs no network, so this works under {@code HF_HUB_OFFLINE}
     * once it has been downloaded.
     *
     * @throws IllegalArgumentException for a name that is neither (a URL says which reference to use instead), or a
     *         tag that matches several files, or a file that is a part of a ComfyUI model set ({@link #resolve}), or
     *         when the Hub is needed and its address is unusable ({@link Builder#endpoint})
     * @throws HubException for a repo or tag that isn't there, and as {@link #pull} throws
     */
    public Map<String, Path> fetch(String ref, PullListener listener) throws IOException {
        Objects.requireNonNull(ref, "ref");
        Optional<ModelSet> set = FineTuneRef.looksLike(ref) ? set(ref) : alias(ref);
        // a run, not a pull: a fine-tune's set that can't be saved is logged, and its files are still the ones to run
        return pull(set.isPresent() ? set.get() : resolve(ModelRef.parse(ref)), listener, new Cancel(), false);
    }

    // ---- fine-tunes ----

    /**
     * The set a name names, from the disk alone: a catalogue alias, or a fine-tune a pull has kept ({@link FineTunes}).
     * What a command or a server takes a model's name as; a fine-tune not yet pulled is {@link #set}'s to find.
     */
    public Optional<ModelSet> named(String name) {
        Objects.requireNonNull(name, "name");
        return alias(name);
    }

    /**
     * The set a name names: {@link #named}'s, else, for a fine-tune not yet pulled, the one {@link #fineTune} assembles
     * from its repo, with every part the repo has (no {@code --keep}). Nothing is downloaded; a fine-tune all of whose
     * files are on disk already is kept as a pull would keep it, where Fornax4j's folder can be written (else that is
     * logged, and the set is still the one found). Empty for a name that is neither.
     *
     * @throws IllegalArgumentException and {@link HubException} as {@link #fineTune} throws them
     */
    public Optional<ModelSet> set(String name) throws IOException {
        Optional<ModelSet> named = named(name);
        if (named.isPresent()) return named;
        Optional<FineTuneRef> ref = FineTuneRef.tryParse(name);
        if (ref.isEmpty()) return Optional.empty();
        ModelSet set = fineTune(ref.get(), List.of());
        if (status(set).available()) fineTunes.keep(set, sha256s(plan(set)));
        return Optional.of(set);
    }

    /**
     * A fine-tune of a catalogue set assembled from its repo, pinned to the commit its revision names now, without
     * downloading anything ({@link FineTuneResolver}): each of the base's parts the repo has, in ComfyUI's folders or by
     * header, picked by the reference's variant where it has several, and checked against the base's part by their
     * headers; the base's part for each role the repo lacks and each role in {@code keep}. A pull of it downloads what is
     * missing and keeps it ({@link FineTunes}), so that its reference names it from then on, offline too.
     *
     * @throws IllegalArgumentException for a base that isn't a multi-part image or video set of this hub's catalogue,
     *         and as {@link FineTuneResolver#resolve} refuses: a role to keep the base hasn't, a repo with no part of the
     *         base's, several files of a part the variant doesn't settle (listing them), a part that doesn't fit
     * @throws HubException as the Hub refuses the repo, its revision or a file, and offline
     */
    public ModelSet fineTune(FineTuneRef ref, Collection<String> keep) throws IOException {
        return new FineTuneResolver(this, index).resolve(ref, fineTuneBase(ref), keep);
    }

    /**
     * What {@link #fineTune} would assemble, or why it can't, without downloading anything: for each of the base's roles,
     * the repo's files that could be its part, each with its size, precision and whether its header fits the base's
     * part (every one is read, with a {@code Range} request), and the one chosen; then the set, or the refusal
     * {@link #fineTune} would throw (several variants and none named, a misfit, no part), as data. For an app that lets
     * the person pick a fine-tune's parts before pulling it (#890).
     *
     * @throws IllegalArgumentException for a base that isn't a multi-part image or video set of this hub's catalogue, or
     *         a role to keep the base hasn't
     * @throws HubException as the Hub refuses the repo, its revision or a file, and offline
     */
    public FineTunePlan planFineTune(FineTuneRef ref, Collection<String> keep) throws IOException {
        return new FineTuneResolver(this, index).plan(ref, fineTuneBase(ref), keep, true);
    }

    /**
     * The variants {@code ref} can be pulled in, to choose from before anything is downloaded (#931): for each variant of
     * the part that makes the fine-tune (its base's first part), its plan, what pulling it would download, what the set
     * takes, and whether it fits, as {@code fit} says of the set's bytes on disk (for this machine now,
     * {@code bytes -> MemoryCheck.fit(library, bytes + working)}, its working memory added). A reference that names
     * its variant, or a repo with one file for the part, has one option; a plan refused for another reason (a misfit,
     * no part, a variant named that doesn't settle the part) has none. Each variant is planned as {@link #planFineTune}
     * plans it, by {@code ref} with that variant, so the set a choice pulls has the name the person would give it.
     *
     * @throws IllegalArgumentException as {@link #planFineTune} does
     * @throws HubException as the Hub refuses the repo, its revision or a file, and offline
     */
    public FineTuneOffer offerFineTune(FineTuneRef ref, Collection<String> keep,
                                       java.util.function.LongFunction<MemoryCheck.Fit> fit) throws IOException {
        ModelSet base = fineTuneBase(ref);
        var resolver = new FineTuneResolver(this, index);   // one, so that each header is read once for every variant
        FineTunePlan plan = resolver.plan(ref, base, keep, true);
        String role = base.parts().get(0).role();
        String baseLicense = baseLicense(base);
        if (plan.refusal() == null)
            return new FineTuneOffer(plan, null, List.of(option(ref.variant(), plan, fit)), baseLicense);
        // a variant named that doesn't settle the diffusion model is refused as asked, never swapped for another
        if (ref.variant() != null || !FineTunePlan.Refusal.SEVERAL_VARIANTS.equals(plan.refusal().reason()))
            return new FineTuneOffer(plan, null, List.of(), baseLicense);
        List<String> variants = plan.role(role).map(r -> r.choices().stream().map(FineTunePlan.Choice::variant)
                .filter(java.util.Objects::nonNull).distinct().toList()).orElse(List.of());
        List<FineTuneOffer.Option> options = new ArrayList<>();
        for (String v : variants) options.add(option(v, resolver.plan(ref.withVariant(v), base, keep, false), fit));
        return new FineTuneOffer(plan, variants.isEmpty() ? null : role, options, baseLicense);
    }

    /**
     * A fine-tune base's licence, for {@link FineTuneOffer#licenseNote}: the catalogue's, where it says one; else as the
     * card of its diffusion model's repo states it, at the commit the catalogue pins (null where it states none, and
     * {@link FineTuneOffer#UNREAD} where it can't be read).
     */
    private String baseLicense(ModelSet base) {
        if (base.license() != null) return base.license();
        ModelSet.Source model = base.parts().get(0).primary();
        try {
            return index.info(model.repo(), model.revision()).license();
        } catch (IOException | RuntimeException e) {
            return FineTuneOffer.UNREAD;
        }
    }

    private FineTuneOffer.Option option(String variant, FineTunePlan plan, java.util.function.LongFunction<MemoryCheck.Fit> fit)
            throws IOException {
        if (plan.refusal() != null) return new FineTuneOffer.Option(variant, plan, null, 0, MemoryCheck.Fit.UNKNOWN);
        PullPlan pull = plan(plan.set());
        long bytes = 0;
        for (PullPlan.Item i : pull.items()) bytes += i.bytes();
        return new FineTuneOffer.Option(variant, plan, pull, bytes, fit.apply(bytes));
    }

    /**
     * The catalogue set a fine-tune reference's base names; empty for a name that is none of this hub's sets. Whether a
     * fine-tune can be of it is {@link #fineTune}'s to say.
     */
    public Optional<ModelSet> fineTuneBaseOf(FineTuneRef ref) { return FineTunes.base(ref, catalogue); }

    private ModelSet fineTuneBase(FineTuneRef ref) {
        return FineTunes.base(ref, catalogue).orElseThrow(() -> new IllegalArgumentException(ref.base()
                + " isn't a set in the catalogue, so no fine-tune of it can be run: name the base by its id, such as "
                + String.join(", ", fineTunable().stream().map(ModelSet::id).toList())));
    }

    /**
     * The Hub's repos that may be fine-tunes of the catalogue set {@code base} (named as {@link #fineTuneBaseOf} names it),
     * to choose one from before planning it (#931): those whose card names the repo the set's diffusion model (its first
     * part) comes from as their {@code base_model} ({@link RepoIndex#derived}), whose name holds {@code search} where one
     * is given, most downloaded first, {@code limit} at most. Passed over: an adapter alone (a LoRA, which no set takes in
     * place of a part), and a repo a catalogue set's parts come from. What a repo really holds is for its plan to say;
     * this is the Hub's word only, without reading any repo.
     *
     * @throws IllegalArgumentException for a base that isn't a multi-part image or video set of this hub's catalogue
     * @throws HubException as the Hub refuses the search, and offline
     */
    public List<RepoIndex.Derived> fineTunesOf(String base, String search, int limit) throws IOException {
        ModelSet set = fineTuneBase(new FineTuneRef(base, "none/none", null, null));
        if (!fineTunable().contains(set)) throw new IllegalArgumentException(set.id() + " can't take a fine-tune's parts: "
                + "only a multi-part image or video set can, such as " + String.join(", ", fineTunable().stream().map(ModelSet::id).toList()));
        java.util.Set<String> ours = new java.util.HashSet<>();
        for (ModelSet m : catalogue)
            for (ModelSet.Part p : m.parts()) for (ModelSet.Source src : p.sources()) ours.add(src.repo().toLowerCase(java.util.Locale.ROOT));
        int n = Math.max(1, Math.min(RepoIndex.MAX_DERIVED, limit));
        return index.derived(set.parts().get(0).primary().repo(), search, RepoIndex.MAX_DERIVED).stream()
                .filter(d -> !d.adapter() && !ours.contains(d.repo().toLowerCase(java.util.Locale.ROOT))).limit(n).toList();
    }

    /** The catalogue's sets a fine-tune can be of: multi-part image and video sets. */
    private List<ModelSet> fineTunable() {
        return catalogue.stream().filter(m -> FineTunes.KINDS.contains(m.kind()) && m.parts().size() > 1).toList();
    }

    /**
     * Refuses {@code files} of the repo {@code info} lists at {@code revision} (null for the default branch) when one is a
     * part of a ComfyUI model set, as {@link ModelFolders#refuseSetParts} does, before anything is downloaded; and where
     * the repo's {@code base_model} ({@link RepoIndex.RepoInfo#baseModels}) is the repo a catalogue set's diffusion model comes from
     * (in any case, as the Hub takes a repo's name), the refusal names, a line each, the pull that runs it as a fine-tune of that set,
     * at that revision, for each such set, with the variants of the part that makes it and their sizes (#898). Those are
     * read from the Hub as {@link #planFineTune} reads them, file headers only; where that fails the command names no
     * variant, as that pull lists them.
     *
     * @throws IllegalArgumentException naming the first such file, why, and what to run instead
     */
    public void refuseSetParts(RepoIndex.RepoInfo info, String revision, Collection<String> files) {
        Optional<String> why = ModelFolders.setPartRefusal(info.repo(), files);
        if (why.isEmpty()) return;
        String hint = fineTuneHint(info, "main".equals(revision) ? null : revision);
        throw new IllegalArgumentException(why.get() + (hint.isEmpty() ? " " : hint) + "Nothing was downloaded.");
    }

    /**
     * The catalogue sets a repo is a fine-tune of, by its card's {@code base_model} ({@link RepoIndex.RepoInfo#baseModels}):
     * those whose diffusion model (the first part) comes from the repo it names (in any case, as the Hub takes a repo's
     * name), in the catalogue's order; none where it names none of theirs. A set that only shares a text encoder or a
     * VAE with the named model's repo isn't its base.
     */
    public List<ModelSet> fineTuneBases(RepoIndex.RepoInfo info) {
        java.util.function.Predicate<String> named = r -> info.baseModels().stream().anyMatch(r::equalsIgnoreCase);
        return fineTunable().stream().filter(m -> named.test(m.parts().get(0).primary().repo())).toList();
    }

    /**
     * The fine-tune a repo is, named by the repo alone (a pull of {@code org/repo}, or one pasted into an app): where
     * the repo's files are a ComfyUI set's parts ({@link ModelFolders#refuseSetParts}) and
     * its card names a catalogue set's model ({@link #fineTuneBases}), a fine-tune of the first such set, at
     * {@code revision} (null for the default branch), {@code variant} its variant. Empty for any other repo.
     */
    public Optional<FineTuneRef> fineTuneOf(RepoIndex.RepoInfo info, String revision, String variant) {
        if (ModelFolders.setPartRefusal(info.repo(), info.files().stream().map(RepoIndex.RepoFile::path).toList()).isEmpty())
            return Optional.empty();
        List<ModelSet> bases = fineTuneBases(info);
        if (bases.isEmpty()) return Optional.empty();
        return Optional.of(new FineTuneRef(bases.get(0).id(), info.repo(), revision, variant));
    }

    /**
     * What {@link #refuseSetParts} says to run instead, on lines of their own (each pull on one, after
     * {@link FineTuneResolver#ARROW}): "" where the repo's base_model is no catalogue set's.
     */
    private String fineTuneHint(RepoIndex.RepoInfo info, String revision) {
        List<ModelSet> sets = fineTuneBases(info);   // the sets whose diffusion model is the named repo's
        if (sets.isEmpty()) return "";
        String base = sets.get(0).parts().get(0).primary().repo();
        StringBuilder out = new StringBuilder("\nIt is a fine-tune of " + base + ", which runs as a set of its own:\n");
        String variants = variants(sets.get(0), new FineTuneRef(sets.get(0).id(), info.repo(), revision, null));
        // a diffusion model whose files name no variant is pulled without one, as is one whose variants can't be read:
        // that pull lists them
        String variant = variants == null || variants.isEmpty() ? null : "<variant>";
        for (ModelSet m : sets)
            out.append(FineTuneResolver.ARROW).append("fornax pull ").append(new FineTuneRef(m.id(), info.repo(), revision, variant))
                    .append('\n');
        if (variants != null && !variants.isEmpty()) out.append("Its variants: ").append(variants).append('\n');
        return out.toString();
    }

    /**
     * The variants of the part the fine-tune {@code ref} of {@code base} is made by, its diffusion model (the first of
     * the base's parts), each with its size, as a plan lists them: "q8_0 (22 GB), ..."; "" where none of its files names
     * one; null where the plan can't be made.
     */
    private String variants(ModelSet base, FineTuneRef ref) {
        try {
            FineTunePlan plan = new FineTuneResolver(this, index).plan(ref, base, List.of(), false);
            String role = base.parts().get(0).role();
            return plan.role(role).map(c -> c.choices().stream().filter(x -> x.variant() != null)
                    .map(x -> x.variant() + (x.sizeBytes() == null ? "" : " (" + Sizes.bytes(x.sizeBytes()) + ")"))
                    .distinct().collect(java.util.stream.Collectors.joining(", "))).orElse("");
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Gives a fine-tune a pull has kept a short name to run it by, in place of its long reference (#931): {@code asked}
     * ({@code --as}), else the one it has, else one made from its repo's name and made unique
     * ({@link FineTunes#name(ModelSet, String, Collection)}). The name names it wherever a model's name is taken (a
     * command, the server's {@code -m}, the API's {@code model}, Studio), until the set is removed.
     *
     * @return the name it has now
     * @throws IllegalArgumentException for a name asked for that can't be one ({@link #fineTuneNameRefusal})
     * @throws IOException where its manifest can't be read or written (a home that can't be written): its reference
     *         still names it
     */
    public String nameFineTune(ModelSet fineTune, String asked) throws IOException { return fineTunes.name(fineTune, asked, catalogue); }

    /** The short name a pull gave a fine-tune kept here; empty for none. */
    public Optional<String> fineTuneName(ModelSet fineTune) { return fineTunes.nameOf(fineTune, catalogue); }

    /**
     * Why {@code asked} can't name the fine-tune {@code reference}, as {@link #nameFineTune} would refuse it; null where
     * it can. For checking a name before anything is downloaded.
     */
    public String fineTuneNameRefusal(String asked, FineTuneRef reference) {
        String id = FineTunes.base(reference, catalogue).map(b -> reference.withBase(b.id()).toString()).orElse(reference.toString());
        return fineTunes.nameRefusal(asked, id, catalogue);
    }

    /** The fine-tunes pulls have kept, by reference, from the disk alone; each in its base's place in a listing. */
    public List<ModelSet> savedSets() { return fineTunes.saved(catalogue); }

    /** The folder the fine-tunes are kept in: {@code sets/} in Fornax4j's own folder ({@link Builder#home}). */
    public Path setsFolder() { return fineTunes.dir(); }

    /**
     * Each part's sha256, by role, as a pull plans it: the source's own, the Hub's hash for a file to download, or the
     * blob a file in the cache links to; none where it isn't known (a file in a model folder, a copy).
     */
    private Map<String, String> sha256s(PullPlan plan) {
        Map<String, String> out = new LinkedHashMap<>();
        for (PullPlan.Item i : plan.items()) {
            Source s = i.part().primary();
            String sha = s.sha256() != null ? s.sha256() : i.etag();
            if (sha == null && i.present() != null) {
                try {
                    Path blob = cache.blobOf(s.repo(), i.present());
                    if (blob != null) sha = blob.getFileName().toString();
                } catch (IOException | RuntimeException e) { /* not the cache's link: unknown */ }
            }
            if (sha != null && CacheLayout.isSha256(sha)) out.put(i.part().role(), sha);
        }
        return out;
    }

    /**
     * The set a reference names, without downloading it: from the cache when the model is there (for the default
     * revision or a commit), else from the repo's file list on the Hub, a branch or tag pinned to the commit it names.
     *
     * @throws IllegalArgumentException for files on the Hub that are a part of a ComfyUI model set
     *         ({@link ModelFolders#refuseSetParts}), which can't run alone, as well as {@link ModelRef#pick}'s. A part
     *         already in the cache is used as it is: the refusal only saves a download that can't run alone
     */
    public ModelSet resolve(ModelRef ref) throws IOException { return resolve(ref, true); }

    /**
     * {@link #resolve(ModelRef)}, refusing a ComfyUI set's part only when {@code wholeModel}: an engine that loads each
     * part from its own reference ({@link ModelReferences#locate}: DiffusionModel's {@code vae_path}, or
     * {@code fornax image --text-encoder}) asks for one.
     */
    public ModelSet resolve(ModelRef ref, boolean wholeModel) throws IOException {
        var cached = cachedFiles(ref);
        if (!cached.isEmpty())
            return refSet(ref, ref.revision() == null ? "main" : ref.revision(), List.copyOf(cached.keySet()), cached);
        String revision = ref.revision() == null ? "main" : ref.revision();
        RepoIndex.RepoInfo info = index.info(ref.repo(), revision);
        List<String> paths = info.files().stream().map(RepoIndex.RepoFile::path).toList();
        if (wholeModel) refuseSetParts(info, ref.revision(), ref.setPartsMatched(paths));   // several, each a set's part (#898)
        List<String> files = ref.pick(paths, true);
        if (wholeModel) refuseSetParts(info, ref.revision(), files);   // before any download: a set's part can't run alone (#889)
        // a named revision is pinned to the commit it names now, so main's copy of the same file in the cache isn't taken for it
        return refSet(ref, ref.revision() == null ? revision : info.commit(), files, Map.of());
    }

    /**
     * The set a reference names, from the disk alone, never the Hub: as {@link #resolve} has it when the cache holds the
     * files its tag picks (for the default revision or a commit). Empty when the cache doesn't, or the tag picks several.
     */
    public Optional<ModelSet> onDisk(ModelRef ref) {
        try {
            var cached = cachedFiles(ref);
            if (cached.isEmpty()) return Optional.empty();
            return Optional.of(refSet(ref, ref.revision() == null ? "main" : ref.revision(), List.copyOf(cached.keySet()), cached));
        } catch (HubException | java.io.UncheckedIOException e) {
            return Optional.empty();
        }
    }

    /**
     * The file a reference names, if the cache has it: the first of a split GGUF. From the disk alone, never the Hub,
     * so for the default revision or a commit; a branch or tag needs the Hub to say which commit it is, so is empty.
     */
    public Optional<Path> cached(ModelRef ref) {
        // a tag that matches several models names none (cachedFiles is empty); nor does a cache that can't be read
        try { return cachedFiles(ref).values().stream().findFirst(); }
        catch (HubException | java.io.UncheckedIOException e) { return Optional.empty(); }
    }

    /** The files the reference picks, by path in their order, when the cache has every one of them; else none. */
    private Map<String, Path> cachedFiles(ModelRef ref) throws HubException {
        boolean commit = ref.revision() != null && CacheLayout.isCommit(ref.revision());
        if (ref.revision() != null && !commit) return Map.of();   // a commit's snapshot never changes, so it needs no Hub either
        Map<String, Path> cached = commit ? snapshotFiles(ref.repo(), ref.revision()) : HfCache.files(cache.root(), ref.repo());
        List<String> files = ref.pick(cached.keySet(), false);
        if (files.isEmpty() || !cached.keySet().containsAll(files)) return Map.of();
        Map<String, Path> out = new LinkedHashMap<>();
        for (String f : files) out.put(f, cached.get(f));
        return out;
    }

    /**
     * A model pulled by reference as the cache has it, for {@link #planEviction} and {@link #evict}, which remove a
     * reference's files as they do a catalogue set's: with a tag, the files {@link ModelRef#pick} takes (a file by its
     * path or name, a split GGUF's parts together); with none, every file of the repo in the cache, from any snapshot,
     * except its model card ({@link ModelCard#FILE}), which goes with the last of them (a card alone in the cache is the set).
     * From the disk alone, never the Hub. Empty when the cache has none of it. At a commit, the files are that snapshot's,
     * but evict takes a path from every snapshot of the repo, so another commit's version of the same file goes too.
     *
     * @throws IllegalArgumentException for a reference on a branch or tag ({@code @dev}), whose files only the Hub can
     *                                  name, or a tag that matches several models in the cache, naming them
     */
    public Optional<ModelSet> cachedSet(ModelRef ref) throws HubException {
        if (ref.onBranch())
            throw new IllegalArgumentException(ref + ": name it without the revision, or at a commit, as only the Hub knows "
                    + "which files a branch or tag has");
        Map<String, Path> cached = ref.revision() != null ? snapshotFiles(ref.repo(), ref.revision()) : HfCache.files(cache.root(), ref.repo());
        if (cached.isEmpty()) return Optional.empty();
        List<String> files;
        if (ref.tag() == null) {
            // a pull's model card isn't a model: it goes with the last model file (cardsLeftAlone), and
            // only a card left alone in the cache is a set of its own, so it can still be removed
            files = cached.keySet().stream().filter(f -> !f.equals(ModelCard.FILE)).toList();
            if (files.isEmpty()) files = List.copyOf(cached.keySet());
        } else {
            try { files = ref.pick(cached.keySet(), true); }
            catch (HubException e) {
                if (e.reason() == Reason.NOT_FOUND) return Optional.empty();
                throw e;
            }
        }
        return Optional.of(refSet(ref, ref.revision() == null ? "main" : ref.revision(), files, cached));
    }

    /** The complete files in one snapshot of repo, by path, as {@link HfCache#files} counts them. */
    private Map<String, Path> snapshotFiles(String repo, String commit) { return HfCache.snapshotFiles(cache.snapshots(repo).resolve(commit)); }

    /** The sets this hub knows by name. */
    List<ModelSet> catalogue() { return catalogue; }

    /**
     * The set in this hub's catalogue with this id or alias, else the fine-tune a pull has kept, by its reference or its
     * short name ({@link #nameFineTune}).
     */
    Optional<ModelSet> alias(String name) {
        Optional<ModelSet> own = catalogue.stream().filter(m -> m.isNamed(name.strip())).findFirst();
        return own.isPresent() ? own : fineTunes.saved(name, catalogue);
    }

    /**
     * One part per file: the first as "gguf" (or "model"), a split GGUF's others by path. Its kind is
     * {@link ModelKinds#kind}'s for the first file, read from {@code onDisk} (the files in the cache already, by path;
     * empty for none): null where that can't be told, so a file not downloaded yet that no catalogue set uses has none
     * until it is here to read, and a listing or a load reads it then.
     */
    private static ModelSet refSet(ModelRef ref, String revision, List<String> files, Map<String, Path> onDisk) {
        Kind kind = files.isEmpty() ? null
                : ModelKinds.kind(ref.repo(), files.get(0), onDisk.get(files.get(0))).orElse(null);
        List<Part> parts = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            String f = files.get(i);
            String role = i > 0 ? f : GgufFiles.isGguf(f) ? "gguf" : "model";
            parts.add(new Part(role, List.of(new Source(ref.repo(), f, revision))));
        }
        return new ModelSet(ref.toString(), kind, ref.toString(), ref.repo(), parts, null, false, List.of());
    }

    // ---- status ----

    /** Each part present, partly downloaded or missing, from the disk alone. */
    public ModelStatus status(ModelSet set) {
        List<PartStatus> parts = new ArrayList<>();
        for (Part p : set.parts()) parts.add(status(p));
        return new ModelStatus(set, parts);
    }

    private PartStatus status(Part part) {
        Optional<Located> found = locate(part);
        if (found.isPresent()) {
            long size = sizeOf(found.get().path());
            return new PartStatus(part, State.PRESENT, found.get().path(), found.get().where(), size, size);
        }
        for (Source s : part.sources()) {
            for (CacheLayout.Pending pending : cache.pendings(s.repo())) {
                if (!isOf(pending, s)) continue;
                Path incomplete = cache.incomplete(s.repo(), pending.etag());
                if (Files.isRegularFile(incomplete))   // sizeOrZero: the pull may finish, and move it, meanwhile
                    return new PartStatus(part, State.PARTIAL, incomplete, Where.HF_CACHE, sizeOrZero(incomplete), pending.size());
            }
        }
        return new PartStatus(part, State.MISSING, null, null, 0, -1);
    }

    /**
     * Whether a partial download is of the source's file: its path, and for a source with a sha256 that hash too, as
     * another version of the file at that path (a branch's newer one) is not what a pull of this source resumes.
     */
    private static boolean isOf(CacheLayout.Pending pending, Source s) {
        return pending.path().equals(s.file()) && (s.sha256() == null || s.sha256().equals(pending.etag()));
    }

    // ---- plan and pull ----

    /**
     * What a pull would download: present parts as they are, and for each missing part its primary source's commit,
     * size and hash from the Hub (one HEAD request each), and what an interrupted pull left of it. A pinned source
     * ({@link Source#pinned()}) whose blob is already in the cache needs no request: it is planned as on disk, for the
     * pull to link into the commit's snapshot, offline too.
     */
    public PullPlan plan(ModelSet set) throws IOException { return plan(set, PullListener.NONE, new Cancel(), false); }

    /**
     * {@link #plan}, but a pinned source ({@link Source#pinned()}) not in the cache is planned from its pin alone, its
     * commit and sha256, never asking the Hub (its size unknown, -1): what decides on a set without fetching it needs,
     * an import's decision and a cancel's ({@link org.fornax4j.LocalRuntime#importModel}, {@code cancel}), offline too.
     * A source not pinned is asked about as {@link #plan} asks.
     */
    public PullPlan planFromPins(ModelSet set) throws IOException { return plan(set, PullListener.NONE, new Cancel(), true); }

    private PullPlan plan(ModelSet set, PullListener listener, Cancel cancel, boolean fromPins) throws IOException {
        List<PullPlan.Item> items = new ArrayList<>();
        List<Part> parts = set.parts();
        for (int i = 0; i < parts.size(); i++) {
            Part p = parts.get(i);
            int index = i;
            cancel.check();
            items.add(planPart(p, s -> {
                if (fromPins && s.pinned()) {   // what the pin says the Hub has, at the catalogue's size where it has one
                    RemoteFile pinned = pinnedFile(s);
                    return pinned != null ? pinned : new RemoteFile(s, s.revision(), s.sha256(), -1);
                }
                if (offline) throw new HubException(Reason.OFFLINE, s.repo(), set.id() + ": " + s.repo() + " " + s.file()
                        + " is not on disk, and " + offlineWhy + "." + folders.whereToPut(s));
                listener.progress(new PullProgress(set, p, index, parts.size(), Phase.CHECKING, 0, -1, 0, -1, 0));
                RemoteFile rf = http.head(s, cancel);
                if (s.sha256() != null && !s.sha256().equals(rf.etag()))   // the download is checked against rf's etag: so, this
                    throw new HubException(Reason.CHECKSUM_MISMATCH, s.repo(), s.repo() + " " + s.file() + " at " + s.revision()
                            + ": the Hub gives its hash as " + rf.etag() + ", but " + set.id() + " names it with " + s.sha256()
                            + ". Nothing was downloaded.");
                return rf;
            }));
        }
        return new PullPlan(set, items);
    }

    /** Where a part's primary source's file is to be had: its commit, etag and size; null where that isn't known. */
    @FunctionalInterface
    private interface Remote { RemoteFile of(Source s) throws IOException; }

    /**
     * One part of a plan, the one rule a pull ({@link #plan}, with the Hub's answers) and an estimate
     * ({@link #toDownload}, with the catalogue's pins) both decide by, so they can't drift: on disk as it is; a pinned
     * source whose blob is in the cache (no snapshot links it, or one has a copy) as on disk, for the pull to link;
     * else its primary source's file as {@code remote} gives it, less what an interrupted download of that file left.
     * {@code remote} is asked only for a part in neither place; null where it returns null.
     */
    private PullPlan.Item planPart(Part p, Remote remote) throws IOException {
        Optional<Path> present = find(p);
        if (present.isPresent()) return new PullPlan.Item(p, present.get(), null, null, null, sizeOf(present.get()), sizeOf(present.get()));
        Source s = p.primary();
        if (s.pinned() && Files.isRegularFile(cache.blob(s.repo(), s.sha256()))) {
            long size = sizeOf(cache.blob(s.repo(), s.sha256()));
            return new PullPlan.Item(p, null, s, s.revision(), s.sha256(), size, size);
        }
        RemoteFile rf = remote.of(s);
        if (rf == null) return null;
        Path blob = cache.blob(s.repo(), rf.etag());
        long onDisk = isComplete(blob, rf.size()) ? sizeOf(blob) : sizeOrZero(cache.incomplete(s.repo(), rf.etag()));
        return new PullPlan.Item(p, null, s, rf.commit(), rf.etag(), rf.size(), onDisk);
    }

    /**
     * Downloads the set's missing parts into the Hugging Face cache and returns every part's file, by role. Parts
     * already in the cache or a model folder are used as they are. Blocks until done; interrupting the thread
     * cancels it (with a {@link CancellationException}), and the partial file stays for the next pull to resume. A
     * fine-tune's set is then kept, pinned ({@link FineTunes}), so that its reference names it from then on.
     *
     * @throws HubException for a gated repo without access, a missing file, a hash mismatch or too little disk, and
     *         {@link HubException.Reason#CACHE_NOT_WRITABLE} for a fine-tune whose set can't be saved in Fornax4j's folder
     * @throws IOException  when the connection fails and keeps failing after retries
     * @throws IllegalArgumentException when a part is missing and the Hub's address is unusable ({@link Builder#endpoint})
     */
    public Map<String, Path> pull(ModelSet set, PullListener listener) throws IOException {
        return pull(set, listener, new Cancel(), true);
    }

    /** {@link #pull} on a new virtual thread, with a {@link PullTask} to follow or cancel it. */
    public PullTask pullAsync(ModelSet set, PullListener listener) {
        Cancel cancel = new Cancel();
        CompletableFuture<Map<String, Path>> result = new CompletableFuture<>();
        PullTask task = new PullTask(set, result, cancel);
        Thread.ofVirtual().name("fornax-pull-" + set.id()).start(() -> {
            try { result.complete(pull(set, listener, cancel, true)); }
            catch (Throwable t) { result.completeExceptionally(t); }
        });
        return task;
    }

    /**
     * {@link #pull}; a fine-tune's set is then kept ({@link FineTunes}): as a pull must keep it, failing if it can't
     * ({@code mustKeep}), else as a run keeps it, logging that it couldn't.
     */
    private Map<String, Path> pull(ModelSet set, PullListener listener, Cancel cancel, boolean mustKeep) throws IOException {
        PullPlan plan = plan(set, listener, cancel, false);
        checkDisk(plan);
        Progress progress = new Progress(set, listener, plan);
        Map<String, Path> out = new LinkedHashMap<>();
        Map<String, String> cards = new LinkedHashMap<>();   // repo -> the commit a GGUF of it was downloaded at
        List<PullPlan.Item> items = plan.items();
        for (int i = 0; i < items.size(); i++) {
            cancel.check();
            PullPlan.Item item = items.get(i);
            if (!item.needed()) {
                progress.event(i, Phase.PRESENT, item.size(), item.size(), true);
                out.put(item.part().role(), item.present());
                continue;
            }
            out.put(item.part().role(), fetch(item, i, progress, cancel));
            Source s = item.source();
            if (GgufFiles.isGguf(s.file()) && !inCatalogue(s.repo())) cards.putIfAbsent(s.repo(), item.commit());
        }
        cards.forEach((repo, commit) -> card(repo, commit, cancel));
        if (set.fineTune() != null && mustKeep) fineTunes.save(set, sha256s(plan));   // pinned: its reference names these files from now on
        else if (set.fineTune() != null) fineTunes.keep(set, sha256s(plan));
        return out;
    }

    // ---- model cards ----

    /**
     * Whether a set in this hub's catalogue uses a file of the repo, an optional group's too: its card is the
     * catalogue's to know, not pulled.
     */
    private boolean inCatalogue(String repo) {
        return catalogue.stream().flatMap(m -> m.allParts().stream()).flatMap(p -> p.sources().stream()).anyMatch(s -> s.repo().equals(repo));
    }

    /**
     * The model card ({@link ModelCard#FILE}) of the snapshot a model pulled by reference is in, pulled into that
     * snapshot if it isn't there (#758): its front matter says what a GGUF's header can't, such as that a language
     * model is a text encoder for an image model ({@link TextEncoders#imageSets}). A pull downloads it itself beside
     * any GGUF it downloads from a repo outside the catalogue; this is for a caller that has the model already, as
     * {@code fornax pull} of a model downloaded before this was. Empty when {@code weights} isn't in one of the repo's
     * snapshots in this cache, or the repo is one a set in this hub's catalogue uses, and as the card's pull is (see
     * {@link #card}).
     */
    public Optional<Path> pullCard(String repo, Path weights) {
        requireRepo(repo);
        if (inCatalogue(repo)) return Optional.empty();
        Path root = weights == null ? null : ModelKinds.snapshotRoot(weights.toAbsolutePath().normalize());
        if (root == null || !root.getParent().equals(cache.snapshots(repo).toAbsolutePath().normalize())) return Optional.empty();
        String commit = String.valueOf(root.getFileName());
        return CacheLayout.isCommit(commit) ? card(repo, commit, new Cancel()) : Optional.empty();
    }

    /**
     * The repo's card at {@code commit}, from that snapshot, else pulled into it through the cache as any file is (one
     * HEAD, then a small download), so it is at the revision of the weights beside it. A card is only ever extra: none
     * is pulled offline, for a repo without one, one the Hub refuses or answers wrongly, or one over
     * {@link ModelCard#MAX_BYTES}, which is left on the Hub; each is empty, never a failure, and asked for once by this
     * hub. Only a cancelled pull's cancellation is thrown.
     */
    private Optional<Path> card(String repo, String commit, Cancel cancel) {
        Path file = cache.snapshots(repo).resolve(commit).resolve(ModelCard.FILE);
        if (Files.isRegularFile(file)) return Optional.of(file);
        if (offline || !cardsAsked.add(repo + "@" + commit)) return Optional.empty();
        Part part = new Part(ModelCard.FILE, List.of(new Source(repo, ModelCard.FILE, commit)));
        ModelSet set = new ModelSet(repo + " " + ModelCard.FILE, null, repo + "'s model card", "files from " + repo,
                List.of(part), null, false, List.of());
        try {   // planned here, not by plan(), which would take a README.md in a model folder for this repo's
            Source s = part.primary();
            RemoteFile rf = http.head(s, cancel);
            // another commit's card would go into another snapshot than the weights'
            if (!rf.commit().equals(commit) || rf.size() < 0 || rf.size() > ModelCard.MAX_BYTES) return Optional.empty();
            Path blob = cache.blob(repo, rf.etag());
            long onDisk = isComplete(blob, rf.size()) ? sizeOf(blob) : sizeOrZero(cache.incomplete(repo, rf.etag()));
            PullPlan plan = new PullPlan(set, List.of(new PullPlan.Item(part, null, s, rf.commit(), rf.etag(), rf.size(), onDisk)));
            return Optional.of(fetch(plan.items().get(0), 0, new Progress(set, PullListener.NONE, plan), cancel));
        } catch (CancellationException e) {
            cardsAsked.remove(repo + "@" + commit);   // not asked to the end: the next pull asks again
            throw e;
        } catch (IOException | RuntimeException e) {   // no card, or none to be had: the model is what its files say
            return Optional.empty();
        }
    }

    /** One part: under its blob's lock, download it unless a concurrent pull already has, then link the snapshot. */
    @SuppressWarnings("try")   // the lock is held for the block, not used in it
    private Path fetch(PullPlan.Item item, int index, Progress progress, Cancel cancel) throws IOException {
        Source s = item.source();
        String repo = s.repo(), etag = item.etag();
        Path part = cache.incomplete(repo, etag);
        RemoteFile rf = new RemoteFile(s, item.commit(), etag, item.size());
        try (BlobLock lock = BlobLock.acquire(cache.lock(repo, etag), cancel,
                () -> progress.event(index, Phase.WAITING, sizeOrZero(part), item.size(), false))) {
            Path file = place(s, item.commit(), etag, item.size(), true, incomplete -> {
                progress.started(index, sizeOrZero(incomplete));
                http.download(rf, incomplete, bytes -> progress.event(index, Phase.DOWNLOADING, bytes, item.size(), false), cancel);
            }, n -> {
                cancel.check();   // a copy deletes what it made when this throws
                progress.event(index, Phase.COPYING, n, item.size(), n <= COPY_CHUNK);
            });
            progress.event(index, Phase.DONE, item.size() >= 0 ? item.size() : sizeOf(cache.blob(repo, etag)), item.size(), true);
            return file;
        }
    }

    /** Makes a blob's {@code .incomplete} file whole, for {@link #place} to move into place: a download, or an import. */
    private interface BlobWriter { void write(Path incomplete) throws IOException; }

    /**
     * Places one file in the cache, under its blob's lock, which the caller holds: the one placement a pull's download
     * ({@link #fetch}) and an import ({@link #importFile}) share. The {@code .pending} note names the file until it is
     * linked, so that status shows it partial and evict knows whose lock a part-copy is under; unless the blob is whole
     * already (a concurrent pull made it), {@code writer} makes {@code blobs/<etag>.incomplete}, which is moved into
     * place as the blob; then the snapshot entry is linked to it (a copy where links fail, {@code copied} told its bytes),
     * and a branch's ref written. A download that fails keeps its partial file and note to be resumed
     * ({@code resumable}), unless it failed for a bad file (deleted, so its note goes too) rather than for a Hub not
     * reached; an import keeps nothing. {@code replace}: a blob there already that isn't whole is replaced, as a
     * download's resumed file is checked whole; an import makes new only, and a blob that appears meanwhile (a writer
     * outside these locks) is kept, as it is named by its hash too.
     */
    private Path place(Source s, String commit, String etag, long size, boolean resumable, BlobWriter writer,
                       java.util.function.LongConsumer copied) throws IOException {
        String repo = s.repo();
        Path blob = cache.blob(repo, etag), part = cache.incomplete(repo, etag);
        cache.writePending(repo, etag, s.file(), size);
        if (!isComplete(blob, size)) {
            try {
                writer.write(part);
            } catch (IOException | RuntimeException | Error e) {
                boolean unreached = e instanceof HubException h && h.reason() == Reason.UNREACHABLE;
                boolean keep = resumable && (!(e instanceof HubException) || unreached || Files.exists(part));
                if (!keep) Files.deleteIfExists(cache.pending(repo, etag));
                throw e;
            }
            if (resumable) Files.move(part, blob, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            else if (Files.exists(blob, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(part);
            else Files.move(part, blob, StandardCopyOption.ATOMIC_MOVE);
        }
        Path file;
        try {
            file = cache.link(repo, commit, s.file(), etag, copied);
        } finally {
            Files.deleteIfExists(cache.pending(repo, etag));
        }
        if (!CacheLayout.isCommit(s.revision())) cache.writeRef(repo, s.revision(), commit);
        return file;
    }

    // ---- import ----

    /**
     * The set a name names for {@link #importFile}, from this hub's catalogue alone: a catalogue id or alias
     * ({@code all-minilm-l6-v2}), or a pinned reference to one of the catalogue's files, {@code org/name@<commit>:<file>}
     * at the commit the catalogue pins it to, as {@link org.fornax4j.LocalRuntime#EMBEDDINGS} names them (a set of that
     * one file, its id the reference). The repo, commit, path and sha256 an import checks against are always the
     * catalogue's: a name outside it has no sha256 here, and is refused.
     *
     * @throws IllegalArgumentException for a name that is neither, naming what is
     */
    public ModelSet importable(String name) {
        Objects.requireNonNull(name, "name");
        String n = name.strip();
        Optional<ModelSet> own = catalogue.stream().filter(m -> m.isNamed(n)).findFirst();
        if (own.isPresent()) return own.get();
        Optional<ModelRef> ref = ModelRef.tryParse(n);
        String pinned = " (org/name@<commit>:<file>, at the commit Fornax4j's catalogue pins it to)";
        if (ref.isEmpty() || ref.get().revision() == null || !CacheLayout.isCommit(ref.get().revision()) || ref.get().tag() == null)
            throw new IllegalArgumentException(n + " isn't a model of Fornax4j's catalogue: an import takes a catalogue id"
                    + " or a pinned reference to one of its files" + pinned + ", as its sha256 is the catalogue's");
        ModelRef r = ref.get();
        for (ModelSet m : catalogue)
            for (Part p : m.allParts())
                for (Source s : p.sources())
                    if (s.pinned() && s.repo().equals(r.repo()) && s.revision().equals(r.revision())
                            && (s.file().equals(r.tag()) || s.fileName().equals(r.tag()))) {
                        String role = GgufFiles.isGguf(s.file()) ? "gguf" : "model";
                        return new ModelSet(r.toString(), m.kind(), r.toString(), r.repo(), List.of(new Part(role, List.of(s))),
                                null, false, List.of());
                    }
        throw new IllegalArgumentException(n + " isn't a file Fornax4j's catalogue pins, so its sha256 isn't known here:"
                + " an import takes a catalogue id or a pinned reference to one of its files" + pinned);
    }

    /**
     * Puts a model file the caller has on disk ({@code file}: one an app ships in its bundle, say) into the Hugging Face
     * cache, in the layout a pull leaves, so that this hub, {@code fornax}, the shared server and Python's tools find
     * it without downloading it: {@code blobs/<sha256>}, its snapshot entry {@code snapshots/<commit>/<path>} linked to
     * it (a copy where links fail), under the same lock a pull of it takes, so a pull and an import of one file never
     * race. Only bytes that are the catalogue's are placed: the repo, commit, path and sha256 are the part's pin in this
     * hub's catalogue ({@link #importable}), never the caller's. The file is cloned into {@code blobs/<sha256>.incomplete}
     * where the cache's file system can (a reflink on Btrfs or XFS, a clone on APFS: no room taken, and the cache's
     * file is its own), else streamed into it; either way hashed as the cache has it, and moved into place only when
     * the hash matches. Never a hard link: an app's file is often read-only, signed, or on another volume, and a hard
     * link would share its inode, so a change to either would be a change to both.
     *
     * <p>What is in the cache already decides, and is said ({@link ImportResult#outcome}):
     * {@link org.fornax4j.api.ModelImport.Outcome#PRESENT} for the entry linked to the blob of its sha256 (or a copy of
     * the blob's size, where links fail), found with a stat of each folder on the way ({@link CacheLayout#refuseLinkedFolders}),
     * of the blob and of the entry, and the entry's link read, never the file's bytes or the blob's: an app may import its
     * file at every start; {@code WRONG} for an entry linked to another blob, or a copy of another size or hash;
     * {@code OTHER} for something there that isn't a file of the layout (a folder, a link out of the blobs). Those two are
     * left as they are, and nothing is written. A blob of the sha256 already there with no entry (another commit's) is
     * linked, as a pull links it, and is {@code WRITTEN} with no bytes. A set of several files takes the one whose name
     * the file has; else name it by its pinned reference. {@code placed} is told the bytes copied or hashed so far, on
     * this thread; an interrupt stops it, leaving nothing.
     *
     * @throws IllegalArgumentException an {@link ImportPathException} for a file that isn't named by an absolute path,
     *                                  isn't there, isn't a regular file (a folder) or can't be read; for a part the catalogue doesn't pin to a commit
     *                                  and sha256; and for a set of several files none or several of which have its name
     * @throws HubException ({@link HubException.Reason#CHECKSUM_MISMATCH}) for a file whose bytes aren't the
     *                      catalogue's, and nothing is left of it; {@link HubException.Reason#CACHE_NOT_WRITABLE} for a
     *                      folder below the cache's root that is a link, or a cache that can't be written (any
     *                      other failure of the disk, but the file's own, which is an {@link ImportPathException}: an
     *                      import never fails as the Hub not reached, {@code hub_unreachable}, as a pull's I/O does);
     *                      {@link HubException.Reason#DISK_SPACE} where a copy wouldn't leave the hub's reserve free
     * @throws java.util.concurrent.CancellationException once interrupted
     */
    @SuppressWarnings("try")   // the lock is held for the block, not used in it
    public ImportResult importFile(ModelSet set, Path file, java.util.function.LongConsumer placed) throws IOException {
        Objects.requireNonNull(set, "set");
        Objects.requireNonNull(placed, "placed");
        requireImportable(file);
        Source s = importPart(set, file).primary();
        if (!s.pinned())
            throw new IllegalArgumentException(set.id() + ": Fornax4j's catalogue doesn't pin " + s.repo() + " " + s.file()
                    + " to a commit and sha256, so a file can't be checked against it");
        cache.refuseLinkedFolders(s.repo(), s.revision(), s.file());
        Inspected first = inspect(s);   // without the lock, which a file in place never needs
        if (first.settled()) return first.result(set, s);
        Cancel cancel = new Cancel();
        try (BlobLock lock = BlobLock.acquire(cache.lock(s.repo(), s.sha256()), cancel, () -> {})) {
            cache.refuseLinkedFolders(s.repo(), s.revision(), s.file());   // again: it may have waited for a pull
            Inspected now = inspect(s);
            if (now.found() == Found.HASH_ENTRY) now = hashed(s, now.at(), cancel);
            if (now.settled()) return now.result(set, s);
            Path blob = cache.blob(s.repo(), s.sha256());
            boolean blobThere = Files.isRegularFile(blob, LinkOption.NOFOLLOW_LINKS);
            long size = blobThere ? sizeOf(blob) : sizeOf(file);
            long[] written = {0};
            Path entry;
            try {
                entry = place(s, s.revision(), s.sha256(), size, false,
                        incomplete -> written[0] = writeImport(set, s, file, incomplete, size, placed, cancel), n -> cancel.check());
            } catch (IOException | RuntimeException | Error e) {
                prune(s.repo());   // nothing left of it: not even the folders it made
                throw e;
            }
            return new ImportResult(org.fornax4j.api.ModelImport.Outcome.WRITTEN, set, s, entry, written[0],
                    blobThere ? describe(s) + ": linked into its snapshot, to the blob of its sha256 already in the cache"
                            : describe(s) + ": placed in the cache, its sha256 checked"
                            + (written[0] == 0 ? " (a clone of the file, which takes no room of its own)" : ""));
        } catch (HubException e) {
            throw e;
        } catch (IOException e) {   // the file to read, or the cache to write: never the Hub's, which an import doesn't ask
            if (Files.isReadable(file) && Files.isRegularFile(file)) throw new HubException(Reason.CACHE_NOT_WRITABLE, s.repo(),
                    "the cache can't be written: " + cache.root() + ": " + CacheLayout.why(e), e);
            throw new ImportPathException(file + " can't be read here: " + CacheLayout.why(e), e);
        }
    }

    /**
     * Refuses a file {@link #importFile} wouldn't take, before anything is read or written: one not named by an absolute
     * path, not there, a folder, or not a regular file (a link to one is followed).
     *
     * @throws ImportPathException saying which
     */
    public static void requireImportable(Path file) {
        Objects.requireNonNull(file, "file");
        if (!file.isAbsolute()) throw new ImportPathException("the file to import is named by an absolute path, not " + file);
        java.nio.file.attribute.BasicFileAttributes a;
        try { a = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class); }
        catch (NoSuchFileException e) { throw new ImportPathException("there is no file at " + file, e); }
        catch (IOException e) { throw new ImportPathException(file + " can't be read here: " + CacheLayout.why(e), e); }
        if (a.isDirectory()) throw new ImportPathException(file + " is a folder: an import takes one model file");
        if (!a.isRegularFile()) throw new ImportPathException(file + " isn't a regular file: an import takes one model file");
    }

    /**
     * {@link #importFile}'s refusal of the file itself, not of the name or the set: one not named by an absolute path,
     * not there, not a regular file, or one that can't be read. Its own type so that a server tells it apart from a
     * name it can't import ({@code invalid_path}), and only once its gate has let the import through, so a caller it
     * refuses learns nothing of the server's files.
     */
    public static final class ImportPathException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        ImportPathException(String message) { super(message); }

        ImportPathException(String message, Throwable cause) { super(message, cause); }
    }

    /** The set's part a file is: its only one, else the one whose file has the file's name. */
    private static Part importPart(ModelSet set, Path file) {
        List<Part> parts = set.parts();
        if (parts.size() == 1) return parts.get(0);
        String name = file.getFileName().toString();
        List<Part> named = parts.stream().filter(p -> p.primary().fileName().equals(name)).toList();
        if (named.size() == 1) return named.get(0);
        throw new IllegalArgumentException(set.id() + " has " + parts.size() + " files, " + (named.isEmpty() ? "none" : "several")
                + " of them named " + name + ": import each by its pinned reference, " + String.join(", ", parts.stream()
                .map(p -> new ModelRef(p.primary().repo(), p.primary().revision(), p.primary().file()).toString()).toList()));
    }

    /** "org/name file at <commit>". */
    private static String describe(Source s) { return s.repo() + " " + s.file() + " at " + s.revision(); }

    /** What {@link #inspect} finds of an import's file in the cache. */
    private enum Found {
        /** Its entry and blob are there, whole. */
        PRESENT,
        /** An entry or blob of another file is in its place. */
        WRONG,
        /** Something that isn't a file of the cache's layout is in its place. */
        OTHER,
        /** A copy of its size is there, where links fail, with no blob of its sha256 to say it is the file: to hash. */
        HASH_ENTRY,
        /** Nothing in its place, or only its blob or only its entry's link: to place. */
        PLACE
    }

    /** What an import found, where ({@code at}), in words. */
    private record Inspected(Found found, Path at, String message) {
        boolean settled() { return found == Found.PRESENT || found == Found.WRONG || found == Found.OTHER; }

        ImportResult result(ModelSet set, Source s) {
            return new ImportResult(org.fornax4j.api.ModelImport.Outcome.valueOf(found.name()), set, s, at, 0, message);
        }
    }

    /**
     * What is in the cache of an import's file, from stats and the entry's link alone, never a file's bytes: its blob
     * ({@code blobs/<sha256>}) and its snapshot entry. A blob that is there is the file (it is named by its hash, and only
     * moved into place checked), as a pull's plan takes it.
     */
    private Inspected inspect(Source s) throws IOException {
        String repo = s.repo();
        Path entry = cache.snapshotFile(repo, s.revision(), s.file()), blob = cache.blob(repo, s.sha256());
        var b = attributes(blob);
        if (b != null && !b.isRegularFile())
            return new Inspected(Found.OTHER, blob, describe(s) + ": its blob, " + blob.getFileName() + ", isn't a file;"
                    + " it is left as it is");
        var e = attributes(entry);
        if (e == null) return new Inspected(Found.PLACE, entry, "");
        if (e.isSymbolicLink()) {
            Path target = cache.blobOf(repo, entry);   // null for a link out of the repo's blobs
            String name = target == null ? null : target.getFileName().toString();
            if (name == null || !CacheLayout.isSha256(name) && !name.matches("[0-9a-f]{40}"))
                return new Inspected(Found.OTHER, entry, describe(s) + ": its snapshot entry is a link out of the cache's blobs;"
                        + " it is left as it is");
            if (!name.equals(s.sha256()))
                return new Inspected(Found.WRONG, entry, describe(s) + ": its snapshot entry links to another blob, " + name
                        + ", not the sha256 the catalogue pins, " + s.sha256() + "; it is left as it is");
            if (b == null) return new Inspected(Found.PLACE, entry, "");   // its blob to write
            return new Inspected(Found.PRESENT, entry, describe(s) + ": in the cache already, whole");
        }
        if (e.isRegularFile()) {   // a copy of its blob, where links fail
            if (b == null) return new Inspected(Found.HASH_ENTRY, entry, "");
            if (b.size() == e.size()) return new Inspected(Found.PRESENT, entry, describe(s) + ": in the cache already, whole");
            return new Inspected(Found.WRONG, entry, describe(s) + ": its snapshot entry is a copy of " + e.size()
                    + " bytes, not the " + b.size() + " of its blob; it is left as it is");
        }
        return new Inspected(Found.OTHER, entry, describe(s) + ": its snapshot entry isn't a file or a link to its blob;"
                + " it is left as it is");
    }

    /** A copy found with no blob to say what it is ({@link Found#HASH_ENTRY}), hashed: present, or wrong. */
    private static Inspected hashed(Source s, Path entry, Cancel cancel) throws IOException {
        HubHttp.Digest d = HubHttp.Digest.sha256();
        d.hash(entry, cancel, n -> {});
        if (d.matches(s.sha256())) return new Inspected(Found.PRESENT, entry, describe(s) + ": in the cache already, whole");
        return new Inspected(Found.WRONG, entry, describe(s) + ": its snapshot entry is a copy whose sha256 is " + d.hex()
                + ", not the " + s.sha256() + " the catalogue pins; it is left as it is");
    }

    private static java.nio.file.attribute.BasicFileAttributes attributes(Path p) throws IOException {
        try { return Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException e) { return null; }
    }

    /**
     * An import's {@code .incomplete} file, made whole: a clone of the file where the cache's file system makes one, else
     * a copy, the disk checked for room first; either way hashed, and deleted unless it is the catalogue's bytes.
     *
     * @return the bytes copied: 0 for a clone
     */
    private long writeImport(ModelSet set, Source s, Path from, Path incomplete, long size,
                             java.util.function.LongConsumer placed, Cancel cancel) throws IOException {
        Files.createDirectories(incomplete.getParent());
        Files.deleteIfExists(incomplete);   // what a download stopped left: this makes the whole file
        HubHttp.Digest digest = HubHttp.Digest.sha256();
        long written;
        try {
            // the size it had when checked bounds what is read: a file swapped since (for /dev/zero, a bigger one) is refused
            if (cache.cloner.cloneFile(from, incomplete)) {
                written = 0;
                if (sizeOf(incomplete) != size) throw changed(s, from);
                digest.hash(incomplete, cancel, placed);   // the cache's own file: what is checked is what is placed
            } else {
                requireRoom(set.id(), cache.links() ? size : 2 * size);   // where links fail, its snapshot gets a copy too
                if (CacheLayout.copy(from, incomplete, digest::update, n -> { cancel.check(); placed.accept(n); }, size + 1) != size)
                    throw changed(s, from);
                written = size;
            }
        } catch (IOException | RuntimeException | Error e) {
            Files.deleteIfExists(incomplete);
            throw e;
        }
        if (!digest.matches(s.sha256())) {
            Files.deleteIfExists(incomplete);
            throw new HubException(Reason.CHECKSUM_MISMATCH, s.repo(), from.getFileName() + " isn't " + describe(s)
                    + ": its sha256 isn't the " + s.sha256() + " Fornax4j's catalogue pins. Nothing was placed.");
        }
        return written;
    }

    /** A file whose size isn't the one it had when {@link #importFile} checked it: not the bytes checked, so refused. */
    private static HubException changed(Source s, Path from) {
        return new HubException(Reason.CHECKSUM_MISMATCH, s.repo(), from.getFileName() + " isn't " + describe(s)
                + ": it changed while it was imported, its size no longer the one it had. Nothing was placed.");
    }

    /**
     * Refuses a plan the disk hasn't room for, before anything is downloaded: what it would download (and, where the
     * cache's disk can't link, copy into a snapshot too) must leave the hub's reserve ({@link Builder#reserveBytes})
     * free. A pull checks this itself; this is for a caller that wants the refusal before it starts one in the background.
     *
     * @throws HubException ({@link Reason#DISK_SPACE}) when it hasn't
     */
    public void checkDisk(PullPlan plan) throws IOException {
        if (plan.complete()) return;   // before the links probe, which writes: a read-only cache with it all is fine
        long need = plan.bytesToDownload();
        if (!cache.links())   // each file fetched is copied into its snapshot too, beside its blob
            need += plan.items().stream().filter(PullPlan.Item::needed).mapToLong(i -> Math.max(0, i.size())).sum();
        requireRoom(plan.set().id(), need);
    }

    /** Refuses {@code need} more bytes in the cache where they wouldn't leave the hub's reserve free: a pull's, an import's. */
    private void requireRoom(String id, long need) throws IOException {
        if (need <= 0) return;
        Files.createDirectories(cache.root());
        long free;
        try { free = freeSpace.applyAsLong(cache.root()); }
        catch (UncheckedIOException e) { throw e.getCause(); }
        if (free - need < reserveBytes)
            throw new HubException(Reason.DISK_SPACE, null, id + " needs " + bytes(need) + " more in "
                    + cache.root() + ", which has " + bytes(free) + " free" + (reserveBytes > 0 ? " (and Fornax keeps " + bytes(reserveBytes) + " free)" : "")
                    + ". Free some space, evict a model, or point HF_HUB_CACHE at a bigger disk.");
    }

    /**
     * What a pull of the set would still download, from the disk alone and the catalogue's pins, asking the Hub
     * nothing: {@link #plan}'s own rule ({@link #planPart}), with each file not on disk taken as its source pins it (its
     * commit and SHA-256, which a download is checked against) at the size the catalogue gives it
     * ({@link CatalogueFigures}). So a pinned file whose blob is in the cache counts none (a pull only links it), and one
     * an interrupted download left part of counts what is missing (a pull resumes it). 0 for a set wholly on disk.
     * Empty where a part not on disk isn't pinned, or the catalogue has no size for it: a set the catalogue doesn't have.
     */
    public OptionalLong toDownload(ModelSet set) {
        long need = 0;
        for (Part p : set.parts()) {
            PullPlan.Item item;
            try { item = planPart(p, FornaxHub::pinnedFile); }
            catch (IOException e) { throw new UncheckedIOException(e); }   // the pins' Remote throws none
            if (item == null) return OptionalLong.empty();
            need += item.bytesToDownload();
        }
        return OptionalLong.of(need);
    }

    /** A source's file as its pins say it, at the catalogue's size; null for one not pinned, or of no known size. */
    private static RemoteFile pinnedFile(Source s) {
        if (!s.pinned()) return null;
        OptionalLong size = CatalogueFigures.bytes(s.repo(), s.revision(), s.file());
        return size.isEmpty() ? null : new RemoteFile(s, s.revision(), s.sha256(), size.getAsLong());
    }

    /**
     * The bytes free on the disk the cache is on ({@link #cacheRoot}, or the nearest folder above it that exists, where
     * it doesn't yet), as a pull's {@link #checkDisk} reads them; -1 where they can't be read.
     */
    public long freeBytes() {
        Path at = cache.root().toAbsolutePath();
        while (at != null && !Files.isDirectory(at)) at = at.getParent();
        if (at == null) return -1;
        try { return freeSpace.applyAsLong(at); }
        catch (UncheckedIOException e) { return -1; }
    }

    /** The usable bytes on the disk of {@code folder}, which exists. */
    private static long usableSpace(Path folder) {
        try { return Files.getFileStore(folder).getUsableSpace(); }
        catch (IOException e) { throw new UncheckedIOException(folder + ": " + e.getMessage(), e); }
    }

    /**
     * Whether a pull that downloads this many bytes would find room, by {@link #checkDisk}'s rule: none to download
     * always does; else the free bytes ({@link #freeBytes}) less them must leave the hub's reserve
     * ({@link Builder#reserveBytes}). A cache whose disk can't link a blob into its snapshot copies it there as well,
     * which this doesn't count (telling would write a probe into the cache); {@link #checkDisk} does.
     */
    public boolean hasRoom(long downloadBytes) {
        if (downloadBytes <= 0) return true;
        long free = freeBytes();
        return free >= 0 && free - downloadBytes >= reserveBytes;
    }

    /**
     * Deletes what interrupted downloads of the set's parts left in the cache (their partial files and notes), so a
     * cancelled download leaves nothing behind; a part another pull is downloading now (in this process or another)
     * is left to it. Complete files, and parts on disk, are never touched.
     *
     * @return the bytes deleted
     */
    public long discardPartial(ModelSet set) throws IOException {
        long freed = 0;
        for (Part p : set.parts())
            for (Source s : p.sources())
                for (CacheLayout.Pending pending : cache.pendings(s.repo()))
                    if (isOf(pending, s)) freed += discard(s.repo(), pending.etag()).bytesFreed();   // one being downloaded is left
        return freed;
    }

    /**
     * Every interrupted download in the Hugging Face cache, from Fornax's {@code .pending} notes, by repo and then blob.
     * One a pull is downloading now is listed too, as {@link PartialDownload#downloading}; a note whose partial file is
     * gone, and that no pull holds, is a stale one and isn't listed. {@link PartialDownload#bytesSoFar} is what had
     * arrived when the file was looked at.
     */
    public List<PartialDownload> partials() throws IOException {
        List<PartialDownload> out = new ArrayList<>();
        for (String repo : HfCache.repos(cache.root().resolve(".locks")))
            for (CacheLayout.Pending p : cache.pendings(repo)) {
                boolean downloading = isLocked(repo, p.etag());
                Path incomplete = cache.incomplete(repo, p.etag());
                if (!downloading && !Files.isRegularFile(incomplete)) continue;
                out.add(new PartialDownload(repo, p.path(), p.etag(), sizeOrZero(incomplete), p.size(), downloading));
            }
        return out;
    }

    /**
     * Deletes the interrupted download {@code etag} of {@code repo} (as {@link #partials} lists it): its partial file and
     * its note. Nothing is deleted while a pull is downloading it ({@link Removal#downloading}), nor when {@code repo}
     * has no such partial download.
     *
     * @throws IllegalArgumentException when {@code repo} isn't a repo's name ({@code "org/name"})
     */
    public Removal discardPartial(String repo, String etag) throws IOException {
        requireRepo(repo);
        // etag names files: only one the repo's notes give is used, never the caller's string as it came
        for (CacheLayout.Pending p : cache.pendings(repo)) if (p.etag().equals(etag)) return discard(repo, p.etag());
        return new Removal(0, List.of(), false);
    }

    /** Deletes one partial download and its note, under its blob's lock; {@link Removal#busy} while a pull holds it. */
    private Removal discard(String repo, String etag) throws IOException {
        try (BlobLock lock = BlobLock.tryAcquire(cache.lock(repo, etag))) {
            if (lock == null) return Removal.busy();
            Path incomplete = cache.incomplete(repo, etag);
            long size = sizeOrZero(incomplete);
            boolean gone = Files.deleteIfExists(incomplete);
            Files.deleteIfExists(cache.pending(repo, etag));
            return gone ? new Removal(size, List.of(incomplete), false) : new Removal(0, List.of(), false);
        }
    }

    /** Whether a pull, in this process or another, holds the blob's lock now. */
    private boolean isLocked(String repo, String etag) throws IOException {
        try (BlobLock lock = BlobLock.tryAcquire(cache.lock(repo, etag))) { return lock == null; }
    }

    /**
     * Deletes {@code path} of {@code repo} from the Hugging Face cache: its entry in every snapshot of the repo, then the
     * blob they linked to unless an entry for another path, in any snapshot, still links it (then 0 bytes are freed). For
     * a file that isn't a catalogue set's, such as a GGUF whose header can't be read; a set's files go with
     * {@link #evict}. Nothing is deleted while a pull is downloading the blob ({@link Removal#downloading}). Files in
     * model folders are never touched, nor a copy into a snapshot not yet whole ({@code <path>.copying}: a pull may be
     * making it). Where links fail, an entry is a copy that names no blob, so its blob is found by size ({@link #copiedBlobs}). A model
     * card ({@link ModelCard#FILE}) that would be all that is left of a snapshot goes too ({@link #cardsLeftAlone}).
     *
     * @throws IllegalArgumentException when {@code repo} isn't a repo's name, or {@code path} isn't a relative path in
     *                                  it ({@code ..}, absolute, empty), or leads out of its snapshot through a link
     */
    public Removal deleteFile(String repo, String path) throws IOException {
        requireRepo(repo);
        List<Path> entries = new ArrayList<>(entriesOf(repo, path));
        entries.addAll(cardsLeftAlone(repo, entries));
        Set<Path> blobs = new LinkedHashSet<>();
        for (Path e : entries) {   // a blob is named by its etag: a link to blobs/<etag>.incomplete names no blob, and its lock isn't the pull's
            Path b = cache.blobOf(repo, e);
            if (b != null && b.getFileName().toString().indexOf('.') < 0) blobs.add(b);
        }
        List<BlobLock> locks = new ArrayList<>();
        try {
            for (Path b : blobs) {
                BlobLock lock = BlobLock.tryAcquire(cache.lock(repo, b.getFileName().toString()));
                if (lock == null) return Removal.busy();
                locks.add(lock);
            }
            long freed = 0;
            List<Path> removed = new ArrayList<>();
            Set<Long> copySizes = new HashSet<>();
            for (Path e : entries) {
                long size = copyBytes(e);
                if (isCopy(e)) copySizes.add(sizeOrZero(e));
                if (Files.deleteIfExists(e)) { freed += size; removed.add(e); }
            }
            Set<Path> stillUsed = blobsLinked(repo, Set.of());
            for (Path b : blobs) {
                if (stillUsed.contains(b)) continue;
                long size = copyBytes(b);   // 0 when a deduplicating tool hard-linked it to a file elsewhere
                if (Files.deleteIfExists(b)) { freed += size; removed.add(b); }
            }
            Removal copied = copiedBlobs(repo, copySizes, stillUsed);
            freed += copied.bytesFreed();
            removed.addAll(copied.removed());
            prune(repo);
            return new Removal(freed, removed, false);
        } finally {
            for (BlobLock lock : locks) lock.close();
        }
    }

    /**
     * The blobs that copies just deleted were made from, where links fail (#744). A copy names no blob, and finding its
     * blob by content would mean hashing files of many GB, so the size is the key: a blob goes when its size is a
     * deleted copy's, no snapshot entry links it, and no copy left in the repo has that size (that copy may be of it).
     * Each goes under its lock; one a pull holds is left.
     */
    private Removal copiedBlobs(String repo, Set<Long> copySizes, Set<Path> linked) throws IOException {
        Path dir = cache.blobs(repo);
        if (copySizes.isEmpty() || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return new Removal(0, List.of(), false);
        Set<Long> sizes = new HashSet<>(copySizes);
        for (Path e : cache.snapshotEntries(repo)) if (isCopy(e)) sizes.remove(sizeOrZero(e));
        List<Path> candidates;
        try (Stream<Path> l = Files.list(dir)) {   // a blob is named by its etag: .incomplete files are a pull's
            candidates = l.filter(b -> b.getFileName().toString().indexOf('.') < 0 && !linked.contains(b)
                    && Files.isRegularFile(b, LinkOption.NOFOLLOW_LINKS)).sorted().toList();
        }
        long freed = 0;
        List<Path> removed = new ArrayList<>();
        for (Path b : candidates) {
            if (!sizes.contains(sizeOrZero(b))) continue;
            try (BlobLock lock = BlobLock.tryAcquire(cache.lock(repo, b.getFileName().toString()))) {
                if (lock == null) continue;
                long size = copyBytes(b);   // 0 when a deduplicating tool hard-linked it to a file elsewhere
                if (Files.deleteIfExists(b)) { freed += size; removed.add(b); }
            }
        }
        return new Removal(freed, removed, false);
    }

    /** Whether a snapshot entry is a copy of its blob, as where links fail: a file, not a link. */
    private static boolean isCopy(Path entry) { return Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS); }

    /**
     * {@code path}'s entry in each snapshot of {@code repo} that has one. The path comes from outside (an HTTP body, by
     * way of a server), so it is checked: relative, no {@code .} or {@code ..} step, and no link on the way out of the
     * snapshot (the entry itself is a link, to its blob, and isn't followed).
     */
    private List<Path> entriesOf(String repo, String path) throws IOException {
        requireRelative(path);
        if (path.endsWith(HfCache.COPYING)) return List.of();   // not a repo's file: a copy a pull may be making, unlocked
        Path snaps = cache.snapshots(repo);
        if (!Files.isDirectory(snaps, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Path> out = new ArrayList<>();
        try (Stream<Path> l = Files.list(snaps)) {
            for (Path snap : l.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).sorted().toList()) {
                Path entry = snap.resolve(path).normalize();
                if (!entry.startsWith(snap) || !Files.exists(entry, LinkOption.NOFOLLOW_LINKS)) continue;
                if (!entry.getParent().toRealPath().startsWith(snap.toRealPath()))
                    throw new IllegalArgumentException(path + " leads out of " + repo + "'s snapshot through a link");
                if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) out.add(entry);
            }
        }
        return out;
    }

    /**
     * The model cards ({@link ModelCard#FILE}) that would be all that is left of their snapshots once {@code entries}
     * go: a card is pulled beside a model ({@link #pullCard}) and says nothing without it, so it goes with the model's
     * last file rather than keep the repo in the cache for ever, as {@code hf cache rm} takes a revision whole (#758).
     */
    private List<Path> cardsLeftAlone(String repo, List<Path> entries) throws IOException {
        Path snaps = cache.snapshots(repo);
        Set<Path> going = new HashSet<>(entries), out = new LinkedHashSet<>();
        for (Path e : entries) {
            Path snap = snaps.resolve(snaps.relativize(e).getName(0)), card = snap.resolve(ModelCard.FILE);
            if (going.contains(card) || !Files.exists(card, LinkOption.NOFOLLOW_LINKS)) continue;
            try (Stream<Path> w = Files.walk(snap)) {
                if (w.filter(p -> !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).allMatch(p -> going.contains(p) || p.equals(card)))
                    out.add(card);
            }
        }
        return List.copyOf(out);
    }

    private static final Pattern REPO = Pattern.compile("[\\w.-]+/[\\w.-]+");

    private static void requireRepo(String repo) {
        if (repo == null || !REPO.matcher(repo).matches() || Stream.of(repo.split("/")).anyMatch(s -> s.equals(".") || s.equals("..")))
            throw new IllegalArgumentException("not a repo's name (org/name): " + repo);
    }

    private static void requireRelative(String path) {
        if (path == null || path.isEmpty() || path.startsWith("/") || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0
                || path.indexOf('\0') >= 0
                || Stream.of(path.split("/", -1)).anyMatch(s -> s.isEmpty() || s.equals(".") || s.equals("..")))
            throw new IllegalArgumentException("not a file's path in a repo: " + path);
    }

    /** Builds the {@link PullProgress} events, with the set's totals and the rate. */
    private static final class Progress {
        private final ModelSet set;
        private final PullListener listener;
        private final List<PullPlan.Item> items;
        private final long[] done;
        private final long setTotal;
        private long startNanos = -1, transferred, lastEvent;

        Progress(ModelSet set, PullListener listener, PullPlan plan) {
            this.set = set;
            this.listener = listener;
            this.items = plan.items();
            this.done = new long[items.size()];
            this.setTotal = plan.bytesTotal();
            for (int i = 0; i < items.size(); i++) if (items.get(i).needed()) done[i] = items.get(i).bytesOnDisk();
        }

        /** A download of part {@code i} begins with {@code onDisk} bytes already there, which don't count toward the rate. */
        void started(int i, long onDisk) { done[i] = onDisk; }

        void event(int i, Phase phase, long bytes, long total, boolean always) {
            if (phase == Phase.DOWNLOADING) {
                if (startNanos < 0) startNanos = System.nanoTime();
                if (bytes > done[i]) transferred += bytes - done[i];   // less: the server restarted the file from 0
            }
            if (items.get(i).needed() && phase != Phase.COPYING) done[i] = bytes;   // a copy's bytes aren't the download's
            long now = System.nanoTime();
            boolean phaseEvent = phase != Phase.DOWNLOADING && phase != Phase.WAITING && phase != Phase.COPYING;
            if (!always && !phaseEvent && now - lastEvent < PROGRESS_EVERY_NANOS) return;
            lastEvent = now;
            double rate = startNanos < 0 ? 0 : transferred / Math.max(1e-3, (now - startNanos) / 1e9);
            long setDone = 0;
            for (int k = 0; k < items.size(); k++) if (items.get(k).needed()) setDone += done[k];
            listener.progress(new PullProgress(set, items.get(i).part(), i, items.size(), phase, bytes, total, setDone, setTotal, rate));
        }
    }

    /**
     * The cross-process lock on one blob: a file lock on {@code .locks/<repo>/<etag>.lock}. Another JVM holding it, or
     * another thread of this one, means the blob is being downloaded: poll until it is free, then re-check the blob,
     * which the other pull has usually finished by then.
     *
     * <p>Threads of this JVM are kept apart by {@link #HELD} before any channel is opened, because closing a channel
     * on a file drops every lock the process holds on it (see {@link FileLock}): a thread that opened the file only to
     * find it locked would, on closing, free the downloading thread's lock for other processes.
     */
    private record BlobLock(Path key, FileChannel channel, FileLock lock) implements AutoCloseable {
        private static final Set<Path> HELD = ConcurrentHashMap.newKeySet();

        static BlobLock acquire(Path path, Cancel cancel, Runnable waiting) throws IOException {
            while (true) {
                BlobLock l = tryAcquire(path);
                if (l != null) return l;
                waiting.run();
                cancel.sleep(LOCK_POLL);
            }
        }

        /** The lock, or null when another thread or process holds it. */
        static BlobLock tryAcquire(Path path) throws IOException {
            Path key = path.toAbsolutePath().normalize();
            if (!HELD.add(key)) return null;   // another thread of this JVM has it
            FileChannel ch = null;
            try {
                Files.createDirectories(path.getParent());
                ch = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock l = ch.tryLock();
                if (l != null) return new BlobLock(key, ch, l);
                ch.close();   // another process has it; no thread of this one does, so closing frees nothing
                HELD.remove(key);
                return null;
            } catch (IOException | RuntimeException | Error e) {
                try { if (ch != null) ch.close(); } finally { HELD.remove(key); }
                throw e;
            }
        }

        @Override public void close() throws IOException {
            try { lock.release(); } finally { try { channel.close(); } finally { HELD.remove(key); } }
        }
    }

    // ---- evict ----

    /**
     * {@link #evict(ModelSet, Collection)}, keeping files that other sets in the catalogue on disk use, and the
     * fine-tunes kept here ({@link #savedSets}). A fine-tune's manifest goes with its files, so its reference no longer
     * names a set.
     */
    public Eviction evict(ModelSet set) throws IOException {
        Eviction e = evict(set, others());
        if (set.fineTune() != null) fineTunes.forget(set);
        return e;
    }

    /** The sets an eviction keeps shared files for: the catalogue's, and the fine-tunes kept here. */
    private List<ModelSet> others() {
        List<ModelSet> all = new ArrayList<>(catalogue);
        all.addAll(savedSets());
        return all;
    }

    /**
     * Removes the set's files from the Hugging Face cache. For each part, only the source it resolves to there (the
     * one {@link #find} and {@link #status} report) is removed, not the same file published in its other sources'
     * repos, which Fornax did not pull for this set: that source's entries in every snapshot of its repo, then each blob
     * they pointed at unless another snapshot entry still points at it (a pinned source's blob of its sha256 counts as
     * pointed at: where links fail, the entry is a copy, and a pull stopped while copying leaves only the blob). Any
     * partial download a Fornax pull left of the part, from whichever source, goes too. A part
     * is kept whole when a set in {@code others} that is on disk (has a part present that this set doesn't share)
     * uses the same file: evicting ACE-Step turbo keeps the VAE that ACE-Step XL, also downloaded, needs. A set's
     * optional group counts as a set of its own here ({@link ModelSet#group}), kept for while it is on disk. A set all of
     * whose files this one shares (ACE-Step turbo, evicting ACE-Step) isn't kept whole, so call
     * {@link #planEviction} first to see which sets would break.
     * Files in model folders are never touched. A blob another pull is downloading (its lock is held) is left, and so
     * is a copy into a snapshot that a pull is making where links fail. A model card ({@link ModelCard#FILE}) left alone
     * in a snapshot goes with the last file ({@link #cardsLeftAlone}), as {@link #deleteFile} does.
     */
    @SuppressWarnings("try")
    public Eviction evict(ModelSet set, Collection<ModelSet> others) throws IOException {
        Doomed d = doomed(set, others);
        List<Path> removed = new ArrayList<>();
        long freed = 0;
        Map<String, Set<Path>> candidates = new LinkedHashMap<>();
        for (String repo : d.repos()) candidates.put(repo, new LinkedHashSet<>());
        for (PinnedBlob b : d.pinnedBlobs()) candidates.get(b.repo()).add(b.blob());
        for (Entry e : d.entries()) {
            if (e.blob() != null) candidates.get(e.repo()).add(e.blob());
            else freed += copyBytes(e.path());
            if (Files.deleteIfExists(e.path())) removed.add(e.path());
        }
        for (PartCopy c : d.partCopies()) {   // under its blob's lock: a live pull's copy is left to it
            List<BlobLock> locks = new ArrayList<>();
            try {
                for (String etag : c.etags()) {
                    BlobLock lock = BlobLock.tryAcquire(cache.lock(c.repo(), etag));
                    if (lock == null) break;
                    locks.add(lock);
                }
                if (locks.size() < c.etags().size()) continue;
                long size = sizeOrZero(c.path());
                if (Files.deleteIfExists(c.path())) { freed += size; removed.add(c.path()); }
            } finally {
                for (BlobLock lock : locks) lock.close();
            }
        }
        for (Partial p : d.partials()) {   // partial downloads are Fornax's own (its .pending notes), from any source
            Removal r = discard(p.repo(), p.etag());
            freed += r.bytesFreed();
            removed.addAll(r.removed());
        }
        for (var e : candidates.entrySet()) {
            String repo = e.getKey();
            Set<Path> stillUsed = blobsLinked(repo, Set.of());
            for (Path blob : e.getValue()) {
                if (stillUsed.contains(blob) || !Files.isRegularFile(blob)) continue;
                try (BlobLock lock = BlobLock.tryAcquire(cache.lock(repo, blob.getFileName().toString()))) {
                    if (lock == null) continue;
                    long size = copyBytes(blob);   // 0 when a deduplicating tool hard-linked it to a file elsewhere
                    if (Files.deleteIfExists(blob)) { freed += size; removed.add(blob); }
                }
            }
            prune(repo);
        }
        return new Eviction(set, freed, removed, d.kept());
    }

    /** {@link #planEviction(ModelSet, Collection)} against the sets in the catalogue and the fine-tunes kept here. */
    public EvictionPlan planEviction(ModelSet set) throws IOException { return planEviction(set, others()); }

    /**
     * What {@link #evict(ModelSet, Collection) evict(set, others)} would delete, and which sets in {@code others} that
     * are complete on disk would lose a file to it, without deleting anything. An app removing a model can name those
     * sets and ask before it evicts. A file another pull holds the lock of (a blob or copy it is making) is listed,
     * though evict leaves it while that pull runs.
     */
    public EvictionPlan planEviction(ModelSet set, Collection<ModelSet> others) throws IOException {
        Doomed d = doomed(set, others);
        List<Path> files = new ArrayList<>();
        long bytes = 0;
        Set<Path> entries = new HashSet<>();
        Map<String, Set<Path>> blobs = new LinkedHashMap<>();
        for (Entry e : d.entries()) {
            files.add(e.path());
            entries.add(e.path());
            if (e.blob() != null) blobs.computeIfAbsent(e.repo(), r -> new LinkedHashSet<>()).add(e.blob());
            else bytes += copyBytes(e.path());
        }
        for (PinnedBlob b : d.pinnedBlobs()) blobs.computeIfAbsent(b.repo(), r -> new LinkedHashSet<>()).add(b.blob());
        for (var e : blobs.entrySet()) {
            Set<Path> stillUsed = blobsLinked(e.getKey(), entries);
            for (Path blob : e.getValue()) {
                if (stillUsed.contains(blob) || !Files.isRegularFile(blob)) continue;
                files.add(blob);
                bytes += copyBytes(blob);
            }
        }
        for (PartCopy c : d.partCopies()) {
            files.add(c.path());
            bytes += sizeOrZero(c.path());
        }
        for (Partial p : d.partials()) {
            Path incomplete = cache.incomplete(p.repo(), p.etag());
            if (!Files.isRegularFile(incomplete)) continue;
            files.add(incomplete);
            bytes += sizeOrZero(incomplete);
        }
        List<ModelSet> breaks = new ArrayList<>();
        for (ModelSet o : othersAndGroups(set, others)) {
            boolean loses = o.parts().stream().anyMatch(op -> lost(op, d.gone()));
            if (loses && status(o).available()) breaks.add(o);
        }
        return new EvictionPlan(set, files, bytes, d.kept(), breaks);
    }

    /** What an eviction deletes, found before deleting anything, for {@link #evict} to delete and {@link #planEviction} to show. */
    private record Doomed(List<Part> kept, Set<Gone> gone, List<Entry> entries, Set<Partial> partials, Set<String> repos,
                          Set<PinnedBlob> pinnedBlobs, Set<PartCopy> partCopies) {}

    /** A file whose entries go from every snapshot of its repo. */
    private record Gone(String repo, String file) {}

    /** A snapshot entry, and the blob it links to (null for a file copied into the snapshot). */
    private record Entry(String repo, Path path, Path blob) {}

    /** A pinned file's blob, named by its sha256: where links fail, its snapshot entries are copies, which name no blob. */
    private record PinnedBlob(String repo, Path blob) {}

    /** A copy into a snapshot not yet whole, and the etags whose blob locks a pull making it would hold. */
    private record PartCopy(String repo, Path path, Set<String> etags) {}

    /** A partial download Fornax left. */
    private record Partial(String repo, String etag) {}

    private Doomed doomed(ModelSet set, Collection<ModelSet> others) throws IOException {
        List<Part> kept = new ArrayList<>();
        Set<Gone> gone = new LinkedHashSet<>();
        List<Entry> entries = new ArrayList<>();
        Set<Partial> partials = new LinkedHashSet<>();   // two parts with one source find its partial twice
        Set<String> repos = new LinkedHashSet<>();
        Set<PinnedBlob> pinnedBlobs = new LinkedHashSet<>();
        Set<PartCopy> partCopies = new LinkedHashSet<>();   // as partials: two parts with one source find it twice
        for (Part part : set.parts()) {
            if (sharedWithAnother(set, part, others)) { kept.add(part); continue; }
            Optional<Source> resolved = part.sources().stream().filter(s -> cache.find(s).isPresent()).findFirst()
                    .or(() -> part.sources().stream()   // only its blob: a pull stopped before (or while) linking it
                            .filter(s -> s.pinned() && Files.isRegularFile(cache.blob(s.repo(), s.sha256()))).findFirst());
            if (resolved.isPresent() && gone.add(new Gone(resolved.get().repo(), resolved.get().file()))) {
                Source s = resolved.get();
                String repo = s.repo();
                repos.add(repo);
                Path snaps = cache.snapshots(repo);
                if (Files.isDirectory(snaps)) {
                    try (Stream<Path> l = Files.list(snaps)) {
                        for (Path snap : l.toList()) {
                            Path entry = snap.resolve(s.file());
                            if (Files.exists(entry, LinkOption.NOFOLLOW_LINKS)) entries.add(new Entry(repo, entry, cache.blobOf(repo, entry)));
                        }
                    }
                }
                if (s.sha256() != null) pinnedBlobs.add(new PinnedBlob(repo, cache.blob(repo, s.sha256()).toAbsolutePath().normalize()));
            }
            for (Source s : part.sources()) {
                for (CacheLayout.Pending p : cache.pendings(s.repo())) {
                    if (!isOf(p, s)) continue;
                    partials.add(new Partial(s.repo(), p.etag()));
                    repos.add(s.repo());   // to prune its folder
                }
                for (Path copying : partCopies(s)) {
                    Set<String> etags = copyLocks(s);
                    if (etags.isEmpty()) continue;
                    partCopies.add(new PartCopy(s.repo(), copying, etags));
                    repos.add(s.repo());
                }
            }
        }
        for (String repo : gone.stream().map(Gone::repo).distinct().toList()) {   // a card goes with the model's last file
            List<Path> paths = entries.stream().filter(e -> e.repo().equals(repo)).map(Entry::path).toList();
            for (Path card : cardsLeftAlone(repo, paths)) entries.add(new Entry(repo, card, cache.blobOf(repo, card)));
        }
        return new Doomed(kept, gone, entries, partials, repos, pinnedBlobs, partCopies);
    }

    /** The copies of the source's path into any snapshot of its repo that aren't whole: being made, or left by a killed pull. */
    private List<Path> partCopies(Source s) throws IOException {
        Path snaps = cache.snapshots(s.repo());
        if (!Files.isDirectory(snaps)) return List.of();
        try (Stream<Path> l = Files.list(snaps)) {
            return l.map(snap -> CacheLayout.copying(snap.resolve(s.file())))
                    .filter(c -> Files.isRegularFile(c, LinkOption.NOFOLLOW_LINKS)).toList();
        }
    }

    /**
     * The blob locks to hold to delete a copy of the source's path into a snapshot: a pull copying a file holds its
     * blob's, and keeps the {@code .pending} note naming the etag until the file is linked, so each note's for the path
     * (whichever version it is), and the pinned sha256's. Empty for an unpinned source with no note: then no pull is
     * copying it, but one could start, and the copy is left.
     */
    private Set<String> copyLocks(Source s) {
        Set<String> etags = new LinkedHashSet<>();
        if (s.sha256() != null) etags.add(s.sha256());
        for (CacheLayout.Pending p : cache.pendings(s.repo())) if (p.path().equals(s.file())) etags.add(p.etag());
        return etags;
    }

    /** The blobs of repo that a snapshot entry, other than those in {@code except}, links to. */
    private Set<Path> blobsLinked(String repo, Set<Path> except) throws IOException {
        Set<Path> linked = new HashSet<>();
        for (Path entry : cache.snapshotEntries(repo)) {
            if (except.contains(entry)) continue;
            Path b = cache.blobOf(repo, entry);
            if (b != null) linked.add(b);
        }
        return linked;
    }

    /** Whether the part would be missing once these files go: none of its sources is left in the cache or a model folder. */
    private boolean lost(Part part, Set<Gone> gone) {
        boolean uses = part.sources().stream().anyMatch(s -> gone.contains(new Gone(s.repo(), s.file())));
        if (!uses) return false;
        boolean elsewhere = part.sources().stream()
                .anyMatch(s -> !gone.contains(new Gone(s.repo(), s.file())) && cache.find(s).isPresent());
        return !elsewhere && folders.find(part).isEmpty();
    }

    /**
     * The sets in {@code others} but {@code set}, each with its optional groups as sets of their own
     * ({@link ModelSet#group}): a group's file is kept, or named as broken, for the group on disk, not for its set,
     * which never needs it (removing the prompt upsampler's GGUF by reference while FLUX 3 Image Klein is on disk, #773).
     * The groups of {@code set} itself are left out: removing a set with its groups breaks none of them.
     */
    private static List<ModelSet> othersAndGroups(ModelSet set, Collection<ModelSet> others) {
        List<ModelSet> out = new ArrayList<>();
        for (ModelSet o : others) {
            if (o.id().equals(set.id())) continue;
            out.add(o);
            for (ModelSet.OptionalGroup g : o.optional()) out.add(o.group(g.name()));
        }
        return out;
    }

    private boolean sharedWithAnother(ModelSet set, Part part, Collection<ModelSet> others) {
        for (ModelSet o : othersAndGroups(set, others)) {
            boolean uses = o.parts().stream().anyMatch(op -> overlap(op, part));
            if (!uses) continue;
            boolean onDisk = o.parts().stream()
                    .filter(op -> set.parts().stream().noneMatch(sp -> overlap(sp, op)))
                    .anyMatch(op -> find(op).isPresent());
            if (onDisk) return true;
        }
        return false;
    }

    private static boolean overlap(Part a, Part b) {
        return a.sources().stream().anyMatch(s -> b.uses(s.repo(), s.file()));
    }

    /** Removes empty snapshot directories, and the repo's folder once it has no snapshots and no blobs left. */
    private void prune(String repo) throws IOException {
        Path snaps = cache.snapshots(repo);
        if (Files.isDirectory(snaps)) {
            try (Stream<Path> w = Files.walk(snaps)) {
                for (Path d : w.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).sorted(Comparator.reverseOrder()).toList()) {
                    if (d.equals(snaps)) continue;
                    try { Files.delete(d); } catch (DirectoryNotEmptyException ignored) {}
                }
            }
        }
        Path dir = cache.repoDir(repo);
        if (isEmptyOrMissing(snaps) && isEmptyOrMissing(dir.resolve("blobs"))) {
            deleteTree(dir);
        }
    }

    // ---- small things ----

    private static boolean isEmptyOrMissing(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return true;
        try (Stream<Path> l = Files.list(dir)) { return l.findAny().isEmpty(); }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> w = Files.walk(dir)) {
            for (Path p : w.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    private static boolean isComplete(Path p, long size) {
        return Files.isRegularFile(p) && (size < 0 || sizeOrZero(p) == size);
    }

    private static long sizeOf(Path p) {
        try { return Files.size(p); } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /**
     * The bytes deleting a snapshot entry frees by itself: a copy's size, and 0 for a symlink. A hard link (to its blob,
     * by a deduplicating tool) frees nothing while another name for the file stays, so it counts 0 too; so does a blob
     * such a tool hard-linked to a file elsewhere.
     */
    private static long copyBytes(Path entry) throws IOException {
        if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) return 0;
        try {
            if (((Number) Files.getAttribute(entry, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).intValue() > 1) return 0;
        } catch (UnsupportedOperationException | IllegalArgumentException e) {   // no link count here (Windows): a copy
        } catch (NoSuchFileException e) {
            return 0;
        }
        return sizeOrZero(entry);
    }

    private static long sizeOrZero(Path p) {
        try { return Files.size(p); } catch (NoSuchFileException e) { return 0; } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /** "1.4 GB", "512 MB", "12 KB", "100 B", in powers of 1000 as disks are sold ({@link Sizes#bytes}). */
    static String bytes(long n) { return Sizes.bytes(n); }

    private static boolean envFlag(String name) {
        String v = System.getenv(name);
        return v != null && Set.of("1", "true", "yes", "on").contains(v.trim().toLowerCase(Locale.ROOT));
    }

    /** Settings for a {@link FornaxHub}; each defaults to what {@link #standard()} uses. */
    public static final class Builder {
        private Path cacheRoot;
        private ModelFolders folders;
        private URI endpoint;
        /** The token as each request reads it; null for {@link HubToken#find()}'s, read once as it is built. */
        private java.util.function.Supplier<HubToken.Found> token;
        private HttpClient httpClient;
        private long reserveBytes = 1_000_000_000L;
        private java.util.function.ToLongFunction<Path> freeSpace = FornaxHub::usableSpace;
        private Boolean offline;
        private String offlineWhy;
        /** How the hub is made offline, as a Hub it can't reach says it, where {@link #offline} was given with it; null for the app's. */
        private String goOffline;
        private Duration retryDelay = Duration.ofSeconds(1);
        private Collection<ModelSet> catalogue;
        private Path home;
        private Path sets;

        private Builder() {}

        /** A builder of the same settings, apart from this one. */
        Builder copy() {
            Builder c = new Builder();
            c.cacheRoot = cacheRoot;
            c.folders = folders;
            c.endpoint = endpoint;
            c.token = token;
            c.httpClient = httpClient;
            c.reserveBytes = reserveBytes;
            c.freeSpace = freeSpace;
            c.offline = offline;
            c.offlineWhy = offlineWhy;
            c.goOffline = goOffline;
            c.retryDelay = retryDelay;
            c.catalogue = catalogue;
            c.home = home;
            c.sets = sets;
            return c;
        }

        /**
         * A folder of the app's own, whose {@code sets/} keeps the fine-tunes pulls assemble ({@link FineTunes}), in
         * place of the account's ({@link FornaxHome#sets()}, which {@code FORNAX_HOME} doesn't move, #1261);
         * {@link #sets} wins over it.
         */
        public Builder home(Path home) { this.home = home; return this; }

        /**
         * The fine-tune sets' folder itself, in place of the account's ({@link FornaxHome#sets()}) and of
         * {@code sets/} in {@link #home}: for an app that keeps its sets elsewhere, and the shared server, which names
         * its own ({@link FornaxHome#sharedSets}), not {@link FornaxHome#sets()}, which follows an app's settings.
         */
        public Builder sets(Path sets) { this.sets = java.util.Objects.requireNonNull(sets, "sets"); return this; }

        /**
         * The token in {@code file} alone, read once as the hub is built: none when it is missing, empty or unreadable.
         * Never {@code HF_TOKEN}: the shared server's, its model cache's {@code token} (#1261).
         */
        public Builder tokenFile(Path file) {
            this.token = HubToken.file(java.util.Objects.requireNonNull(file, "file"));
            return this;
        }

        /** The Hugging Face cache to read and pull into (default {@link HfCache#root()}). */
        public Builder cacheRoot(Path root) { this.cacheRoot = root; return this; }

        /** Folders searched after the cache (default {@link ModelFolders#configured()}). */
        public Builder modelFolders(ModelFolders folders) { this.folders = folders; return this; }

        /**
         * The Hub (default {@code HF_ENDPOINT}, else https://huggingface.co): a mirror, or a test server. Its user name
         * and password are dropped ({@link RepoIndex#endpoint(URI)}). One that isn't usable (no host, or an {@code @}
         * after it) doesn't stop the hub being built, or serving what is on disk: each use of the Hub (a listing, a HEAD
         * or a download) throws {@link IllegalArgumentException} with a message that doesn't repeat it, as for an
         * unusable HF_ENDPOINT.
         */
        public Builder endpoint(URI endpoint) { this.endpoint = endpoint; return this; }

        /** The access token for gated or private repos; null for none. Default: {@link HubToken#find()}. */
        public Builder token(String token) { return token(token, null); }

        /**
         * {@link #token(String)}, with where it came from in words, such as "the app's settings": the message of a refusal
         * names it, so that the user knows which token to replace. Null or blank for nowhere worth naming.
         */
        public Builder token(String token, String from) { this.token = HubToken.fixed(token, from); return this; }

        /**
         * A token that may change while the hub is in use, as an app's settings change it: {@code token} is asked as each
         * request to the Hub is made (null or blank: none, for that request), so a new one is used from the next request
         * on, without a new hub. It is called on the threads that download, and must be quick and never throw.
         * {@code from} names where it comes from, as {@link #token(String, String)}'s does.
         */
        public Builder token(java.util.function.Supplier<String> token, String from) {
            java.util.Objects.requireNonNull(token, "token");
            this.token = () -> HubToken.fixed(token.get(), from).get();
            return this;
        }

        /** The HTTP client; it must not follow redirects itself, since the token must not follow the Hub's to the CDN. */
        public Builder httpClient(HttpClient client) {
            if (client.followRedirects() != HttpClient.Redirect.NEVER)
                throw new IllegalArgumentException("the client must not follow redirects (HttpClient.Redirect.NEVER)");
            this.httpClient = client;
            return this;
        }

        /** Free space a pull leaves on the cache's disk; a pull that would leave less fails before it starts (default 1 GB). */
        public Builder reserveBytes(long bytes) { this.reserveBytes = bytes; return this; }

        /**
         * How the bytes free on a folder's disk are read, in place of the disk's own figure: for tests, which mustn't
         * hang on the disk they run on.
         */
        Builder freeSpace(java.util.function.ToLongFunction<Path> freeSpace) {
            this.freeSpace = Objects.requireNonNull(freeSpace, "freeSpace");
            return this;
        }

        /** No network: a pull of a missing part fails at once (default: whether {@code HF_HUB_OFFLINE} is set). */
        public Builder offline(boolean offline) { return offline(offline, null); }

        /**
         * {@link #offline(boolean)}, with what makes it offline in words, such as
         * {@code offline = true in /etc/fornax4j/shared-server.properties}: a refusal for being offline says it, after
         * "needs the Hub, and", so that the user knows what to change. Null for the app's own setting, said as such.
         */
        public Builder offline(boolean offline, String why) {
            this.offline = offline;
            this.offlineWhy = why;
            return this;
        }

        /** The pause before retrying a dropped connection, growing with each try in a row that adds no bytes (default 1 s). */
        public Builder retryDelay(Duration delay) { this.retryDelay = delay; return this; }

        /** The sets {@link FornaxHub#evict(ModelSet)} keeps shared files for (default {@link ModelCatalog#all()}). */
        public Builder catalogue(Collection<ModelSet> sets) { this.catalogue = sets; return this; }

        public FornaxHub build() { return new FornaxHub(this); }
    }

    @Override public String toString() {
        return "FornaxHub[" + cache.root() + (folders.dirs().isEmpty() ? "" : ", folders " + folders.dirs().stream()
                .map(Path::toString).collect(Collectors.joining(", "))) + ", " + http.endpoint() + "]";
    }
}
