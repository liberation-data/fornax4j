package org.fornax4j.studio;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Where each kind of output is saved (fornax-studio#321): the places the person has added (an id for each folder, so a
 * request names a place by id and never by path), the folder chosen per kind in Settings → Files, and the request's own
 * {@code saveTo}. Kept in the backend's {@code settings.json} under {@value #KEY}, written whole as everything there is
 * ({@link MemorySetting#update}).
 *
 * <p>Which folder an output goes to, the first that applies ({@link #resolve}):
 * <ol>
 *   <li>{@code FORNAX_STUDIO_HOME} set by the person (tests, CI, a portable install): everything in
 *       {@code <home>/outputs}, as before; places can't be added or chosen then.</li>
 *   <li>The request's {@code saveTo}, a place's id.</li>
 *   <li>The place Settings → Files chose for the kind.</li>
 *   <li>The default: {@code <home>/outputs}, for now. The person's own folders ({@link UserFolders}: Pictures/Fornax4j
 *       and the rest) are worked out and said by {@link #status} as each kind's {@code osDefault}, but new outputs go
 *       there only from the migration (the design note's PR 4), which moves the old outputs with them: moving new ones
 *       while the old stay in {@code outputs} would split a person's files between two places.</li>
 * </ol>
 *
 * A place in use that is gone or can't be written refuses the request ({@link Refused}, a 409) before any work starts,
 * saying how to put it right; nothing is written anywhere else instead.
 *
 * <p>Permissions: a folder Studio makes ({@code <home>/outputs}, and later the {@code Fornax4j} folders) is made 0700,
 * and each file it writes there 0600. A folder the person chose is left as it is, and its files take the umask, so the
 * person's other tools can read them there. Where the file system has no POSIX permissions, nothing is set.
 */
final class SaveFolders {

    /** The key in {@code settings.json}: {@code {"places": {id: folder}, "kinds": {kind: id}}}. */
    static final String KEY = "files";

    /** The kinds of output, each with the person's folder it defaults to. */
    enum Kind {
        IMAGE(UserFolders.Folder.PICTURES), VIDEO(UserFolders.Folder.VIDEOS), SONG(UserFolders.Folder.MUSIC),
        MUSIC(UserFolders.Folder.MUSIC), STEM(UserFolders.Folder.MUSIC), SPEECH(UserFolders.Folder.MUSIC),
        TRANSCRIPT(UserFolders.Folder.DOCUMENTS);

        final UserFolders.Folder folder;

        Kind(UserFolders.Folder folder) { this.folder = folder; }

        /** Its name in requests and replies: {@code image}, {@code video}, ... */
        String key() { return name().toLowerCase(Locale.ROOT); }

        static Kind of(String key) {
            for (Kind k : values()) if (k.key().equals(key)) return k;
            throw new IllegalArgumentException("kind is one of image, video, song, music, stem, speech or transcript");
        }
    }

    /**
     * Where an output goes: the folder, whether Studio made it (its files then 0600), and the place's id (null for the
     * default folder).
     */
    record Folder(Path path, boolean studioMade, String place) {
        /**
         * Writes the file {@code name} here with {@code writer}, which must write into the file it is given, not make it
         * again: created first, new ({@code CREATE_NEW}: a file already there, the person's own included, is never
         * written over, {@link java.nio.file.FileAlreadyExistsException}), and in a folder Studio made as one only its
         * owner can read and write, so it is never readable by others while it is written. Should the writer fail, the
         * file it made is removed, and the failure thrown.
         */
        Path write(String name, Writer writer) throws IOException {
            Path file = path.resolve(name);
            if (studioMade && posix(path)) Files.createFile(file, PRIVATE_FILE);
            else Files.createFile(file);
            try {
                writer.write(file);
            } catch (IOException | RuntimeException | Error e) {
                try { Files.deleteIfExists(file); }   // the one made above: nothing else is at this name
                catch (IOException ignored) { /* the failure is what is said */ }
                throw e;
            }
            return file;
        }
    }

    /** What writes one file. */
    interface Writer { void write(Path file) throws IOException; }

    /** A request refused for where it would save (a 409), with a code the page can act on and words saying the fix. */
    static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;
        /** A place that is unknown, gone or can't be written. */
        static final String UNUSABLE = "save_folder_unusable";
        /** FORNAX_STUDIO_HOME is set: every output goes to its outputs, and no place can be chosen. */
        static final String HOME_SET = "home_set";
        /** A video for a place with no ffmpeg: its frames can't be kept there, so it isn't made. */
        static final String NEEDS_FFMPEG = "needs_ffmpeg";

        final String code;
        final String place;

        Refused(String code, String place, String message) {
            super(message);
            this.code = code;
            this.place = place;
        }
    }

    static final FileAttribute<?> PRIVATE_FOLDER = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
    static final FileAttribute<?> PRIVATE_FILE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));

    private final Path settings;
    private final Path outputs;
    private final boolean homeSet;
    private final Map<UserFolders.Folder, Path> userFolders;

    /**
     * @param settings    the backend's {@code settings.json}, or null where there is nowhere to save (a test's server):
     *                    adding a place is then refused, and the default folder used
     * @param outputs     {@code <home>/outputs}: the default folder, and the only one when {@code homeSet}
     * @param homeSet     whether the person set {@code FORNAX_STUDIO_HOME}
     * @param userFolders the person's folders ({@link UserFolders#of}), said as each kind's default to come
     */
    SaveFolders(Path settings, Path outputs, boolean homeSet, Map<UserFolders.Folder, Path> userFolders) {
        this.settings = settings;
        this.outputs = outputs;
        this.homeSet = homeSet;
        this.userFolders = Map.copyOf(withoutNulls(userFolders));
    }

    private static Map<UserFolders.Folder, Path> withoutNulls(Map<UserFolders.Folder, Path> m) {
        Map<UserFolders.Folder, Path> out = new LinkedHashMap<>();
        m.forEach((k, v) -> { if (v != null) out.put(k, v); });
        return out;
    }

    /** Where the person's {@code kind}s will go by default, once the migration makes it so; null where none is known. */
    Path osDefault(Kind kind) {
        Path p = userFolders.get(kind.folder);
        return p == null ? null : p.resolve(UserFolders.STUDIO);
    }

    /**
     * The folder an output of {@code kind} goes to, by the order the class names; {@code saveTo} the request's place id,
     * or null. Checked now, before any work: a place that is unknown, gone or can't be written is refused.
     *
     * @throws Refused for a place that can't be used, in words that say what to do
     */
    Folder resolve(Kind kind, String saveTo) throws IOException {
        if (homeSet) return defaultFolder();
        Map<String, Object> files = files(MemorySetting.read(settings));
        Map<String, Object> places = map(files.get("places"));
        if (saveTo != null) return usable(saveTo, places.get(saveTo), kind, "Save to");
        Object chosen = map(files.get("kinds")).get(kind.key());
        if (chosen instanceof String id) return usable(id, places.get(id), kind, "Settings → Files");
        // The OS default (osDefault) takes over here in the migration PR, made 0700 as outputs is; until then outputs.
        return defaultFolder();
    }

    /** {@code <home>/outputs}, made 0700 if it isn't there. */
    private Folder defaultFolder() throws IOException {
        return new Folder(privateFolder(outputs), true, null);
    }

    /** The place {@code id}, its folder {@code folder}, checked as it is now ({@code toRealPath}): there, a folder, writable. */
    private Folder usable(String id, Object folder, Kind kind, String where) {
        if (!(folder instanceof String path))
            throw new Refused(Refused.UNUSABLE, id, "The folder chosen in " + where + " for " + plural(kind)
                    + " is no longer one of Studio's places. Choose a folder again in " + where + ".");
        Path p;
        try { p = Path.of(path).toRealPath(); }
        catch (IOException | InvalidPathException e) { p = null; }
        if (p == null || !Files.isDirectory(p))
            throw new Refused(Refused.UNUSABLE, id, "The folder " + path + ", chosen in " + where + " for " + plural(kind)
                    + ", is gone. Put it back, or choose another folder in " + where + ".");
        if (!Files.isWritable(p))
            throw new Refused(Refused.UNUSABLE, id, "Studio can't write in " + path + ", chosen in " + where + " for "
                    + plural(kind) + ". Let your account write there, or choose another folder in " + where + ".");
        return new Folder(p, false, id);
    }

    private static String plural(Kind kind) {
        return switch (kind) {
            case IMAGE -> "images";
            case VIDEO -> "videos";
            case SONG -> "songs";
            case MUSIC -> "music";
            case STEM -> "stems";
            case SPEECH -> "speech";
            case TRANSCRIPT -> "transcripts";
        };
    }

    /**
     * What Settings → Files shows: {@code homeSet} (FORNAX_STUDIO_HOME is set, so everything goes to {@code outputs}),
     * {@code outputs}, {@code places} ({@code [{id, folder, usable}]}), and per kind {@code {place (the one chosen, or
     * null), folder (where its outputs go now, or null where its place can't be used), osDefault (the person's own
     * folder for it, which the migration makes the default; null where none is known)}}.
     */
    Map<String, Object> status() {
        Map<String, Object> files = files(MemorySetting.read(settings));
        Map<String, Object> places = map(files.get("places")), kinds = map(files.get("kinds"));
        List<Object> listed = new ArrayList<>();
        places.forEach((id, folder) -> listed.add(Json.obj("id", id, "folder", folder,
                "usable", folder instanceof String s && Files.isDirectory(Path.of(s)) && Files.isWritable(Path.of(s)))));
        Map<String, Object> perKind = new LinkedHashMap<>();
        for (Kind k : Kind.values()) {
            Object place = homeSet ? null : kinds.get(k.key());
            String now;
            try { now = resolve(k, null).path().toString(); }
            catch (Refused | IOException e) { now = null; }
            Path os = osDefault(k);
            perKind.put(k.key(), Json.obj("place", place, "folder", now, "osDefault", os == null ? null : os.toString()));
        }
        return Json.obj("homeSet", homeSet, "outputs", outputs.toString(), "places", homeSet ? List.of() : listed,
                "kinds", perKind);
    }

    /**
     * A change from Settings → Files, one of: {@code {"add": "<full path>"}} adds a place (or finds the one that is
     * already that folder), its id as the reply's {@code added}; {@code {"kind": "image", "place": "<id>"}} chooses a
     * place for a kind, {@code "place": null} resetting it to the default; {@code {"remove": "<id>"}} removes a place,
     * and any kind's choice of it. The reply is {@link #status}.
     *
     * @throws Refused                  with FORNAX_STUDIO_HOME set
     * @throws IllegalArgumentException for a change that isn't one of these, or a folder that can't be a place ({@link #checked})
     * @throws IllegalStateException    where there is nowhere to save
     */
    Map<String, Object> change(Map<String, Object> body) throws IOException {
        if (homeSet)
            throw new Refused(Refused.HOME_SET, null, "FORNAX_STUDIO_HOME is set, so everything Studio makes goes to "
                    + outputs + ". Unset it to choose folders.");
        String added = null;
        int ops = (body.containsKey("add") ? 1 : 0) + (body.containsKey("kind") ? 1 : 0) + (body.containsKey("remove") ? 1 : 0);
        if (ops != 1) throw new IllegalArgumentException("one of add (a folder's full path), kind (with place) or remove (a place's id)");
        if (body.containsKey("add")) {
            if (!(body.get("add") instanceof String given)) throw new IllegalArgumentException("add is a folder's full path");
            Path folder = checked(given);
            String[] id = {null};
            MemorySetting.update(settings, all -> {
                Map<String, Object> files = files(all), places = map(files.get("places"));
                for (var e : places.entrySet()) if (folder.toString().equals(e.getValue())) id[0] = e.getKey();
                if (id[0] == null) {
                    id[0] = UUID.randomUUID().toString();
                    places.put(id[0], folder.toString());
                }
                files.put("places", places);
                all.put(KEY, files);
            });
            added = id[0];
        } else if (body.containsKey("kind")) {
            Kind kind = Kind.of(Json.str(body, "kind", ""));
            Object place = body.get("place");
            if (place != null && !(place instanceof String)) throw new IllegalArgumentException("place is a place's id, or null to reset");
            MemorySetting.update(settings, all -> {
                Map<String, Object> files = files(all), kinds = map(files.get("kinds"));
                // thrown before anything is written: update saves only a change that returns
                if (place != null && !map(files.get("places")).containsKey(place))
                    throw new IllegalArgumentException("no place " + place + ": add its folder first");
                if (place == null) kinds.remove(kind.key());
                else kinds.put(kind.key(), place);
                files.put("kinds", kinds);
                all.put(KEY, files);
            });
        } else {
            if (!(body.get("remove") instanceof String id)) throw new IllegalArgumentException("remove is a place's id");
            MemorySetting.update(settings, all -> {
                Map<String, Object> files = files(all), places = map(files.get("places")), kinds = map(files.get("kinds"));
                places.remove(id);
                kinds.values().removeIf(id::equals);
                files.put("places", places);
                files.put("kinds", kinds);
                all.put(KEY, files);
            });
        }
        Map<String, Object> out = status();
        if (added != null) out.put("added", added);
        return out;
    }

    /**
     * {@code given} as a place's folder: a full path, made if it isn't there (with the usual permissions, as the person
     * chose it), a folder and not a file, which this account can write in; as its real path ({@code toRealPath}), so one
     * folder reached two ways is one place.
     *
     * @throws IllegalArgumentException for anything else, saying what is wrong
     */
    static Path checked(String given) {
        Path p;
        try { p = Path.of(given); }
        catch (InvalidPathException e) { throw new IllegalArgumentException(given + " isn't a folder's path"); }
        if (given.isBlank() || !p.isAbsolute()) throw new IllegalArgumentException("a folder is given by its full path, not " + given);
        if (!Files.exists(p)) {
            try { Files.createDirectories(p); }
            catch (IOException e) { throw new IllegalArgumentException(given + " isn't there, and can't be made: " + e.getMessage()); }
        }
        Path real;
        try { real = p.toRealPath(); }
        catch (IOException e) { throw new IllegalArgumentException(given + " can't be read: " + e.getMessage()); }
        if (!Files.isDirectory(real)) throw new IllegalArgumentException(given + " is a file, not a folder");
        if (!Files.isWritable(real)) throw new IllegalArgumentException("Studio can't write in " + given);
        return real;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> files(Map<String, Object> all) {
        return all.get(KEY) instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return o instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
    }

    /** Whether {@code dir}'s file system has POSIX permissions (none on Windows): else nothing is set. */
    static boolean posix(Path dir) { return dir.getFileSystem().supportedFileAttributeViews().contains("posix"); }

    /**
     * {@code dir}, a folder Studio makes: made 0700 where it isn't there (its parents as usual), and left as it is where
     * it is.
     */
    static Path privateFolder(Path dir) throws IOException {
        if (Files.isDirectory(dir)) return dir;
        if (dir.getParent() != null) Files.createDirectories(dir.getParent());
        try {
            if (posix(dir)) Files.createDirectory(dir, PRIVATE_FOLDER);
            else Files.createDirectory(dir);
        } catch (FileAlreadyExistsException e) {
            if (!Files.isDirectory(dir)) throw e;   // a folder made meanwhile is fine; a file there isn't
        }
        return dir;
    }
}
