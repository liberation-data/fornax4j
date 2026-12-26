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
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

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
    private final Map<String, Follow> active = new ConcurrentHashMap<>();

    /**
     * One download on the server, and the streams watching it. It is in {@link #active} from before its start is sent,
     * so a cancel while the server's answer is on its way finds it, and asks nothing of the server: the download is
     * stopped once the answer comes ({@link #stopped}), or, should none come, if the server lists it downloading then.
     * Else the cancel would find the server listing the model as downloading, and send the download route a second
     * {@code POST} to stop it (#1217).
     */
    private static final class Follow {
        final List<Sse> watchers = new CopyOnWriteArrayList<>();
        /** Null while its start is on its way; set, under this follow's lock, once the server has answered. */
        Download download;
        /** Whether a cancel came while its start was on its way (under this follow's lock). */
        boolean stopped;
        volatile Map<String, Object> last;
        /** The first bytes seen, and when, for the rate. */
        long firstBytes = -1, firstNanos;
    }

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
     * Hub sees the server's own.
     */
    @Override public void pull(String name, String token, Sse sse) {
        String id = id(name);
        Follow follow;
        boolean attached;
        synchronized (active) {   // one download per model: a second request watches the first's
            follow = active.get(id);
            attached = follow != null;
            if (!attached) {
                Follow f = follow = new Follow();
                active.put(id, f);   // before the start is sent, so that a cancel meanwhile finds it (#1217)
                Download started;
                try { started = placement.download(id, p -> progress(id, f, p)); }
                catch (RuntimeException e) {   // a CancellationException: this request was stopped while asking
                    boolean stop;
                    synchronized (f) {   // so that a cancel after this finds it gone, and asks the server
                        active.remove(id, f);
                        stop = f.stopped;
                    }
                    // cancelled while a start went unanswered (timed out, or its connection lost): the server may have
                    // started it all the same, so it is stopped there if the server lists it downloading
                    if (stop) {
                        try {
                            if (stopListed(id)) {
                                sse.send("cancelled", Json.obj("id", id));
                                return;
                            }
                        } catch (RuntimeException s) {
                            sse.send("error", failure(id, stopFailure(s)));
                            return;
                        }
                    }
                    if (e instanceof CancellationException) sse.send("cancelled", Json.obj("id", id));
                    else sse.send("error", failure(id, e));
                    return;
                }
                boolean stop;
                synchronized (f) {
                    f.download = started;
                    stop = f.stopped;
                }
                started.result().whenComplete((m, error) -> active.remove(id, f));
                if (stop) {   // cancelled while the start was on its way: stopped now, on the server that answered
                    try { started.cancel(); }
                    catch (RuntimeException e) {   // its partial files may be left there: said, not taken for cancelled
                        sse.send("error", failure(id, stopFailure(e)));
                        return;
                    }
                }
            }
        }
        ModelSet s = set(name);
        sse.send("start", Json.obj("id", id, "title", s == null ? id : s.title(), "license", s == null ? null : s.license(),
                "gated", s != null && s.gated(), "attached", attached, "server", placement.server()));
        Map<String, Object> last = follow.last;
        if (last != null) sse.send("progress", last);
        follow.watchers.add(sse);
        try {
            follow.download.result().join();
            sse.send("done", Json.obj("id", id, "files", Map.of(), "server", placement.server()));
        } catch (CancellationException e) {
            sse.send("cancelled", Json.obj("id", id));
        } catch (CompletionException e) {
            Throwable t = e.getCause();
            if (t instanceof CancellationException) sse.send("cancelled", Json.obj("id", id));
            else sse.send("error", failure(id, t));
        } finally {
            follow.watchers.remove(sse);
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

    /** Tells the watchers how far the server has got, in the events' shape, with the rate since the first bytes seen. */
    private static void progress(String id, Follow f, DownloadProgress p) {
        long done = p.downloadedBytes(), total = p.totalBytes(), now = System.nanoTime();
        if (f.firstBytes < 0 && done >= 0) {
            f.firstBytes = done;
            f.firstNanos = now;
        }
        double seconds = (now - f.firstNanos) / 1e9;
        double rate = f.firstBytes >= 0 && seconds >= 0.5 ? Math.max(0, done - f.firstBytes) / seconds : 0;
        double fraction = p.fraction();
        Double eta = rate > 0 && total >= 0 && done >= 0 ? Math.max(0, total - done) / rate : null;
        Map<String, Object> data = Json.obj("id", id, "role", "model", "file", id, "index", 0L, "count", 1L,
                "phase", "DOWNLOADING", "bytesDone", Math.max(0, done), "bytesTotal", total,
                "setBytesDone", Math.max(0, done), "setBytesTotal", total, "fraction", Double.isNaN(fraction) ? -1.0 : fraction,
                "bytesPerSecond", rate, "etaSeconds", eta);
        f.last = data;
        for (Sse w : f.watchers) if (!w.send("progress", data)) f.watchers.remove(w);
    }

    /**
     * Stops {@code name}'s download on the server, which deletes its partial files there: the one this studio follows,
     * or one the server lists as downloading, whoever started it. False when nothing of it is downloading.
     *
     * @throws Placement.ServerFailure when the server can't be reached, refuses the key, or fails
     */
    @Override public boolean cancel(String name) {
        String id = id(name);
        try {
            for (Follow f; (f = active.get(id)) != null; ) {
                Download d;
                synchronized (f) {
                    d = f.download;
                    if (d == null && active.get(id) == f) {   // its start is on its way: stopped once answered
                        f.stopped = true;
                        return true;
                    }
                }
                if (d != null) {
                    d.cancel();
                    return true;
                }
                // its start failed meanwhile: whatever follows it now, else what the server lists
            }
            return stopListed(id);
        } catch (RuntimeException e) {
            throw stopFailure(e);
        }
    }

    /**
     * Stops {@code id}'s download the server lists as downloading, whoever started it, joining it to stop it (a
     * {@code POST} that joins the download under way); false when the server lists none.
     */
    private boolean stopListed(String id) {
        List<ModelInfo> listed = placement.served();
        boolean downloading = listed != null && listed.stream().anyMatch(m -> m.state() == ModelInfo.State.DOWNLOADING
                && (m.id().equals(id) || set(id) != null && set(id).isNamed(m.id())));
        if (!downloading) return false;
        placement.download(id, p -> {}).cancel();
        return true;
    }

    /** A stop that failed, as a failure of the server ({@link Placement#failure}), unless it is one already. */
    private RuntimeException stopFailure(RuntimeException e) {
        return e instanceof Placement.ServerFailure || e instanceof Placement.InvalidServer ? e : placement.failure(e);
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
