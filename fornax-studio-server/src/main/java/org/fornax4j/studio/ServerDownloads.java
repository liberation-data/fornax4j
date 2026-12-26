package org.fornax4j.studio;

import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Download;
import org.fornax4j.api.DownloadProgress;
import org.fornax4j.api.HubAccessDeniedException;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.ModelRefusedException;
import org.fornax4j.api.NoDiskSpaceException;
import org.fornax4j.api.ServerRefusedException;
import org.fornax4j.api.UnknownModelException;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * Getting models with a Fornax4j Server: they download to the server's disk, through its download route
 * ({@link Placement#download}), and nothing downloads to this computer. The other side of {@link ModelDownloads} from
 * {@link Pulls}, with the same events, so the page shows a download alike wherever it goes.
 *
 * <p>The catalogue is the server's: a set is downloaded when the server lists it ready (not downloading, its last
 * download not failed), and downloading while its listing says so, whoever started it. Every set of a kind the server
 * serves is offered ({@link #offered}): chat, vision, embedding, image, song, speech and transcription, the kinds Studio
 * lists and manages there ({@link ServerModels#kinds}, #560), Qwen3-ASR's transcription sets among them (#553), and the
 * embedding sets (#671), which Studio runs only on a server; not video, which a server serves now (#554) but Studio
 * doesn't list or run there yet. The catalogue has no stems or rerank sets: a model outside the catalogue is got by
 * its Hugging Face reference (an embedding model the server knows by a short name, {@link #embedding}, by that name,
 * #572, though each such name is the catalogue's embedding set's now). A set of
 * several files (an image model's diffusion model, VAE and text encoder; ACE-Step's with its LM) goes to the server by
 * its id, which downloads every part it hasn't got as one download. Progress is the server's listing, polled by
 * fornax-api's client: the bytes it has of the bytes it needs (of every part it downloads, a set's), the rate worked
 * out here. A refusal names the server, as every other failure of the server does ({@link Placement#failure}), with a
 * {@code reason} for the page: {@code DISK_SPACE} (no room on the server's disk), {@code NOT_FOUND} (a name the server,
 * or the Hub, hasn't), {@code REFUSED} (a model nothing on the server runs), {@link #SERVER_ACCESS} (a gated or private
 * repo the server's own Hugging Face access can't read), {@code INVALID} (a name it doesn't take), or {@code SERVER} (it
 * can't be reached, refused the key, or failed, the Hub's other refusals among them), whatever the set's kind.
 *
 * <p>A download belongs to the server: closing Get models, or the studio stopping, stops following it, never the
 * download; only {@link #cancel} does, which deletes its partial files there.
 */
final class ServerDownloads implements ModelDownloads {
    /**
     * Whether a catalogue set is offered to get on the server: one of a kind Studio lists there
     * ({@link ServerModels#SERVER_KINDS}), so it is listed once it is there, that the server's download route takes, as
     * a route of the server runs it ({@link ModelCatalog#hasServerEndpoint}, the server's own check, which refuses any
     * other set with a 400 before anything downloads). Every set of those kinds, Qwen3-ASR's, the embedding sets and
     * the reranker among them (#553, #671, #745); not
     * video (served since #554, but not a kind Studio lists on a server yet), detection (served since #751, but not a
     * kind Studio lists at all yet), segmentation or a voice activity detector.
     */
    static boolean offered(ModelSet s) {
        Catalog.Kind kind = kind(s.kind());
        return kind != null && ServerModels.SERVER_KINDS.contains(kind) && ModelCatalog.hasServerEndpoint(s.kind());
    }

    /** The kind Studio lists a catalogue set's model as ({@link Catalog.Kind}), or null for one it lists as none. */
    static Catalog.Kind kind(ModelSet.Kind kind) {
        return switch (kind) {
            case CHAT -> Catalog.Kind.chat;
            case VISION -> Catalog.Kind.vision;
            case EMBEDDING -> Catalog.Kind.embedding;
            case RERANK -> Catalog.Kind.rerank;
            case IMAGE -> Catalog.Kind.image;
            case SONG -> Catalog.Kind.song;
            case SPEECH -> Catalog.Kind.speech;
            case TRANSCRIPTION -> Catalog.Kind.transcription;
            case VIDEO -> Catalog.Kind.video;
            case DETECTION, SEGMENTATION, VAD -> null;
        };
    }

    private final Placement placement;
    private final List<ModelSet> sets;
    /** The downloads this studio follows, each from before its start is sent until its end is known. */
    private final Map<String, Follow> active = new ConcurrentHashMap<>();

    /** How a download ends for every stream watching it: {@code done}, {@code cancelled} or {@code error}, once. */
    private record End(String event, Map<String, Object> data) {}

    /**
     * One download on the server, and the streams watching it, from before its start is sent until its {@link #ended}
     * is known: a small state machine, each transition a method here that moves its {@link State} under this follow's
     * lock alone, and makes any call to the server after letting go of it. So a slow or stuck server holds up only the
     * request that asked it, never another model's pull or cancel, nor a cancel of this one (#1217).
     *
     * <ul>
     *   <li>{@code STARTING}: its start is on its way ({@link #start}). A cancel asks nothing of the server, and makes it
     *       {@code STOP_ON_ANSWER}: else the cancel would find the server listing the model downloading, and join it
     *       with a second {@code POST} to stop it, which may start it again.</li>
     *   <li>{@code RUNNING}: the server answered; its result decides the end. A cancel makes it {@code STOPPING}.</li>
     *   <li>{@code STOPPING}: one stop is under way, and decides the end, whatever the result says meanwhile: a stop the
     *       server refuses is an error, as partial files may be left there, though fornax-api's result already says
     *       cancelled. A further cancel asks nothing more.</li>
     *   <li>{@code ENDED}: out of {@link #active}; every watcher sends {@link #ended}.</li>
     * </ul>
     *
     * <p>Each state but {@code ENDED} has one owner, who moves it on: the starting pull, {@code STARTING} and
     * {@code STOP_ON_ANSWER}; fornax-api's result, {@code RUNNING}; whoever made it {@code STOPPING}, that. An owner's
     * every call that may end it runs in {@link #settle}, which ends it whatever the call throws, an Error included;
     * and {@link #progress} throws nothing, so fornax-api's following, which ends {@code RUNNING}, never stops for it.
     *
     * <p>A pull of a model followed here watches its follow, whatever its state but ended, rather than start it again:
     * one start on the server per model, a stopping one's watcher told how the stop went.
     */
    private final class Follow {
        enum State { STARTING, STOP_ON_ANSWER, RUNNING, STOPPING, ENDED }

        final String id;
        final List<Sse> watchers = new CopyOnWriteArrayList<>();
        /** Done once the server has answered the start (never, should it not): a watcher's {@code start} event. */
        final CompletableFuture<Void> answered = new CompletableFuture<>();
        final CompletableFuture<End> ended = new CompletableFuture<>();
        volatile Map<String, Object> last;
        /** The first bytes seen, and when, for the rate. */
        long firstBytes = -1, firstNanos;
        /** Under this follow's lock. */
        private State state = State.STARTING;
        /** The server's download, once it has answered (under this follow's lock). */
        private Download download;

        Follow(String id) { this.id = id; }

        /** Whether a pull may watch it: false once it has ended, and a pull starts the model again. */
        synchronized boolean live() { return state != State.ENDED; }

        /** Moves to {@code ENDED} with {@code end}, from {@code from} only: false from any other state. */
        boolean end(State from, End end) {
            synchronized (this) {
                if (state != from) return false;
                state = State.ENDED;
                active.remove(id, this);
            }
            ended.complete(end);
            return true;
        }

        /**
         * Ends it from {@code from} as {@code work} says: with the end it gives, or, whatever it throws, the end that is
         * ({@link #failed}), the throwable then thrown on to whoever asked.
         */
        private void settle(State from, Supplier<End> work) {
            End end = null;
            try { end = work.get(); }
            catch (Throwable t) { end = failed(t); throw t; }
            finally { if (end != null) end(from, end); }   // null: it went on to another state, another owner's
        }

        /**
         * The end a throwable makes, and throws nothing: cancelled (a request stopped while asking), the server's failure
         * (any other RuntimeException: its calls'), or Studio's own ({@link #unreadable}: an Error, or a failure to say).
         */
        private End failed(Throwable t) {
            try {
                if (t instanceof CancellationException) return cancelled(id);
                if (t instanceof RuntimeException e) return new End("error", failure(id, e));
            } catch (Throwable x) { t = x; }
            // its own words may not be readable either (its toString throwing): then its type's
            try { return unreadable(String.valueOf(t)); }
            catch (Throwable x) { return unreadable(t.getClass().getName()); }
        }

        /**
         * Asks the server to start it: answered, it is followed, or, cancelled meanwhile, stopped. Unanswered or
         * refused, that is its end, unless a cancel came meanwhile: then the server, which may have started it all the
         * same (an answer timed out, or its connection lost), has it stopped if it lists it downloading.
         *
         * @throws RuntimeException the start's or the stop's failure, or an Error, once it has ended with it
         */
        void start(Supplier<Download> ask) {
            Download d;
            try { d = ask.get(); }
            catch (Throwable e) {
                End unstarted = failed(e);
                if (!end(State.STARTING, unstarted)) {   // STOP_ON_ANSWER, the only other state now
                    synchronized (this) { state = State.STOPPING; }
                    settle(State.STOPPING, () -> stopListed(id) ? cancelled(id) : unstarted);
                }
                throw e;
            }
            boolean stop;
            synchronized (this) {
                download = d;
                stop = state == State.STOP_ON_ANSWER;
                state = stop ? State.STOPPING : State.RUNNING;
                answered.complete(null);   // its only dependents are the watchers' waits, so under the lock
            }
            if (stop) settle(State.STOPPING, () -> stopped(d));
            else d.result().whenComplete((m, error) -> settle(State.RUNNING, () -> outcome(d)));
        }

        /**
         * A cancel: true once it is stopped, or will be on the server's answer; false when it ended meanwhile.
         *
         * @throws RuntimeException the stop's failure, once it has ended with it
         */
        boolean cancel() {
            Download d;
            synchronized (this) {
                switch (state) {
                    case STARTING -> { state = State.STOP_ON_ANSWER; return true; }
                    case STOP_ON_ANSWER, STOPPING -> { return true; }
                    case ENDED -> { return false; }
                    case RUNNING -> { state = State.STOPPING; d = download; }
                    default -> throw new AssertionError(state);
                }
            }
            settle(State.STOPPING, () -> stopped(d));
            return true;
        }

        /** Stops {@code d} on the server that answered: cancelled, or done should it have finished first. */
        private End stopped(Download d) {
            d.cancel();
            return outcome(d);
        }

        /**
         * The end of a follow whose own end couldn't be worked out: an error, so that it ends whatever went wrong. Its
         * words are Studio's, naming the server, as Studio's own about the server are ({@link #failure}).
         */
        private End unreadable(String what) {
            String server = placement.server();
            return new End("error", Json.obj("id", id, "message", "Studio couldn't tell how the download"
                    + (server == null ? "" : " on the server (" + server + ")") + " ended: " + what,
                    "reason", "SERVER", "server", server));
        }

        /** How {@code d} ended, as its result says: done, cancelled (as is one that hasn't), or what it failed with. */
        private End outcome(Download d) {
            if (!d.result().isDone()) return cancelled(id);
            try {
                d.result().join();
                return new End("done", Json.obj("id", id, "files", Map.of(), "server", placement.server()));
            } catch (CancellationException e) {
                return cancelled(id);
            } catch (CompletionException e) {
                return failed(e.getCause());
            }
        }

        /**
         * Tells the watchers how far the server has got, in the events' shape, with the rate since the first bytes seen.
         * Throws nothing: it is news, never the download's end, and a throw would stop fornax-api's following, which
         * ends it, on its thread, or, on the start's, leave the server downloading with nothing here to stop it.
         */
        void progress(DownloadProgress p) {
            try {
                long done = p.downloadedBytes(), total = p.totalBytes(), now = System.nanoTime();
                if (firstBytes < 0 && done >= 0) {
                    firstBytes = done;
                    firstNanos = now;
                }
                double seconds = (now - firstNanos) / 1e9;
                double rate = firstBytes >= 0 && seconds >= 0.5 ? Math.max(0, done - firstBytes) / seconds : 0;
                double fraction = p.fraction();
                Double eta = rate > 0 && total >= 0 && done >= 0 ? Math.max(0, total - done) / rate : null;
                Map<String, Object> data = Json.obj("id", id, "role", "model", "file", id, "index", 0L, "count", 1L,
                        "phase", "DOWNLOADING", "bytesDone", Math.max(0, done), "bytesTotal", total,
                        "setBytesDone", Math.max(0, done), "setBytesTotal", total,
                        "fraction", Double.isNaN(fraction) ? -1.0 : fraction, "bytesPerSecond", rate, "etaSeconds", eta);
                last = data;
                for (Sse w : watchers) if (!w.send("progress", data)) watchers.remove(w);
            } catch (Throwable t) {}   // this report lost; the next comes, and the end
        }
    }

    private static End cancelled(String id) { return new End("cancelled", Json.obj("id", id)); }

    ServerDownloads(Placement placement, List<ModelSet> sets) {
        this.placement = placement;
        this.sets = List.copyOf(sets);
    }

    /**
     * A catalogue set's id, for its id or alias, a model the server knows by name ({@link #knownByName}), or a
     * Hugging Face reference as written ({@code org/name[@revision][:TAG]}), or a fine-tune of a catalogue set
     * ({@code <set>+<org/name>[@revision][:variant]}, its base by its id), which the server resolves itself; never a path or a URL, nor a set the server doesn't serve ({@link #offered}),
     * which its download route would refuse and nothing there would use.
     */
    @Override public String id(String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("id is required");
        ModelSet s = set(name);
        if (s != null && !offered(s))
            throw new IllegalArgumentException(s.id() + " can't be downloaded to the server: a server runs no "
                    + s.kind().noun() + "s");
        if (s != null) return s.id();
        String known = knownByName(name);
        if (known != null) return known;
        // a fine-tune of a catalogue set, which the server's download route assembles from its repo itself (#890)
        var tune = Pulls.fineTune(name, sets);
        if (tune.isPresent()) {
            // as for its base: a fine-tune of a set the server doesn't serve (LTX-2.5's) would sit unused there
            ModelSet base = set(tune.get().base());
            if (!offered(base))
                throw new IllegalArgumentException(tune.get() + " can't be downloaded to the server: a server runs no "
                        + base.kind().noun() + "s");
            return tune.get().toString();
        }
        return Pulls.reference(name).toString();
    }

    /**
     * The model a server knows by this short name, an embedding model ({@link LocalRuntime#EMBEDDINGS},
     * {@code bge-m3}) or a reranker ({@link LocalRuntime#RERANKERS}, {@code qwen3-reranker-0.6b}), in its own case, as
     * the server's download route takes it ({@link LocalRuntime#downloadId}); or null. A server configured with other
     * embedding models refuses one it hasn't, as it refuses any name it doesn't know (#572).
     */
    static String knownByName(String name) {
        String n = name.strip();
        return java.util.stream.Stream.of(LocalRuntime.EMBEDDINGS, LocalRuntime.RERANKERS)
                .flatMap(m -> m.keySet().stream()).filter(n::equalsIgnoreCase).findFirst().orElse(null);
    }

    /** The pinned {@code org/name@revision:file} reference of a model {@link #knownByName} gives the name of. */
    static String pinnedReference(String known) {
        String ref = LocalRuntime.EMBEDDINGS.get(known);
        return ref != null ? ref : LocalRuntime.RERANKERS.get(known);
    }

    private ModelSet set(String name) {
        return sets.stream().filter(s -> s.isNamed(name.strip())).findFirst().orElse(null);
    }

    /**
     * The sets the server serves ({@link #offered}), each as the server lists it: downloaded, downloading, or not there
     * ({@code MISSING}: the server doesn't say what of a set it has in part, and one whose last download failed isn't
     * there to run, though the server lists it). A failed one carries its {@code failure}, in an {@code error} event's
     * shape, from the listing's {@link ModelInfo#downloadError}, whoever started the download; null otherwise. Its
     * {@code kind} is Studio's ({@link Catalog.Kind}), as {@code GET /api/models} lists the model. Asked of the server
     * each time.
     *
     * @throws Placement.ServerFailure  when the server can't be reached, refuses the key, or doesn't list its models
     * @throws Placement.InvalidServer  when the server set in Settings can't be used
     */
    @Override public List<Object> catalogue() {
        List<ModelInfo> listed = placement.served();
        List<Object> out = new ArrayList<>();
        for (ModelSet s : sets) {
            if (!offered(s)) continue;
            // where the server lists the set by two names: the ready copy, as Placement.place runs that one, else the
            // one downloading, which is the news, over one whose download failed
            ModelInfo m = listed == null ? null : listed.stream().filter(i -> s.isNamed(i.id()))
                    .min(Comparator.comparingInt(ServerDownloads::rank)).orElse(null);
            Follow f = active.get(s.id());
            boolean downloading = f != null || m != null && m.state() == ModelInfo.State.DOWNLOADING;
            String state = m != null && Placement.ready(m) ? "PRESENT" : "MISSING";
            Map<String, Object> failure = !downloading && m != null && Placement.failed(m)
                    ? listed(s.id(), m.downloadError()) : null;
            List<Object> parts = new ArrayList<>();
            for (var p : s.parts())
                parts.add(Json.obj("role", p.role(), "repo", p.primary().repo(), "file", p.primary().file(),
                        "state", state, "bytesOnDisk", 0L, "size", -1L));
            out.add(Json.obj("id", s.id(), "aliases", s.aliases(), "kind", kind(s.kind()).name(),
                    "title", s.title(), "engine", s.engine(), "capabilities", Catalog.declared(s),
                    "license", s.license(), "gated", s.gated(), "termsUrl", null,
                    "state", state, "bytesOnDisk", 0L, "parts", parts, "downloading", downloading,
                    "progress", f == null ? null : f.last, "failure", failure, "server", placement.server()));
        }
        return out;
    }

    /** How a listed copy of a set ranks for its row: ready, then downloading, then failed. */
    private static int rank(ModelInfo m) {
        return Placement.ready(m) ? 0 : m.state() == ModelInfo.State.DOWNLOADING ? 1 : 2;
    }

    /**
     * What getting {@code name} would take, as far as is known here: its licence and whether its repo is gated. Its size
     * and the room for it are the server's to check, before anything downloads, so they are -1 (not known here).
     */
    @Override public Map<String, Object> plan(String name, String token) {
        String id = id(name);
        ModelSet s = set(name);
        return Json.obj("id", id, "complete", false, "bytesToDownload", -1L, "bytesTotal", -1L, "freeBytes", -1L,
                "license", s == null ? null : s.license(), "gated", s != null && s.gated(), "server", placement.server());
    }

    /**
     * Downloads {@code name} on the server, or watches its download if this studio follows one, sending {@code start},
     * {@code progress} (as often as the server is asked), and then {@code done}, {@code cancelled} or {@code error}. A
     * download someone else started on the server is joined (the server's route joins it). {@code token} isn't used: the
     * Hub sees the server's own. Its start is sent with no lock held ({@link Follow}): a second pull of the model
     * meanwhile waits for its answer, and no other model's pull or cancel does.
     */
    @Override public void pull(String name, String token, Sse sse) {
        String id = id(name);
        Follow follow;
        boolean attached;
        while (true) {   // one download per model: a second request watches the first's, unless that has ended
            Follow mine = new Follow(id), had = active.putIfAbsent(id, mine);
            if (had == null || had.live()) {
                attached = had != null;
                follow = attached ? had : mine;
                break;
            }
        }
        Follow f = follow;
        try { if (!attached) f.start(() -> placement.download(id, f::progress)); }
        catch (RuntimeException e) {}   // its end, as the follow's every watcher is told; an Error goes on, once told
        finally {
            CompletableFuture.anyOf(f.answered, f.ended).join();
            if (f.answered.isDone()) {
                ModelSet s = set(name);
                sse.send("start", Json.obj("id", id, "title", s == null ? id : s.title(),
                        "license", s == null ? null : s.license(), "gated", s != null && s.gated(), "attached", attached,
                        "server", placement.server()));
                Map<String, Object> last = f.last;
                if (last != null) sse.send("progress", last);
                f.watchers.add(sse);
            }
            End end;
            try { end = f.ended.join(); }
            finally { f.watchers.remove(sse); }
            sse.send(end.event(), end.data());
        }
    }

    /** The references this studio follows downloading on the server (a catalogue set's download is in its listing). */
    @Override public List<String> following() {
        return active.keySet().stream().filter(id -> set(id) == null).sorted().toList();
    }

    /**
     * How far the download of the server's model {@code served} has got, in the events' shape, while this studio follows
     * it ({@link #pull}: a catalogue set by its id, a reference as written); null when it doesn't, or nothing has come.
     */
    Map<String, Object> progress(String served) {
        // by the server's spelling, case aside: a reference added as one spelling may be listed in another
        Follow f = active.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(served)).map(Map.Entry::getValue)
                .findFirst().orElse(null);
        ModelSet s = f == null ? set(served) : null;
        if (s != null) f = active.get(s.id());
        return f == null ? null : f.last;
    }

    /**
     * Stops {@code name}'s download on the server, which deletes its partial files there: the one this studio follows,
     * or one the server lists as downloading, whoever started it. False when nothing of it is downloading. One whose
     * start is on its way is stopped once the server answers, and this returns at once ({@link Follow}).
     *
     * @throws Placement.ServerFailure when the server can't be reached, refuses the key, or fails
     */
    @Override public boolean cancel(String name) {
        String id = id(name);
        try {
            for (Follow f; (f = active.get(id)) != null; )
                if (f.cancel()) return true;   // else it ended meanwhile: whatever follows it now, else what the server lists
            return stopListed(id);
        } catch (RuntimeException e) {   // said as a failure of the server (Placement.failure), unless one already
            throw e instanceof Placement.InvalidServer ? e : placement.failure(e);
        }
    }

    /**
     * Stops {@code id}'s download the server lists as downloading, whoever started it, joining it to stop it (a
     * {@code POST} that joins the download under way); false when the server lists none. One that ends between the
     * listing and the {@code POST} is started again by it, and stopped at once: fornax-api has no stop by id (#1342).
     */
    private boolean stopListed(String id) {
        List<ModelInfo> listed = placement.served();
        boolean downloading = listed != null && listed.stream().anyMatch(m -> m.state() == ModelInfo.State.DOWNLOADING
                && (m.id().equals(id) || set(id) != null && set(id).isNamed(m.id())));
        if (!downloading) return false;
        placement.download(id, p -> {}).cancel();
        return true;
    }

    /**
     * Nothing to stop: a download on the server is the server's, and goes on without this studio (it stops following
     * as the placement closes).
     */
    @Override public void cancelAll() {}

    /**
     * The reason for a download the server's Hugging Face access can't get (a gated or private repo, its
     * {@code hub_access_denied}), as distinct from the server failing: no token given here reaches a server elsewhere,
     * so only whoever runs it can install the model there (fornax-studio#87); a server in this backend uses the app's
     * ({@link StudioServer#serverHubToken}).
     */
    static final String SERVER_ACCESS = "SERVER_ACCESS";

    /**
     * The failure the server lists for {@code id}'s last download ({@link ModelInfo#downloadError}), as {@link #failure}
     * says one: its reason from its code alone ({@link ModelInfo.DownloadError#failure}), its words under the server's name.
     */
    Map<String, Object> listed(String id, ModelInfo.DownloadError error) { return failure(id, error.failure(id)); }

    /**
     * A failure, as the page shows it: its {@code reason} ({@code DISK_SPACE}, {@code NOT_FOUND}, {@code REFUSED},
     * {@link #SERVER_ACCESS}, {@code INVALID} or {@code SERVER}), and a {@code message} that names the server.
     */
    Map<String, Object> failure(String id, Throwable t) {
        // a connection lost while following the download is the server out of reach, and a key refused meanwhile (one
        // revoked) the server's refusal of it, in Studio's words for each
        if (t instanceof UncheckedIOException || t instanceof ServerRefusedException)
            t = placement.failure((RuntimeException) t);
        // Studio's own refusals name the server already; every other failure's words are the server's (its state.error,
        // or its refusal of the request), said under its name however they read, so they never pass for Studio's
        boolean serversText = !(t instanceof Placement.ServerFailure || t instanceof Placement.InvalidServer);
        String reason = switch (t) {
            case NoDiskSpaceException e -> "DISK_SPACE";
            case HubAccessDeniedException e -> SERVER_ACCESS;
            case UnknownModelException e -> "NOT_FOUND";
            case ModelRefusedException e -> "REFUSED";
            case Placement.ServerFailure e -> "SERVER";
            case Placement.InvalidServer e -> "SERVER";
            case IllegalArgumentException e -> "INVALID";
            default -> "SERVER";
        };
        // whose words they are by fornax-api's type (a server's failure its own words, not fornax-api's naming of it),
        // said once, under the server's name, which is added whatever the words are; fornax-api's own words about the
        // server under fornax-api's naming it (Placement.apisOwn), as they aren't the server's
        String said = serversText ? placement.said(t) : t.getMessage() != null ? t.getMessage() : t.toString();
        String server = placement.server();
        String message = server == null || !serversText && said.contains(server) ? said
                : Placement.apisOwn(t) ? placement.apiSaid(said)
                : "The server (" + server + "): " + said;
        return Json.obj("id", id, "message", message, "reason", reason, "server", server);
    }
}
