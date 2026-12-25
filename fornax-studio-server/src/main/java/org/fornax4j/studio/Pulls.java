package org.fornax4j.studio;

import org.fornax4j.hub.FineTuneRef;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelStatus;
import org.fornax4j.hub.PullPlan;
import org.fornax4j.hub.PullProgress;
import org.fornax4j.hub.PullTask;
import org.fornax4j.hub.RepoIndex;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Getting models from inside the studio: Fornax's catalogue ({@link ModelCatalog}), what of each set is on disk, and
 * downloads through {@link FornaxHub#pullAsync} into the cache the studio reads, so the CLI, Studio and apps share one
 * download path and one cache. The hub checks free disk before downloading anything, resumes an interrupted download
 * and verifies each file's hash.
 *
 * <p>A download belongs to the studio, not to the page that started it: closing the Models window doesn't stop a
 * 20 GB download. Asking for a set that is already downloading watches that download; {@link #cancel} stops it.
 *
 * <p>This computer's side of {@link ModelDownloads}; a Fornax4j Server's is {@link ServerDownloads}.
 */
final class Pulls implements ModelDownloads {
    private final List<ModelSet> sets;
    /** A hub for a token (null: the hub's own, from HF_TOKEN or the token file). */
    private final Function<String, FornaxHub> hubs;
    /** The Hub's address for a gated repo's terms, or null when it isn't usable. */
    private final URI endpoint;
    private final Map<String, Pull> active = new ConcurrentHashMap<>();
    /** The token the desktop app gave from its keychain ({@link #token(String)}); in memory only. */
    private volatile String token;
    /** What is told of each download that completes ({@link #onPulled}); nothing until then. */
    private volatile Consumer<ModelSet> pulled = s -> {};

    /** One download, and the streams watching it. */
    private static final class Pull {
        final List<Sse> watchers = new CopyOnWriteArrayList<>();
        PullTask task;   // set under the lock on active, before the pull is put there
        ModelSet set;    // what it downloads: a catalogue set, or the files a reference names
        volatile PullProgress last;
    }

    /**
     * {@code endpoint} is the hubs' address, for gated repos' {@code termsUrl}, without its user name and password
     * ({@link RepoIndex#endpoint(URI)}). One that isn't usable, or null, doesn't stop the studio: the catalogue lists
     * what is on disk without a {@code termsUrl}, and the hubs refuse each plan or pull, as {@link FornaxHub.Builder#endpoint} says.
     */
    Pulls(List<ModelSet> sets, Function<String, FornaxHub> hubs, URI endpoint) {
        this.sets = List.copyOf(sets);
        this.hubs = hubs;
        URI usable = null;
        try { if (endpoint != null) usable = RepoIndex.endpoint(endpoint); }
        catch (IllegalArgumentException refused) { /* each use of the Hub says so */ }
        this.endpoint = usable;
    }

    /**
     * Fornax's catalogue, into the catalog's cache and model folders, from HF_ENDPOINT (or huggingface.co). An unusable
     * HF_ENDPOINT doesn't stop it: the hubs read it themselves and refuse each use of the Hub, without repeating it.
     */
    static Pulls standard(Catalog catalog) {
        URI endpoint = null;
        try { endpoint = RepoIndex.endpoint(); }
        catch (IllegalArgumentException refused) { /* the hubs refuse it, at each use of the Hub */ }
        return new Pulls(ModelCatalog.all(), hubs(catalog, endpoint), endpoint);
    }

    /** The studio's hub for a token from the app, or for none, the hub's own. */
    static Function<String, FornaxHub> hubs(Catalog catalog, URI endpoint) {
        return token -> {
            var b = FornaxHub.builder().cacheRoot(catalog.root()).modelFolders(new ModelFolders(catalog.folders())).endpoint(endpoint);
            if (token != null && !token.isBlank()) b.token(token, "Fornax4j Studio");
            return b.build();
        };
    }

    /**
     * The Hugging Face token for gated repos, from the desktop app's keychain, for every request that brings none of
     * its own; null or blank clears it, and the hub's own (HF_TOKEN, or the token file) is used again. Held in memory
     * only: never written, logged or sent anywhere but the Hub. A token no header can carry is refused, without its
     * characters, before it is kept.
     */
    void token(String t) { token = checked(t); }

    /** Whether the app has given a token ({@link #token(String)}). */
    boolean hasToken() { return token != null; }

    /** A request's own token, else the app's. */
    private String tokenFor(String requested) {
        String t = checked(requested);
        return t != null ? t : token;
    }

    /**
     * The token stripped, or null for none. One with a space or control character inside is refused here: the HTTP
     * client would refuse it too, but with the header's value, token and all, in its message, which is sent back.
     */
    static String checked(String t) {
        if (t == null || t.isBlank()) return null;
        String s = t.strip();
        if (!s.chars().allMatch(c -> c > 0x20 && c < 0x7f))
            throw new IllegalArgumentException("a Hugging Face token is printable ASCII, without spaces");
        return s;
    }

    /** Fornax's catalogue, every set, as {@link ServerDownloads} offers it too: what this offers is {@link #offered}'s. */
    List<ModelSet> sets() { return sets; }

    /**
     * Whether a catalogue set is offered to get on this computer: every set but an embedding model or a reranker, which
     * Studio runs only on a Fornax4j Server ({@link Catalog.Kind}), so one downloaded here would sit unused;
     * {@link ServerDownloads} offers those.
     */
    static boolean offered(ModelSet s) { return s.kind() != ModelSet.Kind.EMBEDDING && s.kind() != ModelSet.Kind.RERANK; }

    /**
     * The set's id, for one named by its id or alias ({@link #set}), or a Hugging Face reference as written
     * ({@link #reference}), which is resolved against the Hub only when it is planned or downloaded; never a set this
     * doesn't offer ({@link #offered}).
     */
    @Override public String id(String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("id is required");
        ModelSet s = named(name);
        if (s != null && !offered(s))
            throw new IllegalArgumentException(s.id() + " isn't downloaded to this computer: Studio runs "
                    + s.kind().noun() + "s on a Fornax4j Server, so get it there");
        if (s != null) return s.id();
        Optional<FineTuneRef> tune = fineTune(name, sets);
        return tune.isPresent() ? tune.get().toString() : reference(name).toString();
    }

    /**
     * A fine-tune of one of {@code sets} as {@code name} spells it ({@code <set>+<org/name>[@revision][:variant]}),
     * its base by its id, so an alias and the id name one download; empty for a name that isn't one.
     *
     * @throws IllegalArgumentException for one whose base is none of the sets
     */
    static Optional<FineTuneRef> fineTune(String name, List<ModelSet> sets) {
        Optional<FineTuneRef> ref = FineTuneRef.tryParse(name);
        if (ref.isEmpty()) return ref;
        ModelSet base = sets.stream().filter(m -> m.isNamed(ref.get().base().strip())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no model set named " + ref.get().base()
                        + ", so no fine-tune of it can be got"));
        return Optional.of(ref.get().withBase(base.id()));
    }

    /**
     * {@code name} as a Hugging Face reference ({@code org/name[@revision][:TAG]}), the form {@code fornax pull} takes;
     * never a URL or a path: an owner or name of only dots ({@code ../..}), which the grammar allows, isn't one either.
     *
     * @throws IllegalArgumentException for anything else
     */
    static ModelRef reference(String name) {
        return ModelRef.tryParse(name).filter(r -> !r.repo().matches("\\.+/.*|.*/\\.+"))
                .orElseThrow(() -> new IllegalArgumentException("no model set named " + name.strip()
                        + ", and not a Hugging Face reference (org/name[@revision][:TAG])"));
    }

    /** The catalogue's set with this id or alias, or null. */
    private ModelSet named(String name) {
        return sets.stream().filter(s -> s.isNamed(name.strip())).findFirst().orElse(null);
    }

    /** What getting {@code name} downloads: its catalogue set, or the files its reference names, as the Hub lists them. */
    private ModelSet toGet(String name, FornaxHub hub) throws IOException { return toGet(name, List.of(), hub); }

    /**
     * The catalogue set {@code name} names with the optional groups {@code with} among its parts
     * ({@link ModelSet#including}), as {@code fornax pull <set> --with pup} gets them: FLUX 3 Image Klein's prompt
     * upsampler (fornax-studio#226). No groups: the set as it is.
     *
     * @throws IllegalArgumentException for a name that is no catalogue set this offers, or a group the set hasn't,
     *                                  naming those it has
     */
    ModelSet including(String name, List<String> with) {
        ModelSet s = named(name == null ? "" : name);
        if (s == null || !offered(s))
            throw new IllegalArgumentException("with is for a catalogue set's optional groups ("
                    + ModelCatalog.pullCommand("<set>", List.of(ModelCatalog.UPSAMPLER)) + "), not "
                    + (name == null ? "no id" : name.strip()));
        return s.including(with);
    }

    /**
     * {@link #toGet(String, FornaxHub)}, a fine-tune with the roles {@code keep} names from its base: the set
     * {@link FornaxHub#fineTune} assembles from its repo's file list and headers, nothing downloaded.
     */
    private ModelSet toGet(String name, List<String> keep, FornaxHub hub) throws IOException {
        ModelSet s = named(name);
        if (s != null) return s;
        Optional<FineTuneRef> tune = fineTune(name, sets);
        if (tune.isPresent()) return hub.fineTune(tune.get(), keep);
        return hub.resolve(reference(name));
    }

    /** The hub a request's token (else the app's) is sent with: what a fine-tune's plan reads the Hub with. */
    FornaxHub hub(String requestedToken) { return hubs.apply(tokenFor(requestedToken)); }

    /** The hub with its own token: what the files view lists and deletes with ({@link CachedFiles}). */
    FornaxHub hub() { return hubs.apply(null); }

    /** The Hub's address ({@code HF_ENDPOINT}, or huggingface.co), or null when it isn't usable. */
    URI endpoint() { return endpoint; }

    /**
     * The token a plan or pull for a request sends the Hub, by where it is from: {@link Lookups.TokenFrom#STUDIO} (the
     * request's, or the app's from its keychain), {@link Lookups.TokenFrom#ENVIRONMENT} (the hub's own: {@code HF_TOKEN},
     * or the token file {@code hf auth login} writes), or null when it sends none; asked of the hub the request uses.
     */
    Lookups.TokenFrom tokenSent(String requested) {
        String t = tokenFor(requested);
        if (t != null) return Lookups.TokenFrom.STUDIO;
        return hubs.apply(null).sendsToken() ? Lookups.TokenFrom.ENVIRONMENT : null;
    }

    /** A request's token, else the app's: what {@link Lookups} reads a reference's files with. */
    String tokenOr(String requested) { return tokenFor(requested); }

    /** The set with this id or alias ("flux2-klein" or the studio's "image:flux2-klein"). */
    ModelSet set(String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("id is required");
        return sets.stream().filter(s -> s.isNamed(name.strip())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no model set named " + name));
    }

    /** Every set offered ({@link #offered}): what of it is on disk (no network), its licence, whether its repo is gated, and whether it is downloading. */
    @Override public List<Object> catalogue() {
        FornaxHub hub = hubs.apply(null);
        List<Object> out = new ArrayList<>();
        for (ModelSet s : sets) {
            if (!offered(s)) continue;
            ModelStatus st = hub.status(s);
            List<Object> parts = new ArrayList<>();
            for (var p : st.parts())
                parts.add(Json.obj("role", p.part().role(), "repo", p.part().primary().repo(), "file", p.part().primary().file(),
                        "state", p.state().name(), "bytesOnDisk", p.bytesOnDisk(), "size", p.size()));
            Pull pull = active.get(s.id());
            out.add(Json.obj("id", s.id(), "aliases", s.aliases(), "kind", s.kind().name().toLowerCase(java.util.Locale.ROOT),
                    "title", s.title(), "engine", s.engine(), "capabilities", Catalog.declared(s),
                    "license", s.license(), "gated", s.gated(),
                    "termsUrl", s.gated() ? termsUrl(s.parts().getFirst().primary().repo()) : null,
                    "state", st.state().name(), "bytesOnDisk", st.bytesOnDisk(), "parts", parts,
                    "downloading", pull != null, "progress", pull == null || pull.last == null ? null : progress(pull.last)));
        }
        return out;
    }

    /**
     * What a download would take, from the Hub (one HEAD request per missing file), and the free disk it would go to;
     * nothing is downloaded. The token is for a gated repo.
     */
    @Override public Map<String, Object> plan(String name, String token) throws IOException {
        return plan(name, List.of(), token);
    }

    /** {@link #plan(String, String)}, of a catalogue set with the optional groups {@code with} ({@link #including}). */
    Map<String, Object> plan(String name, List<String> with, String token) throws IOException {
        String id = id(name);
        FornaxHub hub = hubs.apply(tokenFor(token));
        ModelSet s = with.isEmpty() ? toGet(name, hub) : including(name, with);
        PullPlan plan = hub.plan(s);
        return Json.obj("id", id, "complete", plan.complete(), "bytesToDownload", plan.bytesToDownload(),
                "bytesTotal", plan.bytesTotal(), "freeBytes", freeBytes(),
                "license", s.license(), "gated", s.gated());
    }

    /** The free disk where the cache is, which it is made for if need be. */
    long freeBytes() throws IOException {
        Path cacheRoot = hubs.apply(null).cacheRoot();
        Files.createDirectories(cacheRoot);
        return Files.getFileStore(cacheRoot).getUsableSpace();
    }

    /** The downloads under way that aren't a catalogue set's: the references being downloaded, by id. */
    @Override public List<String> following() {
        return active.keySet().stream().filter(id -> named(id) == null).sorted().toList();
    }

    /**
     * Downloads the set, or watches its download if one is under way, sending {@code start}, {@code progress} (about ten a
     * second while bytes arrive), and then {@code done} (its files, by role), {@code cancelled} or {@code error}
     * ({@code reason}: a {@link HubException.Reason}, such as {@code DISK_SPACE} or {@code ACCESS_DENIED} with the
     * {@code termsUrl} to accept). Returns when the download ends; a page that leaves stops watching, not downloading.
     */
    @Override public void pull(String name, String token, Sse sse) { pull(name, List.of(), token, sse); }

    /**
     * {@link #pull(String, String, Sse)}, a fine-tune with the roles {@code keep} names taken from its base
     * ({@link FornaxHub#fineTune}); a second request for a download under way watches it, whatever it keeps.
     */
    @Override public void pull(String name, List<String> keep, String token, Sse sse) {
        pull(name, keep, List.of(), token, sse);
    }

    /**
     * {@link #pull(String, List, String, Sse)}, of a catalogue set with the optional groups {@code with}
     * ({@link #including}), under the set's id as any pull of it is: its progress, done (the group's files among the
     * set's, by role) and {@link #cancel} are the set's. A pull of the set under way that is getting the groups too is
     * watched; one that isn't is this stream's error (reason {@code INVALID}), as it would end without them.
     */
    void pull(String name, List<String> keep, List<String> with, String token, Sse sse) {
        String id = id(name);
        List<String> kept = keep == null ? List.of() : List.copyOf(keep);   // a keep without a fine-tune is the route's 400
        FornaxHub hub = hubs.apply(tokenFor(token));
        Pull pull = active.get(id);
        // a reference is resolved against the Hub before the lock, so a slow Hub holds up no other download
        // one with groups always (no Hub asked for it), so a download that ends meanwhile isn't begun again without them
        ModelSet resolved = pull != null && with.isEmpty() ? pull.set : null;
        if (resolved == null) {
            try { resolved = with.isEmpty() ? toGet(name, kept, hub) : including(name, with); }
            catch (IOException | IllegalArgumentException e) {   // the Hub's refusal, or a tag that matches several files
                sse.send("error", failure(id, e));
                return;
            }
        }
        boolean attached;
        synchronized (active) {   // one download per set: a second request watches the first's
            pull = active.get(id);
            attached = pull != null;
            if (!attached) {
                Pull p = pull = new Pull();
                p.set = resolved;
                p.task = hub.pullAsync(resolved, progress -> {
                    p.last = progress;
                    Object data = progress(id, progress);
                    for (Sse w : p.watchers) if (!w.send("progress", data)) p.watchers.remove(w);
                });
                active.put(id, p);
                p.task.result().whenComplete((files, error) -> {
                    active.remove(id, p);
                    if (error == null) completed(p.set);
                });
            }
        }
        ModelSet s = pull.set;
        List<String> missing = with.stream().filter(g -> s.optionalGroup(g).isPresent()).toList();
        if (attached && !missing.isEmpty()) {   // the groups a set takes in leave its optional ones
            sse.send("error", failure(id, new IllegalArgumentException(id + " is downloading without "
                    + String.join(", ", missing) + ": once that download ends, pull it again with "
                    + String.join(", ", missing) + ", or cancel it first")));
            return;
        }
        // start first, then the latest progress, then each as it comes (progress missed meanwhile is soon superseded)
        sse.send("start", Json.obj("id", id, "title", s.title(), "license", s.license(), "gated", s.gated(), "attached", attached));
        PullProgress last = pull.last;
        if (last != null) sse.send("progress", progress(id, last));
        pull.watchers.add(sse);
        try {
            Map<String, Path> files = pull.task.result().join();
            Map<String, Object> byRole = new LinkedHashMap<>();
            files.forEach((role, path) -> byRole.put(role, path.toString()));
            Map<String, Object> done = Json.obj("id", id, "files", byRole);
            String shortName = named(pull.set, hub);
            if (shortName != null) done.put("name", shortName);
            sse.send("done", done);
        } catch (CancellationException e) {
            sse.send("cancelled", Json.obj("id", id));
        } catch (CompletionException e) {
            Throwable t = e.getCause();
            if (t instanceof CancellationException) { sse.send("cancelled", Json.obj("id", id)); return; }
            sse.send("error", failure(id, t));
        } finally {
            pull.watchers.remove(sse);
        }
    }

    /**
     * What to tell of each download that completes, with what it downloaded (a catalogue set, or a reference's files):
     * Studio then reads the model's description (fornax4j#678). It is told on the download's own thread, so it does its
     * work elsewhere; whatever it throws is warned about, and never fails the download.
     */
    void onPulled(Consumer<ModelSet> listener) { pulled = listener; }

    /**
     * The short name a fine-tune pulled here runs by, as the CLI's pull gives it (#980, {@link FornaxHub#nameFineTune}):
     * the one it has, else one made from its repo's name. Null for a catalogue set, and where its manifest can't be
     * written (a home that can't be written), as its reference still names it then. Naming one named already writes
     * nothing, so each watcher of the same download may ask.
     */
    static String named(ModelSet set, FornaxHub hub) {
        if (set.fineTune() == null) return null;
        try { return hub.nameFineTune(set, null); }
        catch (IOException | RuntimeException e) {
            System.err.println("[fornax-studio] WARN: " + set.id() + " couldn't be given a short name: " + e.getMessage());
            return null;
        }
    }

    private void completed(ModelSet set) {
        try { pulled.accept(set); }
        catch (RuntimeException e) { System.err.println("[fornax-studio] WARN: after " + set.id() + "'s download: " + e); }
    }

    /** Stops the set's download, if one is under way; what it has downloaded stays, for the next pull to resume. */
    @Override public boolean cancel(String name) {
        Pull p = active.get(id(name));
        if (p == null) return false;
        p.task.cancel();
        return true;
    }

    /** Stops every download under way, as the server stops; what each has downloaded stays. */
    @Override public void cancelAll() {
        for (Pull p : active.values()) p.task.cancel();
    }

    /**
     * A failure, in words: its {@code message}, {@code reason} (a {@link HubException.Reason}, such as
     * {@code UNREACHABLE} for a Hub that couldn't be reached, or {@code IO} for another I/O failure) and, for
     * {@code ACCESS_DENIED}, the {@code termsUrl} to accept.
     */
    Map<String, Object> failure(String id, Throwable t) {
        var data = Json.obj("id", id, "message", t.getMessage() != null ? t.getMessage() : t.toString(), "reason",
                t instanceof HubException h ? h.reason().name() : "IO");
        if (t instanceof HubException h && h.reason() == HubException.Reason.ACCESS_DENIED && h.repo() != null && endpoint != null)
            data.put("termsUrl", termsUrl(h.repo()));
        if (t instanceof IllegalArgumentException) data.put("reason", "INVALID");   // a tag that matches several files, say
        return data;
    }

    /** The repo's page, where its terms are accepted; null when the Hub's address isn't usable. */
    private String termsUrl(String repo) { return endpoint == null ? null : endpoint + "/" + repo; }

    private static Map<String, Object> progress(PullProgress p) { return progress(p.set().id(), p); }

    /** {@code p} as the page reads it, under the download's {@code id} (a reference's, as written). */
    private static Map<String, Object> progress(String id, PullProgress p) {
        return Json.obj("id", id, "role", p.part().role(), "file", p.part().primary().file(),
                "index", (long) p.index(), "count", (long) p.count(), "phase", p.phase().name(),
                "bytesDone", p.bytesDone(), "bytesTotal", p.bytesTotal(),
                "setBytesDone", p.setBytesDone(), "setBytesTotal", p.setBytesTotal(), "fraction", p.fraction(),
                "bytesPerSecond", p.bytesPerSecond(), "etaSeconds", p.eta().map(d -> d.toMillis() / 1000.0).orElse(null));
    }
}
