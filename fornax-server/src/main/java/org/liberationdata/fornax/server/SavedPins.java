package org.liberationdata.fornax.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The models a server keeps pinned, saved in its data directory ({@link FornaxServer.Builder#dataDir}) as
 * {@value #FILE}, so that a host's pins outlast a restart: {@code {"pinned": ["qwen3-4b", "org/name:Q4_K_M"]}}, each
 * model by its canonical id, as {@code GET /v1/models} lists it.
 *
 * <p>Saved after every pin and unpin, and after an unload of a pinned model (which unpins it, even one that then
 * fails), with what the engines say is pinned then ({@link Engines#pinned}), not what the route said: of two routes
 * racing on one model, the last save has the last word. Saved whole and at once: a temporary file in the same directory, flushed, then renamed over
 * the old one, so a reader (the next start) finds the old set or the new, never half of one. A save that fails (a
 * read-only disk, a full one) is logged as a warning, and the route still answers 200: the pin or unpin it asked for
 * took effect and holds until the server stops; the next save writes the whole set again, so one that works later
 * catches up.
 *
 * <p>At start ({@link #restore}), after the models the server starts with are loaded and before it listens, each saved
 * model is pinned again through {@link Engines#manage}, as {@code POST /v1/models/{id}/pin} pins it, in either way of
 * loading. One that can't be (gone from disk, a name that names nothing here now, over the pin cap or the memory
 * budget) is logged with the reason and dropped from the file, which then says what is pinned, as {@code GET
 * /v1/models} does: a pin that stayed in the file but not in the server could never be unpinned through the routes
 * (a model not on disk is a 404 to them). A file that can't be read or isn't a pins file is logged too, and the server
 * starts with nothing pinned; it is left as it is until the next save replaces it. A server closed meanwhile
 * ({@link #close}) stops there, and drops nothing: its engines refuse every pin then, which says nothing of the pins.
 */
final class SavedPins {
    /** The file's name in the data directory. */
    static final String FILE = "pins.json";
    /** The most of the file read: far more than any set of pins takes, so a huge one is refused, not read whole. */
    static final int MAX_BYTES = 1 << 20;

    private final Path file;
    private final Consumer<String> log;
    /** The canonical ids saved, in the order pinned. Under this object's lock, with the save that follows a change. */
    private final Set<String> ids = new LinkedHashSet<>();
    /** Set as the server closes, before its engines: a {@link #restore} under way then stops, dropping nothing. */
    private volatile boolean closed;

    SavedPins(Path dataDir, Consumer<String> log) {
        this.file = dataDir.resolve(FILE);
        this.log = log;
    }

    /**
     * Pins each saved model again, through the route's own path, logging what isn't, and saves the set again if any
     * was dropped (or saved under a name that isn't its canonical id). Never throws for a pin or a file.
     */
    synchronized void restore(Engines engines) {
        List<String> saved;
        try { saved = read(file); }
        catch (NoSuchFileException e) { return; }   // nothing pinned yet
        catch (IOException | RuntimeException e) {
            log.accept("can't read the saved pins in " + file + " (" + reason(e) + "): starting with no model pinned; the "
                    + "next pin or unpin replaces the file");
            return;
        }
        boolean changed = false;
        for (String id : saved) {
            try {
                String pinned = engines.manage(id, Engines.Action.PIN).id();
                ids.add(pinned);
                changed |= !pinned.equals(id);
                log.accept("pinned " + pinned + " again, as saved in " + file);
            } catch (RuntimeException | Error e) {   // as a route's: an Error (a native library that won't link) too
                if (closed) return;   // the rest stay saved, for the next start
                changed = true;
                ApiError told = e instanceof ApiError a ? a : ApiError.server(e);
                log.accept("not pinning " + id + " again, as saved in " + file + ": " + told.getMessage()
                        + " (dropped from the saved pins)");
            }
        }
        if (changed) save();
    }

    /**
     * After a model route's {@code action} on the model {@code id} (canonical) succeeded: saves the pins if the model's
     * pin changed, or the route was a pin or an unpin.
     */
    synchronized void changed(Engines engines, String id, Engines.Action action) {
        boolean changed = engines.pinned(id) ? ids.add(id) : ids.remove(id);
        if (changed || action == Engines.Action.PIN || action == Engines.Action.UNPIN) save();
    }

    /**
     * After a model route failed: saves the pins if a model saved as pinned no longer is, as after an unload that
     * unpinned it and then couldn't close it ({@link org.liberationdata.fornax.ModelPool#unload}).
     */
    synchronized void failed(Engines engines) {
        if (ids.removeIf(id -> !engines.pinned(id))) save();
    }

    /** The server is closing: a {@link #restore} under way drops no pin it then can't pin. */
    void close() { closed = true; }

    private void save() {
        try { write(file, ids); }
        catch (IOException | RuntimeException e) {
            log.accept("warning: couldn't save the pins in " + file + " (" + reason(e) + "): they hold until the server "
                    + "stops, and the next pin or unpin saves them again");
        }
    }

    private static String reason(Exception e) {
        return e.getMessage() != null ? e.getClass().getSimpleName() + ": " + e.getMessage() : e.toString();
    }

    /**
     * The ids a pins file holds.
     *
     * @throws NoSuchFileException for no file
     * @throws IllegalArgumentException for one that isn't a pins file (over {@link #MAX_BYTES} included), or isn't a
     *     regular file: a FIFO no one writes would hold the open, and the start, for ever
     */
    static List<String> read(Path file) throws IOException {
        if (!Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class).isRegularFile())
            throw new IllegalArgumentException("it " + ApiKeys.NOT_REGULAR);
        byte[] content;
        try (InputStream in = Files.newInputStream(file)) { content = in.readNBytes(MAX_BYTES + 1); }
        if (content.length > MAX_BYTES) throw new IllegalArgumentException("it is over 1 MiB, too big to be a pins file");
        Object json = org.liberationdata.fornax.Json.parse(new String(content, StandardCharsets.UTF_8));
        if (!(json instanceof Map<?, ?> m) || !(m.get("pinned") instanceof List<?> pinned))
            throw new IllegalArgumentException("it isn't a pins file: {\"pinned\": [\"model\", ...]}");
        List<String> out = new ArrayList<>();
        for (Object id : pinned) {
            if (!(id instanceof String s) || s.isBlank())
                throw new IllegalArgumentException("its \"pinned\" has " + Json.write(id) + ", not a model's id");
            out.add(s);
        }
        return out;
    }

    /**
     * Writes the ids to the file at once: a temporary file beside it, flushed to disk, renamed over it, and the directory
     * flushed. Atomic where the platform renames atomically; where it doesn't, a plain replace. The directory is made if
     * need be; the temporary file is gone afterwards, whether or not the write worked.
     */
    static void write(Path file, Set<String> ids) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "." + file.getFileName() + ".", ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer b = ByteBuffer.wrap((Json.write(Json.obj("pinned", List.copyOf(ids))) + "\n")
                        .getBytes(StandardCharsets.UTF_8));
                while (b.hasRemaining()) ch.write(b);
                ch.force(true);
            }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            ApiKeys.syncDirectory(dir);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
