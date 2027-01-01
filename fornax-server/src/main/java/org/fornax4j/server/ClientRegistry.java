package org.fornax4j.server;

import org.fornax4j.api.internal.Clients;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * The client registry (F4J-001 Rule 5.1, #1450): the apps that have registered with {@code POST /v1/clients}, each
 * with its name and the range of Fornax4j versions it works with, so that an update prompt can name the apps an update
 * affects. Kept in {@value #FILE}, format 1 as the sharing spec's §5 gives it, in the account's Fornax4j folder beside
 * the install record ({@link FornaxServer.Builder#clientsFile}); in memory alone where the server is given none.
 *
 * <p>Bounded: at most {@value #MAX_CLIENTS} apps, a new one past that refused (a 409), and the file read with a cap
 * ({@link DataFiles#MAX_BYTES}). A file that can't be read, isn't a registry, or is of a format this server doesn't
 * know is logged once, as the server starts, and the server starts with no apps registered; it never fails the start.
 * One of another format (a newer Fornax4j's) is never written over: registrations are then held in memory alone. An
 * entry in a format-1 file that fails the checks a registration is held to, or repeats an id, is dropped, and the count
 * dropped logged, never what it said.
 *
 * <p>Written whole and at once, readable and writable by the account alone ({@link DataFiles#writeOwnerOnlyOwnTemp}),
 * so a crash mid-write leaves the old file. Every server on the account may share the file (Studio's and a second one,
 * or one stopping as the next starts), each holding what it read at its start, so a save merges rather than writes
 * memory over the file: under {@code clients.json.lock}, it reads the file again, puts in the entries this server
 * registered since its last save, and for the rest only moves {@code lastSeen} on, and writes that. So no server loses
 * another's registration, nor moves an app's {@code lastSeen} back. One case is left: a server whose save failed while it
 * held an app's registration writes it at its next save, over a newer one another server saved meanwhile (format 1 has
 * nothing that orders two registrations); the app is still listed, and registers again at its next connect.
 * A registration saves at once; {@code lastSeen} is kept in memory, moved on
 * at most once a minute per app ({@link #SEEN_EVERY}), and saved lazily: with the next registration, by the first
 * request a minute or more after the last save (on a thread of its own, never the request's), and on close. A save that
 * fails is logged once until one works again, and what it held stays in memory; so does one that finds the lock held
 * longer than {@link #LOCK_WAIT} (a wedged server: a crashed one lets go as it ends), or something other than a file at
 * {@code clients.json.lock}, so neither a registration's request nor the server's stop waits without end.
 *
 * <p>It lists no work and no usage. The label a request gives ({@value Clients#HEADER}, {@link #label}) counts only as
 * a registered id, so no free text from a request goes anywhere. Thread-safe.
 */
final class ClientRegistry implements AutoCloseable {
    /** The file's name in the account's Fornax4j folder, or the data folder where there is none. */
    static final String FILE = "clients.json";
    /** The format this server reads and writes. */
    static final int FORMAT = 1;
    /** The most apps held. */
    static final int MAX_CLIENTS = 256;
    /** How often an app's {@code lastSeen} moves on, at most, and how often it is saved for being seen. */
    static final Duration SEEN_EVERY = Duration.ofMinutes(1);
    /** How recently an app is seen to be {@code connected}. */
    static final Duration CONNECTED = Duration.ofMinutes(5);
    /**
     * The most a save waits for {@code clients.json.lock}: another server that holds it that long is wedged (a crashed
     * one lets go as it ends), and a registration waits on its request thread, a close on the server's stop.
     */
    static final Duration LOCK_WAIT = Duration.ofSeconds(5);

    /** One app, as registered; its times to the second, as the file has them. */
    private record Entry(String id, String name, String versions, String appVersion, Instant registered,
                         Instant lastSeen) {
        Entry seen(Instant t) { return new Entry(id, name, versions, appVersion, registered, t); }

        /** As the file has it: {@code appVersion} and {@code lastSeen} left out where there are none. */
        Map<String, Object> file() {
            Map<String, Object> m = Json.obj("id", id, "name", name, "versions", versions);
            if (appVersion != null) m.put("appVersion", appVersion);
            m.put("registered", registered.toString());
            if (lastSeen != null) m.put("lastSeen", lastSeen.toString());
            return m;
        }

        /** As {@code GET /v1/clients} lists it, as of {@code now}. */
        Map<String, Object> listed(Instant now) {
            return Json.obj("id", id, "name", name, "versions", versions, "appVersion", appVersion,
                    "registered", registered.toString(), "lastSeen", lastSeen == null ? null : lastSeen.toString(),
                    "connected", lastSeen != null && now.isBefore(lastSeen.plus(CONNECTED)));
        }
    }

    private final Path file;
    private final InstantSource clock;
    private final Consumer<String> log;
    /** Where a save for an app seen runs: a virtual thread of its own, or a test's. */
    private final Executor flusher;
    private final DataFiles.Mover mover;
    /** {@link #LOCK_WAIT}, or a test's. */
    private final Duration lockWait;
    /** The apps, in the order first registered. Under this object's lock. */
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    /**
     * Held by a save from its read to its rename: this JVM's registries one at a time (two servers of one JVM may share
     * a file, and on POSIX closing any channel to the lock file lets go of this process's lock on it), before the file
     * lock that keeps other processes out.
     */
    private static final ReentrantLock WRITING = new ReentrantLock();
    /**
     * Under this object's lock: whether the file may be written, false for one of a format this server doesn't know
     * (at start, or written since by a newer server); the ids registered since the last save, whose entries a save puts
     * in whole; whether memory holds what the file doesn't; when the last save began; one running.
     */
    private boolean writable;
    private final Set<String> registeredSince = new HashSet<>();
    private boolean dirty;
    private Instant lastSave;
    private boolean flushing;
    /** Whether the last save failed, so that a run of failures is logged once. Under this object's lock. */
    private boolean saveFailing;

    /** The registry in {@code file} (in memory alone for null), read now; saved for an app seen on a thread apart. */
    ClientRegistry(Path file, InstantSource clock, Consumer<String> log) {
        this(file, clock, log, r -> Thread.ofVirtual().name("fornax-clients-save").start(r), DataFiles::moveOver);
    }

    /**
     * {@link #ClientRegistry(Path, InstantSource, Consumer)}, its saves for an app seen run by {@code flusher}, and its
     * files renamed into place by {@code mover}.
     */
    ClientRegistry(Path file, InstantSource clock, Consumer<String> log, Executor flusher, DataFiles.Mover mover) {
        this(file, clock, log, flusher, mover, LOCK_WAIT);
    }

    /** {@link #ClientRegistry(Path, InstantSource, Consumer, Executor, DataFiles.Mover)}, waiting {@code lockWait}. */
    ClientRegistry(Path file, InstantSource clock, Consumer<String> log, Executor flusher, DataFiles.Mover mover,
                   Duration lockWait) {
        this.file = file;
        this.clock = clock;
        this.log = log;
        this.flusher = flusher;
        this.mover = mover;
        this.lockWait = lockWait;
        Loaded loaded = file == null ? null : read(true);
        if (loaded != null) entries.putAll(loaded.entries());
        this.writable = loaded == null || loaded.writable();
    }

    /** What the file holds: its entries, checked, and whether it may be written (false for another format). */
    private record Loaded(Map<String, Entry> entries, boolean writable) {}

    /** Now, to the second, as the file keeps times. */
    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.SECONDS); }

    /**
     * Reads the file: as the server starts ({@code starting}), logging once what it couldn't take; and before each save,
     * quietly, to merge into. A file that is missing, can't be read, or isn't a registry holds no entries and may be
     * written; one of another format may not.
     */
    private Loaded read(boolean starting) {
        Map<String, Entry> got = new LinkedHashMap<>();
        Object json;
        try {
            json = DataFiles.read(file, "a client registry");
        } catch (NoSuchFileException e) {
            return new Loaded(got, true);   // no app registered yet
        } catch (IOException | RuntimeException e) {
            if (starting)
                log.accept("can't read the client registry in " + file + " (" + DataFiles.reason(e) + "): starting "
                        + "with no apps registered; the next registration replaces it");
            return new Loaded(got, true);
        }
        if (!(json instanceof Map<?, ?> m) || !m.containsKey("format")) {
            if (starting)
                log.accept("the client registry in " + file + " isn't one ({\"format\": " + FORMAT + ", \"clients\": "
                        + "[...]}): starting with no apps registered; the next registration replaces it");
            return new Loaded(got, true);
        }
        Object format = m.get("format");
        if (!(format instanceof Number n) || n.doubleValue() != FORMAT) {
            if (starting)
                log.accept("the client registry in " + file + " is format " + Json.write(format) + ", which this "
                        + "server doesn't know (a newer Fornax4j's?): starting with no apps registered, and leaving the "
                        + "file as it is; apps that register now are kept until the server stops");
            return new Loaded(got, false);
        }
        if (!(m.get("clients") instanceof List<?> list)) {
            if (starting)
                log.accept("the client registry in " + file + " has no list of clients: starting with no apps "
                        + "registered; the next registration replaces it");
            return new Loaded(got, true);
        }
        int dropped = 0;
        for (Object o : list) {
            Entry e = entry(o);
            if (e == null || got.containsKey(e.id()) || got.size() >= MAX_CLIENTS) dropped++;
            else got.put(e.id(), e);
        }
        if (starting && dropped > 0)
            log.accept("dropped " + dropped + " of the " + list.size() + " entries in the client registry " + file
                    + ": each failed the checks a registration is held to, repeated an id, or was past the "
                    + MAX_CLIENTS + " apps kept; the next save leaves them out");
        return new Loaded(got, true);
    }

    /** The entry a file's {@code o} is, held to a registration's checks; null for one that fails them. */
    private static Entry entry(Object o) {
        if (!(o instanceof Map<?, ?> m)) return null;
        Object id = m.get("id"), name = m.get("name"), versions = m.get("versions"), appVersion = m.get("appVersion");
        if (Clients.idProblem(id) != null || Clients.nameProblem(name) != null
                || Clients.versionsProblem(versions) != null || Clients.appVersionProblem(appVersion) != null)
            return null;
        Instant registered = instant(m.get("registered")), lastSeen = instant(m.get("lastSeen"));
        if (registered == null || m.get("lastSeen") != null && lastSeen == null) return null;
        return new Entry((String) id, (String) name, ((String) versions).strip(), (String) appVersion, registered,
                lastSeen);
    }

    /** An ISO-8601 instant, to the second; null for anything else. */
    private static Instant instant(Object o) {
        if (!(o instanceof String s)) return null;
        try { return Instant.parse(s).truncatedTo(ChronoUnit.SECONDS); }
        catch (DateTimeParseException e) { return null; }
    }

    /**
     * Registers the app {@code body} says ({@code POST /v1/clients}), or updates its own entry: its name, versions and
     * app version as sent now, its {@code registered} kept from the first time, and seen now. Fields other than
     * these are dropped. Saved at once, where there is a file; a save that fails is logged, and the app stays
     * registered in memory.
     *
     * @return the entry, as {@link #list} lists it
     * @throws ApiError a 400 for a field that fails its check ({@link Clients}), naming it; a 409 for a new app past
     *                  {@value #MAX_CLIENTS}
     */
    Map<String, Object> register(Map<String, Object> body) {
        Object id = body.get("id"), name = body.get("name"), versions = body.get("versions"),
                appVersion = body.get("appVersion");
        check(Clients.idProblem(id), "id");
        check(Clients.nameProblem(name), "name");
        check(Clients.versionsProblem(versions), "versions");
        check(Clients.appVersionProblem(appVersion), "appVersion");
        Map<String, Object> listed;
        synchronized (this) {
            Instant t = now();
            Entry old = entries.get((String) id);
            if (old == null && entries.size() >= MAX_CLIENTS)
                throw new ApiError(409, "invalid_request_error", "the server has " + MAX_CLIENTS + " apps registered "
                        + "already, the most it keeps", null, "too_many_clients");
            Entry e = new Entry((String) id, (String) name, ((String) versions).strip(), (String) appVersion,
                    old != null ? old.registered() : t, t);
            entries.put(e.id(), e);
            registeredSince.add(e.id());
            dirty = true;
            listed = e.listed(t);
        }
        save();
        return listed;
    }

    private static void check(String problem, String field) {
        if (problem != null) throw ApiError.badRequest(problem, field);
    }

    /** The apps registered, in the order first registered, each as {@code GET /v1/clients} lists it. */
    synchronized List<Map<String, Object>> list() {
        Instant t = now();
        List<Map<String, Object>> out = new ArrayList<>(entries.size());
        for (Entry e : entries.values()) out.add(e.listed(t));
        return out;
    }

    /**
     * The registered app a request's {@value Clients#HEADER} names, given its values as sent: that app's id, marked
     * seen, when there is one value and it is a registered id (stripped, as a header's value is read); null for none,
     * one sent twice, or any other value, which goes nowhere.
     */
    String label(List<String> values) {
        if (values == null || values.size() != 1 || values.getFirst() == null) return null;
        String v = values.getFirst().strip();
        if (v.length() > Clients.MAX_ID) return null;
        String id;
        boolean flush;
        synchronized (this) {
            Entry e = entries.get(v);
            if (e == null) return null;
            id = e.id();
            Instant t = now();
            if (e.lastSeen() == null || !t.isBefore(e.lastSeen().plus(SEEN_EVERY))) {
                entries.put(id, e.seen(t));
                dirty = true;
            }
            flush = dirty && !flushing && file != null && writable
                    && (lastSave == null || !t.isBefore(lastSave.plus(SEEN_EVERY)));
            if (flush) flushing = true;
        }
        if (flush) {
            flusher.execute(() -> {
                try { save(); }
                finally { synchronized (this) { flushing = false; } }
            });
        }
        return id;
    }

    /**
     * Saves what memory holds that the file doesn't, if anything, where there is a file that may be written: merged
     * into the file as it is now ({@link #merge}), under its lock.
     */
    private void save() {
        if (file == null) return;
        Set<String> mine = Set.of();
        // first: a save under way is waited for, as close must; but for a bounded time, as it waits a bounded time for
        // the file lock. Then this JVM's saves one at a time, and the file lock keeping other processes out
        try {
            if (!WRITING.tryLock(lockWait.toNanos() * 2, TimeUnit.NANOSECONDS)) {
                failed(new IOException("another save in this process took over " + lockWait.toMillis() * 2 + " ms"),
                        mine);
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failed(new IOException("interrupted waiting for another save"), mine);
            return;
        }
        try {
            synchronized (this) { if (!writable || !dirty) return; }
            Path dir = file.toAbsolutePath().getParent();
            Files.createDirectories(dir);
            Path lockFile = dir.resolve(file.getFileName() + ".lock");
            // a FIFO there would hold the open up until someone reads it: a regular file or none, never a link
            try {
                if (!Files.readAttributes(lockFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                        .isRegularFile())
                    throw new IOException(lockFile + " isn't a regular file");
            } catch (NoSuchFileException e) { /* made now */ }
            try (FileChannel lock = FileChannel.open(lockFile, Set.<OpenOption>of(
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS), ownerOnly(dir))) {
                // released as the channel closes; a server that crashed let go as it ended, one that holds it this
                // long is wedged, and this save fails rather than hold up the request or the stop that made it
                long end = System.nanoTime() + lockWait.toNanos();
                while (lock.tryLock() == null) {
                    if (System.nanoTime() - end >= 0)
                        throw new IOException("another process has held " + lockFile + " for over "
                                + lockWait.toMillis() + " ms");
                    Thread.sleep(20);
                }
                Loaded onDisk = read(false);
                Map<String, Object> doc;
                synchronized (this) {
                    if (!dirty || !writable) return;
                    if (!onDisk.writable()) {   // a newer Fornax4j's server wrote it since this one started
                        writable = false;
                        log.accept("the client registry in " + file + " is now of a format this server doesn't know "
                                + "(a newer Fornax4j's?): leaving it as it is; apps that register now are kept until "
                                + "the server stops");
                        return;
                    }
                    mine = Set.copyOf(registeredSince);
                    List<Map<String, Object>> clients = new ArrayList<>();
                    for (Entry e : merge(onDisk.entries(), entries, mine).values()) clients.add(e.file());
                    doc = Json.obj("format", FORMAT, "clients", clients);
                    registeredSince.clear();
                    dirty = false;
                    lastSave = now();
                }
                DataFiles.writeOwnerOnlyOwnTemp(file, doc, mover);
            }
            boolean was;
            synchronized (this) { was = saveFailing; saveFailing = false; }
            if (was) log.accept("the client registry in " + file + " is saved again");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failed(new IOException("interrupted waiting for " + file.getFileName() + ".lock"), mine);
        } catch (IOException | RuntimeException e) {
            failed(e, mine);
        } finally {
            WRITING.unlock();
        }
    }

    /**
     * A save that failed: what it held ({@code mine}) kept for the next, and a run of failures logged once. It counts
     * as a save for when an app seen saves next ({@link #label}): a minute on, not at every request that names one.
     */
    private void failed(Exception e, Set<String> mine) {
        boolean was;
        synchronized (this) {
            lastSave = now();
            dirty = true;
            registeredSince.addAll(mine);
            was = saveFailing;
            saveFailing = true;
        }
        if (!was)
            log.accept("warning: couldn't save the client registry in " + file + " (" + DataFiles.reason(e)
                    + "): the apps registered are kept until the server stops, and the next registration "
                    + "saves them again");
    }

    /** Owner-only from the start, where {@code dir}'s file system has POSIX modes; as the folder gives elsewhere. */
    private static FileAttribute<?>[] ownerOnly(Path dir) throws IOException {
        return Files.getFileStore(dir).supportsFileAttributeView(PosixFileAttributeView.class)
                ? new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))}
                : new FileAttribute<?>[0];
    }

    /**
     * The file's entries as read now ({@code onDisk}), with this server's ({@code ours}) put in, in the order first
     * registered: one it registered since its last save ({@code mine}) whole, keeping the earlier {@code registered}
     * and the later {@code lastSeen}; any other only its {@code lastSeen} moved on, so another server's newer
     * registration of the app stands; and one the file hasn't, added while there is room for it, else kept in memory
     * for a later save.
     */
    private static Map<String, Entry> merge(Map<String, Entry> onDisk, Map<String, Entry> ours, Set<String> mine) {
        Map<String, Entry> merged = new LinkedHashMap<>(onDisk);
        for (Entry e : ours.values()) {
            Entry there = merged.get(e.id());
            if (there == null) {
                if (merged.size() < MAX_CLIENTS) merged.put(e.id(), e);
            } else if (mine.contains(e.id())) {
                merged.put(e.id(), new Entry(e.id(), e.name(), e.versions(), e.appVersion(),
                        there.registered().isBefore(e.registered()) ? there.registered() : e.registered(),
                        later(there.lastSeen(), e.lastSeen())));
            } else {
                merged.put(e.id(), there.seen(later(there.lastSeen(), e.lastSeen())));
            }
        }
        return merged;
    }

    /** The later of two times, either perhaps null for none. */
    private static Instant later(Instant a, Instant b) {
        return a == null ? b : b == null || a.isAfter(b) ? a : b;
    }

    /** Saves what hasn't been saved yet ({@code lastSeen}s), waiting for a save under way. */
    @Override public void close() { save(); }
}
