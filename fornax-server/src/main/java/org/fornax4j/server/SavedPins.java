package org.fornax4j.server;

import org.fornax4j.api.spi.LocalProvider;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The models the server's user pinned, saved in its data directory ({@link FornaxServer.Builder#dataDir}) as
 * {@value #FILE}, so that a host's pins outlast a restart: {@code {"pinned": ["qwen3-4b", "org/name:Q4_K_M"]}}, each
 * model by its canonical id ({@link Engines#canonical}), as {@code GET /v1/models} lists it. A model pinned with a
 * context chosen for it has its size too, by id, beside the list: {@code "context_lengths": {"qwen3-4b": 32768}}. A
 * file without it (one saved before sizes were) is read as pins at the default context, and a server from before sizes
 * reads a file with it, as it reads only {@code pinned}. Which size a pin is saved with is worked out from what the
 * route asked and what the model then has, once the pin has succeeded ({@link #changed}), so a pin refused saves
 * nothing.
 *
 * <p>Pins are absolute, so the set is what the user pinned, not what the pool holds pinned now: a pin is taken out only
 * by an unpin or an unload of the model, never because the model couldn't be pinned. A pin that succeeds adds its model
 * ({@link #changed}); an unpin or an unload removes it, as does one that failed with the model no longer pinned in the
 * pool ({@link #failed}): one that unpinned it and then couldn't close it, or one for a model not on disk now, or a name
 * that names nothing here, which only the saved set still holds. Of two routes racing on one model, the one that saves
 * last has the last word, as it reads whether the pool has the model pinned then ({@link Engines#pinned}).
 *
 * <p>Saved whole and at once: a temporary file in the same directory, flushed, then renamed over the old one, so a
 * reader (the next start) finds the old set or the new, never half of one. A save that fails (a read-only disk, a full
 * one) is logged as a warning, and the route still answers 200: the pin or unpin it asked for took effect and holds
 * until the server stops; the next save writes the whole set again, so one that works later catches up.
 *
 * <p>At start ({@link #restore}), before the models the server starts with load (so that the pins win the memory
 * budget) and before it listens, each saved model is pinned again through {@link Engines#manage}, as {@code POST
 * /v1/models/{id}/pin} pins it, in either way of loading. One that can't be (not on disk now, as on a disk not mounted or
 * during a download again; a name that names nothing here; over the pin cap or the memory budget; a load that throws) is
 * logged with the reason and kept (those the server's rules or its allowed-models file refuse, {@link Access#refusal},
 * together instead, in one line, by count and the first {@link #NAMED} names, without their reasons): it is pinned at
 * the next start that can, and until then {@code GET /v1/models} lists it, if it is on disk, as pinned
 * and not loaded, as the model routes' answers do. A load of such a model is a pin (a model route's {@link #pinsOnLoad}, the start's {@link #pinLoaded}, and a request's, through the runtime's
 * {@link org.fornax4j.LocalRuntime#savedPins}, which {@link #saved} answers), so the pin is honoured as soon as it can be; one that then fails (the pin
 * cap, the memory budget) fails the load, and the pin stays saved. A request's pin is decided as the server's own work
 * ({@link Access#savedPin}): one the rules refuse is logged and not applied, the request loads its model without it, and
 * the next request that loads it decides it again. A file that can't be read or isn't a pins file is logged too, and the
 * server starts with nothing pinned; it is left as it is until the next save replaces it. A server closed meanwhile
 * ({@link #close}) stops there and saves nothing.
 */
final class SavedPins {
    /** The file's name in the data directory. */
    static final String FILE = "pins.json";
    /** The most of the file read: far more than any set of pins takes, so a huge one is refused, not read whole. */
    static final int MAX_BYTES = DataFiles.MAX_BYTES;

    /** The most refused saved pins that {@link #restore}'s line names ({@link #logRefused}); the rest it counts. */
    static final int NAMED = 10;
    /** How a pin not pinned again at start is kept, as {@link #restore} logs it. */
    private static final String KEPT =
            " (kept in the saved pins: pinned at the next start that can, or let go by an unpin or unload)";

    private final Path file;
    private final Consumer<String> log;
    /** The canonical ids saved, in the order pinned. Under this object's lock, with the save that follows a change. */
    private final Set<String> ids = new LinkedHashSet<>();
    /** The context each of {@link #ids} was pinned with, where one was chosen, by id. Under this object's lock. */
    private final Map<String, Integer> contexts = new java.util.LinkedHashMap<>();
    /**
     * Set as the server closes, before its engines: a {@link #restore} under way then stops, and a route failing then
     * clears nothing, as a closed pool refuses or unpins everything, which says nothing of the user's pins.
     */
    private volatile boolean closed;

    SavedPins(Path dataDir, Consumer<String> log) {
        this.file = dataDir.resolve(FILE);
        this.log = log;
    }

    /**
     * Pins each saved model again, through the route's own path, logging each one that can't be and keeping it (those
     * refused, {@link #logRefused}, in one line, logged too if the server closes meanwhile), and saves the set again if
     * any was saved under a name that isn't its canonical id. Never throws for a pin or a file.
     */
    synchronized void restore(Engines engines) {
        Saved saved;
        try { saved = load(file); }
        catch (NoSuchFileException e) { return; }   // nothing pinned yet
        catch (IOException | RuntimeException e) {
            log.accept("can't read the saved pins in " + file + " (" + DataFiles.reason(e) + "): starting with no "
                    + "model pinned; the next pin or unpin replaces the file");
            return;
        }
        boolean changed = false;
        List<String> refused = new ArrayList<>();   // the server refuses them (Access.refusal): one line for all, not one each
        for (String name : saved.ids()) {
            String id;
            int context = saved.contexts().getOrDefault(name, 0);
            // its size, before its pin: the runtime's load of it gets it (LocalRuntime.context), where its engine takes
            // a size; one that takes none (jitllm) pins it with the default, the size kept for a start that takes it
            if (context > 0) contexts.put(engines.canonical(name), context);
            try {
                Engines.Listed m = engines.manage(name, LocalProvider.Action.PIN);
                id = m.id();
                int has = m.contextLength();
                // its saved size, if it has it: an engine that takes none (jitllm) pinned it at the default
                log.accept("pinned " + id + " again" + (context > 0 && has == context ? " with a context of " + has
                        + " tokens" : "") + ", as saved in " + file);
            } catch (RuntimeException | Error e) {   // as a route's: an Error (a native library that won't link) too
                if (closed) {   // nothing saved: the file keeps every pin, for the next start
                    logRefused(refused);
                    return;
                }
                id = engines.canonical(name);
                if (Access.refusal(e) != null) refused.add(name);
                else {
                    ApiError told = e instanceof ApiError a ? a : ApiError.server(e);
                    log.accept("not pinning " + name + " again, as saved in " + file + ": " + told.getMessage() + KEPT);
                }
            }
            changed |= !ids.add(id) || !id.equals(name);   // a model saved twice, or by another name: saved again
            if (context > 0) contexts.put(id, context);
        }
        logRefused(refused);
        if (changed) save();
    }

    /**
     * Logs, in one line, the saved pins {@link #restore} found the server's rules or its allowed-models file refuse
     * ({@link Access#refusal}): their count, the first {@link #NAMED} names and how many more; nothing for none.
     */
    private void logRefused(List<String> refused) {
        if (refused.isEmpty()) return;
        int n = refused.size();
        String names = String.join(", ", refused.subList(0, Math.min(n, NAMED)))
                + (n > NAMED ? ", and " + (n - NAMED) + " more" : "");
        log.accept("not pinning " + n + " saved model" + (n == 1 ? "" : "s") + " again, as saved in " + file
                + ": the server's rules or its allowed-models file refuse " + names + KEPT);
    }

    /**
     * After a model route's {@code action} on the model {@code id} (canonical) succeeded, and only then: a pin adds it,
     * an unpin or an unload removes it, each as the pool has it pinned now; and saves the pins if they changed, or the
     * route was a pin or an unpin (which saves the whole set again after a save that failed). A load changes no pin,
     * but a load with a size of a model saved as pinned saves that size if it isn't the one the pin has: the model has
     * it now, as a pinned model that failed is loaded anew with the size a load asks.
     *
     * <p>A pin's size: {@code requested}, the {@code context_length} it asked for, if any; else, for a model saved as
     * pinned already, the size saved with it, or none, kept (an engine that takes no size, jitllm, pins it at the default,
     * and the size is for a start that takes one, as {@link #restore} keeps it; one that takes a size gave it that size);
     * else {@code loaded}, the context the model has as listed, if it isn't the one a load without a size would give it
     * ({@link Engines#defaultContextLength}), as a model loaded with a size and then pinned has; else none, so the pin
     * follows {@code --ctx}. A model loaded with a size equal to the default and then pinned without one follows
     * {@code --ctx} too: nothing tells that size from the default once loaded.
     */
    synchronized void changed(Engines engines, String id, LocalProvider.Action action, int requested, int loaded) {
        if (action == LocalProvider.Action.LOAD) {
            // a size asked of a pinned model that succeeded: it has that size now (one that failed loaded anew with it)
            if (requested > 0 && ids.contains(id) && engines.pinned(id)
                    && requested != contexts.getOrDefault(id, engines.defaultContextLength(id))) {
                contexts.put(id, requested);
                save();
            }
            return;
        }
        boolean changed;
        if (engines.pinned(id)) {
            boolean already = !ids.add(id);
            changed = !already;
            int context = requested > 0 ? requested
                    : already ? contexts.getOrDefault(id, 0)
                    : loaded > 0 && loaded != engines.defaultContextLength(id) ? loaded : 0;
            Integer before = context > 0 ? contexts.put(id, context) : contexts.remove(id);
            changed |= !java.util.Objects.equals(before, context > 0 ? context : null);
        } else {
            changed = ids.remove(id);
            contexts.remove(id);
        }
        if (changed || action != LocalProvider.Action.UNLOAD) save();
    }

    /**
     * After a model route on the model {@code name} failed: an unpin or an unload removes it if the pool hasn't it pinned
     * now, and saves the pins: one that unpinned it and then couldn't close it ({@link
     * org.fornax4j.ModelPool#unload}), or one for a model saved as pinned that isn't on disk now or isn't
     * known here, which only this set still holds. A load or a pin that failed changes no pin.
     *
     * @return whether it removed the model, so that the route can answer that it is unpinned
     */
    synchronized boolean failed(Engines engines, String name, LocalProvider.Action action) {
        if (closed || action == LocalProvider.Action.LOAD || action == LocalProvider.Action.PIN) return false;
        String id = engines.canonical(name);
        if (engines.pinned(id) || !(ids.remove(id) | ids.remove(name))) return false;
        contexts.remove(id);
        contexts.remove(name);
        save();
        return true;
    }

    /** Whether the model {@code id} (canonical) is saved as pinned. */
    synchronized boolean saved(String id) { return ids.contains(id); }

    /**
     * The context the model {@code id} (canonical) was pinned with, if it is saved as pinned with one; else 0: what a
     * load of it without a size gets ({@link org.fornax4j.LocalRuntime#savedPins(java.util.function.Predicate,
     * java.util.function.ToIntFunction)}), as the pin is honoured with it.
     */
    synchronized int context(String id) { return contexts.getOrDefault(id, 0); }

    /**
     * Whether a load of the model is to be a pin: it is saved as pinned, but the pool hasn't it pinned (a pin kept from
     * a start that couldn't honour it). Pins are absolute, so such a model loads only as a pin, and is pinned as soon as
     * it can be.
     */
    boolean pinsOnLoad(Engines engines, String name) {
        return saved(engines.canonical(name)) && !engines.pinned(name);
    }

    /**
     * After the models the server starts with loaded: pins each that is saved as pinned, is loaded or loading
     * ({@link Engines#loaded}) and isn't pinned (its pin couldn't be honoured at {@link #restore}, as one over the pin
     * cap), as their load is a pin, in the order saved. It goes over the saved pins, not the models {@link
     * Engines#models} lists, so a start with none saved reads no model's files.
     *
     * @throws IllegalStateException for one that can't be pinned, which fails the start, as a model it starts with that
     *                               won't load does
     */
    void pinLoaded(Engines engines) {
        List<String> saved;
        synchronized (this) { saved = List.copyOf(ids); }
        for (String id : saved) {
            if (closed) return;
            if (engines.pinned(id) || !engines.loaded(id)) continue;
            try {
                Engines.Listed pinned = engines.manage(id, LocalProvider.Action.PIN);
                changed(engines, pinned.id(), LocalProvider.Action.PIN, 0, pinned.contextLength());
            }
            catch (RuntimeException e) {
                throw new IllegalStateException(id + " is saved as pinned, so it loads only as a pin, and it can't be "
                        + "pinned: " + e.getMessage(), e);
            }
        }
    }

    /** The saved pins that are pinned now, as {@link #restore} and {@link #pinLoaded} left them: what a warm-up runs on. */
    synchronized List<String> pinned(Engines engines) { return ids.stream().filter(engines::pinned).toList(); }

    /** The server is closing: a {@link #restore} under way stops, and saves nothing, nor does a route that fails. */
    void close() { closed = true; }

    private void save() {
        try { write(file, ids, contexts); }
        catch (IOException | RuntimeException e) {
            log.accept("warning: couldn't save the pins in " + file + " (" + DataFiles.reason(e) + "): they hold "
                    + "until the server stops, and the next pin or unpin saves them again");
        }
    }

    /** The ids a pins file holds ({@link #load}). */
    static List<String> read(Path file) throws IOException { return load(file).ids(); }

    /** What a pins file holds: the ids, in the order pinned, and the context each was pinned with where it has one. */
    record Saved(List<String> ids, Map<String, Integer> contexts) {}

    /**
     * What a pins file holds. Its {@code context_lengths}, if any, is an object of whole numbers of 1 or more, by id;
     * a file without it has none.
     *
     * @throws NoSuchFileException for no file
     * @throws IllegalArgumentException for one that isn't a pins file (over {@link #MAX_BYTES} included), or isn't a
     *     regular file: a FIFO no one writes would hold the open, and the start, for ever
     */
    static Saved load(Path file) throws IOException {
        Object json = DataFiles.read(file, "a pins file");
        if (!(json instanceof Map<?, ?> m) || !(m.get("pinned") instanceof List<?> pinned))
            throw new IllegalArgumentException("it isn't a pins file: {\"pinned\": [\"model\", ...]}");
        List<String> out = new ArrayList<>();
        for (Object id : pinned) {
            if (!(id instanceof String s) || s.isBlank())
                throw new IllegalArgumentException("its \"pinned\" has " + Json.write(id) + ", not a model's id");
            out.add(s);
        }
        Map<String, Integer> contexts = new java.util.LinkedHashMap<>();
        Object sizes = m.get(CONTEXTS);
        if (sizes != null && !(sizes instanceof Map<?, ?>))
            throw new IllegalArgumentException("its \"" + CONTEXTS + "\" isn't an object of context sizes by model");
        if (sizes instanceof Map<?, ?> byId) for (var e : byId.entrySet()) {
            if (!(e.getValue() instanceof Long n) || n < 1 || n > Integer.MAX_VALUE)
                throw new IllegalArgumentException("its \"" + CONTEXTS + "\" has " + Json.write(e.getValue()) + " for "
                        + e.getKey() + ", not a context size");
            contexts.put((String) e.getKey(), n.intValue());
        }
        return new Saved(List.copyOf(out), contexts);
    }

    /** The key of the sizes beside {@code pinned}: one a server from before sizes doesn't read. */
    static final String CONTEXTS = "context_lengths";

    /**
     * Writes the ids, and the sizes of those pinned with one, to the file at once ({@link DataFiles#write}): the old
     * file or the new, never half of one.
     */
    static void write(Path file, Set<String> ids, Map<String, Integer> contexts) throws IOException {
        Map<String, Object> saved = Json.obj("pinned", List.copyOf(ids));
        if (!contexts.isEmpty()) saved.put(CONTEXTS, new java.util.LinkedHashMap<>(contexts));
        DataFiles.write(file, saved);
    }
}
