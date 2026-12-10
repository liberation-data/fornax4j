package org.liberationdata.fornax.server;

import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The stand-in models a test gives the server ({@link FornaxServer.Builder#standIn}), as a provider: what a plugin's
 * {@code Fornax} runs on in place of the engines' providers, so that {@code ctx.fornax().transcriber(id)} and the rest
 * give the test's own objects, typed by the traits each lists, and {@code models()} lists them. Nothing loads: each is
 * ready as given, so it is listed loaded, and a load, pin, unload or unpin of it changes nothing.
 *
 * <p>The models are the caller's, made and closed by it: {@link #close} leaves them as they are.
 */
final class StandInProvider implements LocalProvider {
    private static final Set<Capability> ALL = Collections.unmodifiableSet(EnumSet.allOf(Capability.class));
    private final Map<String, Model> models;

    /**
     * Over {@code models}, served by their ids, in the order given.
     *
     * @throws IllegalArgumentException for a null model, one whose id or capabilities are null, or two with the same id
     */
    StandInProvider(List<Model> models) {
        Map<String, Model> byId = new LinkedHashMap<>();
        for (Model m : models) {
            if (m == null) throw new IllegalArgumentException("standIn must be a model, not null");
            String id = m.id();
            if (id == null) throw new IllegalArgumentException("standIn " + m + " has no id(): it is served by its id");
            if (byId.putIfAbsent(id, m) != null)
                throw new IllegalArgumentException("two stand-ins have the id " + id + ": each is served by its id, so each needs its own");
            if (m.capabilities() == null) throw new IllegalArgumentException("standIn " + id + " has no capabilities()");
        }
        this.models = Collections.unmodifiableMap(byId);
    }

    /**
     * Every trait, as a server with every engine has: so that {@code Fornax.speaker(id)} and the rest ask the stand-ins,
     * and refuse as that server would, a stand-in without the trait with an {@code UnsupportedCapabilityException} and
     * an id no stand-in has with an {@code UnknownModelException}, rather than as a {@code Fornax} missing a module.
     */
    @Override public Set<Capability> capabilities() { return ALL; }

    @Override public Model open(String id) { return models.get(id); }

    @Override public List<ModelInfo> models() { return models.values().stream().map(StandInProvider::info).toList(); }

    /** Its own model as listed, whatever the action: nothing loads or unloads, as a stand-in is always ready. */
    @Override public ModelInfo manage(String id, Action action) {
        Model m = models.get(id);
        return m == null ? null : info(m);
    }

    /** As {@link #manage(String, Action)}, whatever the context size: nothing loads. */
    @Override public ModelInfo manage(String id, Action action, int contextLength) { return manage(id, action); }

    /** A stand-in loaded, holding nothing of the budget, of sizes not known. */
    private static ModelInfo info(Model m) {
        return new ModelInfo(m.id(), m.capabilities(), ModelInfo.State.LOADED, 0, -1, -1, false);
    }

    /** Nothing: the models are the caller's to close. */
    @Override public void close() {}
}
