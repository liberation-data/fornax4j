package org.fornax4j.studio;

import org.fornax4j.api.Capability;
import org.fornax4j.api.ContextEstimate;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;

/**
 * The models Studio lists and runs with a Fornax4j Server: the server's own, as its {@code GET /v1/models} lists them
 * (fornax-api's {@code Fornax.models}, through {@link Placement#served}), not this computer's cache, so a model
 * downloaded to the server is listed, picked and run without being here (fornax-studio#90). The other side of
 * {@link ModelListing} from {@link Studio}.
 *
 * <p>Every model the server serves is listed, by what it can do there (its capabilities, as {@code GET /v1/models}
 * gives them; {@link #kinds}): each it serves for chat as a chat model, and those that also see as vision models too;
 * each it serves for embeddings as an embedding model (fornax-studio#102); each that draws or edits images as an image
 * model (its {@code capabilities} say which: {@code image}, {@code image_edit}, or both); and each it serves for songs,
 * speech, transcription, stems or reranking as a model of that kind (#558). Studio runs chat, vision, image, song and
 * transcription models there (fornax-studio#143); the rest (speech, stems, rerank) it loads, unloads and pins there,
 * for the server's other clients (a Desk host's apps), and nothing runs on this computer instead. Video, which a server
 * serves since #554, isn't listed as the server's: Studio makes clips on this computer alone. With the shared server,
 * this computer's video models are listed instead, as Studio's own server lists them ({@link Studio#videoModels}:
 * available by their files here, with their parts and sizes), so that they are seen while Studio can't make video
 * there; loading one is refused in {@link Features}' words ({@link Features#VIDEO_NEEDS_OWN_SERVER}), as making a
 * video is (#1395). Each is listed by an id of its kind and its name: one of this computer's presets' own id where the server's model is one of them,
 * whatever the server's spelling of it ({@code chat:qwen3-4b}, {@code vision:qwen3-vl-4b}, {@code image:qwen-image-2512},
 * {@code song:acestep-turbo}, {@code transcription:whisper-base.en}, as this computer's are), else a catalogue set's id
 * or the server's name ({@code chat:org/name:Q4_K_M}, {@code embedding:qwen3-embedding-0.6b}, {@code speech:kokoro}),
 * with its {@code capabilities} as the server says them, in its spelling. The list is asked
 * with a short wait ({@link Placement#checkTimeout}): the page polls it. A model's state is the server's: loaded, loading, downloading
 * (with its progress while this studio follows the download: {@link ServerDownloads#progress}), or failed, with the
 * server's code and words; one downloading or failed isn't {@code available}, so no picker offers it. A server that
 * can't be asked lists nothing, with its {@code problem} in words, rather than failing the status.
 *
 * <p>A listed model is loaded, unloaded, pinned and unpinned on the server, through its model routes (fornax-api's
 * {@code Fornax.load}, {@code unload}, {@code pin} and {@code unpin}, through {@link Placement#manage}), by the server's
 * own name for it, as a chat runs it ({@link Placement#serverName}). The server's semantics hold: a load is strict,
 * nothing unloaded to make room for it, and refused when the model doesn't fit; an unload waits for the requests running
 * on the model and unpins it. A load answers when the server does, or after {@link Placement#manageTimeout} with the
 * load still under way there; how it ends, the listing (polled) says. A refusal is the server's, in its words under its
 * name ({@link Placement#refusal}).
 */
final class ServerModels implements ModelListing {
    private final Placement placement;
    private final Studio studio;
    private final ServerDownloads downloads;

    ServerModels(Placement placement, Studio studio, ServerDownloads downloads) {
        this.placement = placement;
        this.studio = studio;
        this.downloads = downloads;
    }

    @Override public Map<String, Object> status() {
        var status = studio.memory();   // nothing runs here with a server: this computer's memory, as Memory shows it
        status.put("cacheRoot", null);
        status.put("unreadable", List.of());   // files in this computer's cache, which a server's listing doesn't scan
        status.put("server", placement.server());
        // with the shared server, this computer's video models too, as Studio's own server lists them, whether or not
        // the server can be asked: their files are here, and Studio makes no video there yet (#1395)
        List<Object> here = placement.shared() ? studio.videoModels() : List.of();
        List<ModelInfo> served;
        try { served = placement.served(Placement.checkTimeout); }
        catch (Placement.InvalidServer e) {
            status.put("problem", placement.problem() + " (change the server in Settings)");
            status.put("models", here);
            return status;
        } catch (Placement.ServerFailure e) {
            status.put("problem", listing(e.getMessage()));
            status.put("models", here);
            return status;
        }
        // by id: one entry each, should the server list one model by two names, the ready one where there is one, as
        // Placement.place runs the ready copy
        Map<String, Map<String, Object>> models = new LinkedHashMap<>();
        // a server from before sizes (0.3.8 and older) refuses a load, pin or estimate with one (fornax-studio#177)
        boolean sizes = served != null && !served.isEmpty() && Boolean.TRUE.equals(placement.health().contextSizes());
        for (ModelInfo m : served == null ? List.<ModelInfo>of() : served)
            for (Catalog.Kind kind : kinds(m)) add(models, entry(m, kind, sizes));
        List<Object> listed = new ArrayList<>(models.values());
        listed.addAll(here);   // by video: ids, which no server model's kinds give
        status.put("models", List.copyOf(listed));
        return status;
    }

    /** {@code entry} by its id, unless an entry of that id is there already that ranks before it ({@link #rank}). */
    private static void add(Map<String, Map<String, Object>> models, Map<String, Object> entry) {
        models.merge((String) entry.get("id"), entry, (was, now) -> rank(now) < rank(was) ? now : was);
    }

    /** How an entry ranks among copies listed by one id: ready, then downloading, then failed, as ServerDownloads'. */
    @SuppressWarnings("unchecked")
    private static int rank(Map<String, Object> entry) {
        if (Boolean.TRUE.equals(entry.get("available"))) return 0;
        var d = (Map<String, Object>) entry.get("download");
        return d != null && "downloading".equals(d.get("state")) ? 1 : 2;
    }

    /** A request's refusal said of the list: nothing was asked to run, so it doesn't say nothing ran. */
    private static String listing(String refusal) {
        return refusal != null && refusal.endsWith(Placement.NOTHING_RAN_HERE)
                ? refusal.substring(0, refusal.length() - Placement.NOTHING_RAN_HERE.length()) : refusal;
    }

    /**
     * The kinds of model the server's model {@code m} is listed as, by its capabilities: chat, and vision too for one
     * that also sees; embedding; image, for one that draws or edits (or both); song, speech, transcription, stems or
     * rerank. None for one the server serves for nothing Studio lists: video (served since #554, not listed yet), or a model it can't run, which it
     * lists with no capabilities (a vision model where jitllm runs the language models, a reranker with no reranker).
     */
    static Set<Catalog.Kind> kinds(ModelInfo m) {
        Set<Capability> c = m.capabilities();
        Set<Catalog.Kind> out = EnumSet.noneOf(Catalog.Kind.class);
        if (c.contains(Capability.CHAT)) {
            out.add(Catalog.Kind.chat);
            if (c.contains(Capability.VISION)) out.add(Catalog.Kind.vision);
        }
        if (c.contains(Capability.EMBEDDING)) out.add(Catalog.Kind.embedding);
        if (c.contains(Capability.IMAGE) || c.contains(Capability.IMAGE_EDIT)) out.add(Catalog.Kind.image);
        if (c.contains(Capability.SONG)) out.add(Catalog.Kind.song);
        if (c.contains(Capability.SPEECH)) out.add(Catalog.Kind.speech);
        if (c.contains(Capability.TRANSCRIPTION)) out.add(Catalog.Kind.transcription);
        if (c.contains(Capability.STEMS)) out.add(Catalog.Kind.stems);
        if (c.contains(Capability.RERANK)) out.add(Catalog.Kind.rerank);
        return out;
    }

    /**
     * The model {@code id} names (its kind, {@code chat:}, {@code image:} and so on, and the server's name), on the
     * server; or one of this computer's catalogue, by its id, which the server runs by its own name for it
     * ({@link Placement#serverName}), as before the server's models were listed. Whether the server serves it, and has
     * it ready, is {@link Placement#place}'s to say, as for any model.
     */
    @Override public Catalog.Model known(String id, Catalog.Kind kind) {
        refuseSharedVideo(kind);
        if (!SERVER_KINDS.contains(kind))
            throw new IllegalArgumentException(id + " isn't listed on a server: Studio lists no " + kind + " model there"
                    + " (a server serves none yet)");
        var here = id == null ? null : studio.catalog().find(id).filter(m -> m.kind() == kind).orElse(null);
        if (here != null) return here;
        String prefix = kind.name() + ":";
        if (id == null || !id.startsWith(prefix) || id.length() == prefix.length())
            throw new IllegalArgumentException("no " + kind + " model " + id + " on " + placement.server());
        return model(id.substring(prefix.length()), kind);
    }

    /** Video models are listed with the shared server (this computer's: #1395), but Studio's own server alone makes video. */
    private void refuseSharedVideo(Catalog.Kind kind) {
        if (kind == Catalog.Kind.video && placement.shared()) Features.require(placement, Features.Feature.VIDEO);
    }

    /** The server's listing, to act on {@code id}: a video model is refused first, whether or not the server answers. */
    private List<ModelInfo> servedFor(String id) {
        refuseSharedVideo(kind(id));
        return placement.served();
    }

    /**
     * The kinds of model Studio lists on a server, and loads there: every kind but video, which a server serves since
     * #554 but Studio runs on this computer alone, until it makes clips there too. (With the shared server, this
     * computer's video models are listed beside the server's, as its own, never loaded there: {@link #status}.)
     */
    static final Set<Catalog.Kind> SERVER_KINDS = EnumSet.complementOf(EnumSet.of(Catalog.Kind.video));

    /**
     * The kind a listed id names by its prefix ({@code vision:}, {@code image:}, {@code speech:} and the rest), else
     * chat (a catalogue id too, and a reference, whose {@code org/name} isn't a kind). {@code video:} names video, which
     * {@link #known} refuses.
     */
    static Catalog.Kind kind(String id) {
        int colon = id == null ? -1 : id.indexOf(':');
        if (colon > 0) {
            String prefix = id.substring(0, colon);
            for (Catalog.Kind k : Catalog.Kind.values()) if (k.name().equals(prefix)) return k;
        }
        return Catalog.Kind.chat;
    }

    /**
     * One of the server's models as a model of {@code kind}, in the status's shape, with its download's state;
     * {@code sizes}, whether the server takes a context size with a load or pin, as its health says.
     */
    private Map<String, Object> entry(ModelInfo m, Catalog.Kind kind, boolean sizes) {
        Catalog.Model model = model(m.id(), kind);
        ModelInfo.DownloadError d = m.downloadError();
        boolean failed = Placement.failed(m);
        boolean downloading = !failed && !Placement.ready(m);
        // a failure also as a download's error event says it (reason and words, naming the server), from the listing's
        // code mapped as fornax-api maps it (failure(model)): what Added by you shows for a reference
        Object download = failed ? Json.obj("state", "failed", "code", d.code(), "message", d.message(),
                        "failure", downloads.listed(m.id(), d))
                : downloading ? Json.obj("state", "downloading", "progress", downloads.progress(m.id())) : null;
        boolean languageModel = kind == Catalog.Kind.chat || kind == Catalog.Kind.vision;
        return Json.obj("id", model.id(), "kind", kind.name(), "name", model.name(), "engine", model.engine(),
                "available", !failed && !downloading, "sizeBytes", downloading ? -1 : m.diskBytes(), "parts", List.of(),
                "defaults", model.defaults(), "loaded", m.state() == ModelInfo.State.LOADED, "inUse", false,
                "loading", m.state() == ModelInfo.State.LOADING, "lastUsed", null, "loadSeconds", null, "stub", false,
                "license", model.license(), "pinned", m.pinned(), "residentBytes", m.residentBytes(), "download", download,
                // the server's own traits for it, as its /v1/models lists them: tools for a chat model that calls them,
                // image and image_edit for an image model that draws and edits
                "capabilities", Catalog.wire(m.capabilities()),
                // a chat model's context is the caller's to choose, a vision one's too, where the server takes one;
                // no other kind's is
                "takesContext", sizes && languageModel && (m.maxContextLength() > 0 || m.contextLength() > 0),
                "contextLength", m.contextLength() > 0 ? m.contextLength() : null,
                "maxContextLength", m.maxContextLength() > 0 ? m.maxContextLength() : null);
    }

    /**
     * The server's model {@code served} as a model of {@code kind}: one of this computer's presets of the kind, by its
     * id, name, engine, defaults and licence, when it is one (a vision preset's settings are made for Inspect, an image
     * preset's say whether it takes reference images, a transcription preset's whether it times words); else the
     * catalogue set's title, engine and licence, or its name alone (an embedder's made readable: {@link ServedTitle}),
     * with the kind's defaults and the set's own (MedGemma's frequency penalty) (none but a chat or vision model's:
     * nothing here generates with an embedder, and nothing has defaults for the rest). It has no parts: its files are the server's.
     */
    private Catalog.Model model(String served, Catalog.Kind kind) {
        for (Catalog.Model p : presets(kind))
            if (Placement.names(p).stream().anyMatch(served::equalsIgnoreCase))
                return new Catalog.Model(p.id(), kind, p.name(), p.engine(), List.of(), p.defaults(), p.license());
        ModelSet set = ModelCatalog.byName(served).orElse(null);
        // a catalogue set by its id, whatever the server's spelling of it, as the page's presets and choices name it
        String id = kind.name() + ":" + (set != null ? set.id() : served);
        // an embedder outside the catalogue by a title made of its id, which the server gives none (fornax-studio#107)
        String name = set != null ? set.title() : kind == Catalog.Kind.embedding ? ServedTitle.of(served) : served;
        return new Catalog.Model(id, kind, name, set != null ? set.engine() : engine(kind),
                List.of(), switch (kind) {
                    case chat -> Catalog.chatDefaults(set);
                    case vision -> Catalog.visionDefaults(set);
                    default -> Json.obj();
                }, set == null ? null : set.license());
    }

    /** This computer's presets of {@code kind}, which a server's model may be: none for chat (scanned, not preset). */
    private List<Catalog.Model> presets(Catalog.Kind kind) {
        return switch (kind) {
            case vision -> studio.catalog().visionPresets();
            case image -> studio.catalog().imagePresets();
            case song -> studio.catalog().songPresets();
            case transcription -> studio.catalog().transcriptionPresets();
            default -> List.of();
        };
    }

    /** The engine a server runs a model of {@code kind} outside the catalogue with, as Fornax4j's providers do. */
    private static String engine(Catalog.Kind kind) {
        return switch (kind) {
            case image, video -> "stable-diffusion.cpp";
            case song -> "acestep.cpp";
            case transcription -> "whisper.cpp";
            case stems -> "stems.cpp";
            case chat, vision, embedding, rerank, speech -> "llama.cpp";
        };
    }

    /** Loads the model on the server ({@code POST /v1/models/{id}/load}): one downloading or failed is refused here. */
    @Override public Map<String, Object> load(String id, int contextLength) { return managed(id, Placement.Manage.LOAD, contextLength); }

    /**
     * Unloads the model on the server, unpinning it ({@code POST /v1/models/{id}/unload}). {@code "*"}: every model the
     * server lists loaded or loading, of any kind and whoever loaded it, but the pinned ones unless {@code includePinned},
     * each asked at once (the page doesn't ask it of a server, whose other clients may be using them); one that a
     * request is using is unloaded once its requests are done, as the server does it.
     */
    @Override public Map<String, Object> unload(String id, boolean includePinned) {
        return "*".equals(id) ? unloadAll(includePinned) : managed(id, Placement.Manage.UNLOAD);
    }

    /** Pins the model on the server, loading it first ({@code POST /v1/models/{id}/pin}), or unpins it ({@code DELETE}). */
    @Override public Map<String, Object> pin(String id, boolean pinned, int contextLength) {
        return pinned ? managed(id, Placement.Manage.PIN, contextLength) : managed(id, Placement.Manage.UNPIN);
    }

    /**
     * The server's estimate for the model {@code id} lists ({@code GET /v1/models/{id}/estimate}), as
     * {@link ModelListing#estimate} gives it: one downloading or failed is refused here, as a load of it would be.
     */
    @Override public List<Map<String, Object>> estimate(String id, List<Integer> contextLengths) {
        int[] sizes = ModelListing.sizes(contextLengths);
        String name = serverName(id, Placement.Manage.LOAD, servedFor(id));
        List<Map<String, Object>> out = new ArrayList<>();
        for (ContextEstimate e : placement.estimate(name, sizes)) {
            var o = Json.obj("contextLength", e.contextLength(), "memoryBytes", e.memoryBytes(), "fits", e.fits(),
                    "budgetBytes", e.budgetBytes(), "availableBytes", e.availableBytes(),
                    "reason", e.reason() == null ? null : e.reason().code(),
                    // a pin's own check, the server's pin cap with it, for the picker's Pin
                    "pinFits", e.pinFits(), "pinReason", e.pinReason() == null ? null : e.pinReason().code(),
                    "pinCapBytes", e.pinCapBytes(), "pinnedBytes", e.pinnedBytes());
            // a total the server left out (-1: a caller its access policy doesn't let observe it) isn't shown as one
            for (String total : List.of("budgetBytes", "availableBytes", "pinCapBytes", "pinnedBytes"))
                if (o.get(total) instanceof Long n && n < 0) o.remove(total);
            out.add(o);
        }
        return out;
    }

    /** {@code action} on the server's model that {@code id} lists, as {@link ModelListing#load} answers. */
    private Map<String, Object> managed(String id, Placement.Manage action) { return managed(id, action, 0); }

    /** {@link #managed(String, Placement.Manage)}, a load or pin with a context of {@code contextLength} tokens (0: none). */
    private Map<String, Object> managed(String id, Placement.Manage action, int contextLength) {
        long deadline = System.nanoTime() + Placement.manageTimeout.toNanos();
        String name = serverName(id, action, servedFor(id));
        ModelInfo after = placement.answer(placement.manage(name, action, contextLength), deadline);
        return answer(id, action, after);
    }

    /** What a route answers for {@code action} on {@code id}: the model as the server gave it after, or still under way. */
    private Map<String, Object> answer(String id, Placement.Manage action, ModelInfo after) {
        var out = Json.obj("id", id, "loaded", after != null && after.state() == ModelInfo.State.LOADED,
                "loadSeconds", null, "pinned", after != null && after.pinned(), "underway", after == null,
                "server", placement.server());
        if (action == Placement.Manage.UNLOAD) out.put("unloaded", after != null && after.state() != ModelInfo.State.LOADED);
        return out;
    }

    /**
     * The server's name for the model {@code id} lists (its kind and its name, or one of this computer's catalogue that
     * the server runs by its own name), the ready copy first, as a chat would run it, among the models the listing gives
     * as that kind ({@link #kinds}: a vision model's, one that sees; an embedding model's, one that embeds; an image
     * model's, one that draws or edits). A load
     * or pin of one the server doesn't list, or lists downloading or failed, is refused here in Studio's words, as
     * nothing could load; an unload or unpin of one not listed goes to the server by the id's own name, as it may hold
     * a pin of a model no longer on its disk, but not one it lists as another kind only, which the id doesn't name.
     *
     * @throws IllegalArgumentException for an id that isn't of a kind listed on a server ({@link #known})
     * @throws Placement.InvalidServer  for a load or pin of a model the server doesn't have ready, or any action on one
     *                                  it lists as another kind only
     */
    private String serverName(String id, Placement.Manage action, List<ModelInfo> served) {
        Catalog.Kind kind = kind(id);
        Catalog.Model m = known(id, kind);
        // only the models the listing gives as this kind: a chat id names no model the server serves only to embed or
        // draw, an image id none that only chats. A chat id may still name one the server lists with no capabilities
        // at all, as before
        List<ModelInfo> all = (served == null ? List.<ModelInfo>of() : served).stream()
                .filter(i -> kinds(i).contains(kind) || kind == Catalog.Kind.chat && i.capabilities().isEmpty())
                .toList();
        boolean loads = action == Placement.Manage.LOAD || action == Placement.Manage.PIN;
        // an unload or unpin goes to the copy that is loaded (or pinned), should the server list the model by two names
        String held = loads ? null : Placement.serverName(m, all.stream()
                .filter(i -> i.pinned() || i.state() == ModelInfo.State.LOADED || i.state() == ModelInfo.State.LOADING).toList(), Set.of());
        if (held != null) return held;
        String ready = Placement.serverName(m, all.stream().filter(Placement::ready).toList(), Set.of());
        if (ready != null) return ready;
        String listed = Placement.serverName(m, all, Set.of());
        String server = placement.server();
        if (!loads) {
            if (listed != null) return listed;
            // one the server lists, but not as a model of this kind (an embedder by a chat id), isn't reached by its name
            if (Placement.serverName(m, served == null ? List.<ModelInfo>of() : served, Set.of()) != null)
                throw new Placement.InvalidServer(m.name() + " is not served by " + server + " as a " + kind + " model",
                        Placement.MODEL_NOT_SERVED);
            return m.id().substring(m.id().indexOf(':') + 1);
        }
        if (listed == null)
            throw new Placement.InvalidServer(m.name() + " is not served by " + server + ", so it can't be loaded there",
                    Placement.MODEL_NOT_SERVED);
        boolean failed = all.stream().anyMatch(i -> i.id().equals(listed) && Placement.failed(i));
        throw new Placement.InvalidServer(m.name() + (failed
                ? "'s download on " + server + " failed, so there is nothing to load: get it again"
                : " is still downloading on " + server + ": load it once it is there"), MODEL_NOT_READY);
    }

    /** The code of a 409 for a load or pin of a model the server lists still downloading, or whose download failed. */
    static final String MODEL_NOT_READY = "model_not_ready";

    /**
     * Unloads every model the server lists loaded or loading (pinned ones only with {@code includePinned}), all at once:
     * {@code models} names them by the server's ids, not the listing's.
     */
    private Map<String, Object> unloadAll(boolean includePinned) {
        long deadline = System.nanoTime() + Placement.manageTimeout.toNanos();
        List<ModelInfo> served = placement.served();
        List<ModelInfo> loaded = (served == null ? List.<ModelInfo>of() : served).stream()
                .filter(m -> m.state() == ModelInfo.State.LOADED || m.state() == ModelInfo.State.LOADING)
                .filter(m -> includePinned || !m.pinned()).toList();
        List<FutureTask<ModelInfo>> asked = new ArrayList<>();
        for (ModelInfo m : loaded) asked.add(placement.manage(m.id(), Placement.Manage.UNLOAD));
        RuntimeException first = null;
        boolean underway = false;
        for (FutureTask<ModelInfo> task : asked) {
            try { underway |= placement.answer(task, deadline) == null; }
            catch (CancellationException e) { throw e; }   // interrupted: the rest isn't waited for
            catch (RuntimeException e) { if (first == null) first = e; }   // the others are still asked, and waited for
        }
        if (first != null) throw first;
        return Json.obj("id", "*", "unloaded", true, "includePinned", includePinned,
                "models", loaded.stream().map(ModelInfo::id).toList(), "underway", underway, "server", placement.server());
    }
}
