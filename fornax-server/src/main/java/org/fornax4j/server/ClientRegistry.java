package org.fornax4j.server;

import org.fornax4j.api.internal.Clients;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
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
 * so a crash mid-write leaves the old file. A registration saves at once; {@code lastSeen} is kept in memory, moved on
 * at most once a minute per app ({@link #SEEN_EVERY}), and saved lazily: with the next registration, by the first
 * request a minute or more after the last save (on a thread of its own, never the request's), and on close. A save that
 * fails is logged once until one works again, and what it held stays in memory.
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
    /** The apps, in the order first registered. Under this object's lock. */
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    /** Held by a save from its snapshot to its rename, so a later state is always written after an earlier one. */
    private final Object writing = new Object();
    /** Whether the file may be written: false for one of a format this server doesn't know. Fixed at start. */
    private final boolean writable;
    /** Under this object's lock: whether memory holds what the file doesn't; when the last save began; one running. */
    private boolean dirty;
    private Instant lastSave;
    private boolean flushing;
    /** Whether the last save failed, so that a run of failures is logged once. Under {@link #writing}. */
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
        this.file = file;
        this.clock = clock;
        this.log = log;
        this.flusher = flusher;
        this.mover = mover;
        this.writable = file == null || load();
    }

    /** Now, to the second, as the file keeps times. */
    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.SECONDS); }

    /**
     * Reads the file into {@link #entries}, logging once what it couldn't take.
     *
     * @return whether the file may be written: false for one of another format
     */
    private boolean load() {
        Object json;
        try {
            json = DataFiles.read(file, "a client registry");
        } catch (NoSuchFileException e) {
            return true;   // no app registered yet
        } catch (IOException | RuntimeException e) {
            log.accept("can't read the client registry in " + file + " (" + DataFiles.reason(e) + "): starting with no "
                    + "apps registered; the next registration replaces it");
            return true;
        }
        if (!(json instanceof Map<?, ?> m) || !m.containsKey("format")) {
            log.accept("the client registry in " + file + " isn't one ({\"format\": " + FORMAT
                    + ", \"clients\": [...]}): starting with no apps registered; the next registration replaces it");
            return true;
        }
        Object format = m.get("format");
        if (!(format instanceof Number n) || n.doubleValue() != FORMAT) {
            log.accept("the client registry in " + file + " is format " + Json.write(format) + ", which this "
                    + "server doesn't know (a newer Fornax4j's?): starting with no apps registered, and leaving the "
                    + "file as it is; apps that register now are kept until the server stops");
            return false;
        }
        if (!(m.get("clients") instanceof List<?> list)) {
            log.accept("the client registry in " + file + " has no list of clients: starting with no apps registered; "
                    + "the next registration replaces it");
            return true;
        }
        int dropped = 0;
        for (Object o : list) {
            Entry e = entry(o);
            if (e == null || entries.containsKey(e.id()) || entries.size() >= MAX_CLIENTS) dropped++;
            else entries.put(e.id(), e);
        }
        if (dropped > 0)
            log.accept("dropped " + dropped + " of the " + list.size() + " entries in the client registry " + file
                    + ": each failed the checks a registration is held to, repeated an id, or was past the "
                    + MAX_CLIENTS + " apps kept; the next save leaves them out");
        return true;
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

    /** Saves what memory holds that the file doesn't, if anything, where there is a file that may be written. */
    private void save() {
        if (file == null || !writable) return;
        synchronized (writing) {
            Map<String, Object> doc;
            synchronized (this) {
                if (!dirty) return;
                List<Map<String, Object>> clients = new ArrayList<>(entries.size());
                for (Entry e : entries.values()) clients.add(e.file());
                doc = Json.obj("format", FORMAT, "clients", clients);
                dirty = false;
                lastSave = now();
            }
            try {
                DataFiles.writeOwnerOnlyOwnTemp(file, doc, mover);
                if (saveFailing) log.accept("the client registry in " + file + " is saved again");
                saveFailing = false;
            } catch (IOException | RuntimeException e) {
                synchronized (this) { dirty = true; }
                if (!saveFailing)
                    log.accept("warning: couldn't save the client registry in " + file + " (" + DataFiles.reason(e)
                            + "): the apps registered are kept until the server stops, and the next registration "
                            + "saves them again");
                saveFailing = true;
            }
        }
    }

    /** Saves what hasn't been saved yet ({@code lastSeen}s), waiting for a save under way. */
    @Override public void close() { save(); }
}
