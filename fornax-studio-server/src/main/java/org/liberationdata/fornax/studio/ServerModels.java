package org.liberationdata.fornax.studio;

import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The models Studio lists and runs with a Fornax4j Server: the server's own, as its {@code GET /v1/models} lists them
 * (fornax-api's {@code Fornax.models}, through {@link Placement#served}), not this computer's cache, so a model
 * downloaded to the server is listed, picked and run without being here (fornax-studio#90). The other side of
 * {@link ModelListing} from {@link Studio}.
 *
 * <p>Only what Studio runs on a server is listed: each model the server serves for chat, as a chat model, and those that
 * also see, as vision models too, each by an id of its kind and its name: a catalogue set's or vision preset's own id,
 * whatever the server's spelling of it ({@code chat:qwen3-4b}, {@code vision:qwen3-vl-4b}, as this computer's are),
 * else the server's name ({@code chat:org/name:Q4_K_M}). The list is asked with a short wait ({@link Placement#checkTimeout}):
 * the page polls it. A model's state is the server's: loaded, loading, downloading
 * (with its progress while this studio follows the download: {@link ServerDownloads#progress}), or failed, with the
 * server's code and words; one downloading or failed isn't {@code available}, so no picker offers it. A server that
 * can't be asked lists nothing, with its {@code problem} in words, rather than failing the status.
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
        status.put("server", placement.server());
        List<ModelInfo> served;
        try { served = placement.served(Placement.checkTimeout); }
        catch (Placement.InvalidServer e) {
            status.put("problem", placement.problem() + " (change the server in Settings)");
            status.put("models", List.of());
            return status;
        } catch (Placement.ServerFailure e) {
            status.put("problem", listing(e.getMessage()));
            status.put("models", List.of());
            return status;
        }
        // by id: one entry each, should the server list one model by two names, the ready one where there is one, as
        // Placement.place runs the ready copy
        Map<String, Map<String, Object>> models = new LinkedHashMap<>();
        for (ModelInfo m : served == null ? List.<ModelInfo>of() : served) {
            if (!m.capabilities().contains(Capability.CHAT)) continue;   // nothing else runs on a server from Studio
            add(models, entry(m, Catalog.Kind.chat));
            if (m.capabilities().contains(Capability.VISION)) add(models, entry(m, Catalog.Kind.vision));
        }
        status.put("models", List.copyOf(models.values()));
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
     * The model {@code id} names ({@code chat:} or {@code vision:} and the server's name), to run on the server; or one of
     * this computer's catalogue, by its id, which the server runs by its own name for it ({@link Placement#serverName}), as
     * before the server's models were listed. Whether the server serves it, and has it ready, is {@link Placement#place}'s
     * to say, as for any model.
     */
    @Override public Catalog.Model known(String id, Catalog.Kind kind) {
        if (kind != Catalog.Kind.chat && kind != Catalog.Kind.vision)
            throw new IllegalArgumentException(id + " isn't run on a server: Studio runs only chat and vision models there");
        var here = id == null ? null : studio.catalog().find(id).filter(m -> m.kind() == kind).orElse(null);
        if (here != null) return here;
        String prefix = kind.name() + ":";
        if (id == null || !id.startsWith(prefix) || id.length() == prefix.length())
            throw new IllegalArgumentException("no " + kind + " model " + id + " on " + placement.server());
        return model(id.substring(prefix.length()), kind);
    }

    /** One of the server's models as a model of {@code kind}, in the status's shape, with its download's state. */
    private Map<String, Object> entry(ModelInfo m, Catalog.Kind kind) {
        Catalog.Model model = model(m.id(), kind);
        ModelInfo.DownloadError d = m.downloadError();
        boolean failed = Placement.failed(m);
        boolean downloading = !failed && !Placement.ready(m);
        // a failure also as a download's error event says it (reason and words, naming the server), from the listing's
        // code mapped as fornax-api maps it (failure(model)): what Added by you shows for a reference
        Object download = failed ? Json.obj("state", "failed", "code", d.code(), "message", d.message(),
                        "failure", downloads.failure(m.id(), d.failure(m.id())))
                : downloading ? Json.obj("state", "downloading", "progress", downloads.progress(m.id())) : null;
        return Json.obj("id", model.id(), "kind", kind.name(), "name", model.name(), "engine", model.engine(),
                "available", !failed && !downloading, "sizeBytes", downloading ? -1 : m.diskBytes(), "parts", List.of(),
                "defaults", model.defaults(), "loaded", m.state() == ModelInfo.State.LOADED, "inUse", false,
                "loading", m.state() == ModelInfo.State.LOADING, "lastUsed", null, "loadSeconds", null, "stub", false,
                "license", model.license(), "pinned", m.pinned(), "download", download);
    }

    /**
     * The server's model {@code served} as a model of {@code kind}: a vision preset's name, defaults and licence when it
     * is one (Inspect's settings are made for them), else the catalogue set's title and licence, or its name alone, with
     * the kind's defaults. It has no parts: its files are the server's.
     */
    private Catalog.Model model(String served, Catalog.Kind kind) {
        if (kind == Catalog.Kind.vision) {
            for (Catalog.Model p : studio.catalog().visionPresets())
                if (Placement.names(p).stream().anyMatch(served::equalsIgnoreCase))
                    return new Catalog.Model(p.id(), kind, p.name(), p.engine(), List.of(), p.defaults(), p.license());
        }
        ModelSet set = ModelCatalog.byName(served).orElse(null);
        // a catalogue set by its id, whatever the server's spelling of it, as the page's presets and choices name it
        String id = kind.name() + ":" + (set != null ? set.id() : served);
        return new Catalog.Model(id, kind, set != null ? set.title() : served, "llama.cpp", List.of(),
                kind == Catalog.Kind.vision ? Catalog.visionDefaults() : Catalog.chatDefaults(), set == null ? null : set.license());
    }
}
