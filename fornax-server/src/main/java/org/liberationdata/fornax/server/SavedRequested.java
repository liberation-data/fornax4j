package org.liberationdata.fornax.server;

import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelRef;
import org.liberationdata.fornax.hub.ModelReferences;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The models named by Hub reference that the server serves because it was asked to, saved in its data directory
 * ({@link FornaxServer.Builder#dataDir}) as {@value #FILE}, beside the pins ({@link SavedPins}), so that they outlast a
 * restart: {@code {"requested": ["org/name:Q4_K_M", "org/name@<commit>:file.gguf"]}}, each by the id
 * {@code GET /v1/models} lists it by. A catalogue set or an embedding model known by name is listed whenever it is on
 * disk, and a path only when the server is started with it, so only a reference is kept ({@link #keeps}): a reranker, a
 * stems model, any GGUF named so. Without this, such a model would leave the listing at the next start and, without
 * {@code --allow-downloads}, couldn't be loaded.
 *
 * <p>A model is added once it is served, and only then ({@link LocalRuntime#requested}, through
 * {@link LocalRuntime#onRequested}): when its download by {@code POST /v1/models/{id}/download} has finished (or at once,
 * for one on disk already), or when a model route has loaded or pinned it ({@link ProviderEngines#manage}), unless the
 * server was started with it ({@code -m}), which serves it whenever it is. A download that fails or is stopped, or a
 * load refused, adds nothing. An unload or an unpin removes nothing: the model is still on disk, and still served. A
 * model is removed only when its files are gone: the server has no route that deletes a model's files, so whoever
 * deletes them (Fornax4j Studio, {@code fornax rm}, a hand on the cache) removes the model, and the next start that
 * doesn't find them in the cache drops it from the file, logging that it did. A download of it adds it again.
 *
 * <p>At start ({@link #restore}), before the pins are restored (a saved pin of such a model needs it served) and before
 * the server listens, each saved model whose files are in the cache is served as requested again: listed, not loaded,
 * and loadable in either way of loading, downloads allowed or not; one whose files aren't is not listed, as a catalogue
 * set not on disk isn't. A file that can't be read or isn't one of these is logged, and the server starts serving none
 * of them; it is left as it is until the next save, which writes only the models added since.
 *
 * <p>Saved whole and at once ({@link DataFiles#write}). A save that fails (a read-only disk, a full one) is logged as a
 * warning, and the download or the load it followed stands: the model is served until the server stops, and the next
 * model added saves the whole set again.
 */
final class SavedRequested {
    /** The file's name in the data directory. */
    static final String FILE = "requested.json";
    /** The key of the list in the file. */
    private static final String KEY = "requested";

    private final Path file;
    private final LocalRuntime runtime;
    /** Whether the server was started with a model, by id ({@link ProviderEngines#startedWith}): not kept here. */
    private final Predicate<String> startedWith;
    private final Consumer<String> log;
    /** The ids saved, in the order added. Under this object's lock, with the save that follows a change. */
    private final Set<String> ids = new LinkedHashSet<>();
    /** Whether the last save failed: the next add saves again even if it changes nothing. Under this object's lock. */
    private boolean unsaved;

    SavedRequested(Path dataDir, LocalRuntime runtime, Predicate<String> startedWith, Consumer<String> log) {
        this.file = dataDir.resolve(FILE);
        this.runtime = runtime;
        this.startedWith = startedWith;
        this.log = log;
    }

    /**
     * Whether a model is kept here: one named by Hub reference ({@code org/name[@revision][:TAG]}), not a catalogue
     * alias or a path, which are served without it.
     */
    static boolean keeps(String id) {
        return !ModelReferences.isPath(id) && ModelCatalog.byName(id).isEmpty() && ModelRef.tryParse(id).isPresent();
    }

    /**
     * Serves each saved model whose files are in the cache as requested again, and drops each whose files aren't (or
     * that isn't a reference), logging it, and then saves the set if it dropped any. Never throws for a model or the
     * file. Then listens for the models added from now on.
     */
    synchronized void restore() {
        try { restoreSaved(); }
        finally { runtime.onRequested(this::add); }
    }

    private void restoreSaved() {
        List<String> saved;
        try { saved = read(file); }
        catch (NoSuchFileException e) { return; }   // nothing downloaded by reference yet
        catch (IOException | RuntimeException e) {
            log.accept("can't read the models downloaded by reference in " + file + " (" + DataFiles.reason(e)
                    + "): starting without them; the next one downloaded replaces the file");
            return;
        }
        boolean changed = false;
        for (String name : saved) {
            if (!keeps(name)) {
                log.accept("not serving " + name + " again, as saved in " + file + ": it isn't a model named by "
                        + "org/name:TAG reference (dropped)");
                changed = true;
                continue;
            }
            boolean onDisk;
            try { onDisk = runtime.models().onDisk(name).isPresent(); }
            catch (RuntimeException e) { onDisk = false; }
            if (!onDisk) {
                log.accept("not serving " + name + " again, as saved in " + file + ": its files aren't in the model "
                        + "cache now (dropped; download it again to serve it)");
                changed = true;
                continue;
            }
            changed |= !ids.add(name);   // a model saved twice: saved again, once
            runtime.requested(name);   // no listener yet: nothing saved for it
        }
        if (changed) save();
    }

    /**
     * After a model was served as requested ({@link LocalRuntime#requested}): adds it if it is kept here
     * ({@link #keeps}) and the server wasn't started with it, and saves the set if it changed, or the last save failed.
     */
    synchronized void add(String id) {
        if (!keeps(id) || startedWith.test(id)) return;
        if (ids.add(id) || unsaved) save();
    }

    private void save() {
        try {
            DataFiles.write(file, Json.obj(KEY, List.copyOf(ids)));
            unsaved = false;
        } catch (IOException | RuntimeException e) {
            unsaved = true;
            log.accept("warning: couldn't save the models downloaded by reference in " + file + " ("
                    + DataFiles.reason(e) + "): they are served until the server stops, and the next one downloaded or "
                    + "loaded saves them again");
        }
    }

    /**
     * The ids a file of these holds, in its order.
     *
     * @throws NoSuchFileException      for no file
     * @throws IllegalArgumentException for one that isn't one of these, as {@link DataFiles#read} refuses it, or whose
     *                                  list has anything but ids
     */
    static List<String> read(Path file) throws IOException {
        Object json = DataFiles.read(file, "a file of models downloaded by reference");
        if (!(json instanceof Map<?, ?> m) || !(m.get(KEY) instanceof List<?> list))
            throw new IllegalArgumentException("it isn't a file of models downloaded by reference: {\"" + KEY
                    + "\": [\"org/name:TAG\", ...]}");
        List<String> out = new ArrayList<>();
        for (Object id : list) {
            if (!(id instanceof String s) || s.isBlank())
                throw new IllegalArgumentException("its \"" + KEY + "\" has " + Json.write(id) + ", not a model's id");
            out.add(s.strip());
        }
        return List.copyOf(out);
    }
}
