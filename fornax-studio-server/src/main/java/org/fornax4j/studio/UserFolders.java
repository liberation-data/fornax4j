package org.fornax4j.studio;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * The person's own folders for pictures, videos, music and documents, as their system names them, and the
 * {@code Fornax4j} folder in each that is the default for Studio's outputs of a kind (fornax-studio#321).
 *
 * <ul>
 *   <li><b>Linux</b> (and any system that isn't macOS or Windows): read from {@code user-dirs.dirs} in
 *       {@code $XDG_CONFIG_HOME} ({@code ~/.config} when it is unset or not a full path), as xdg-user-dirs writes it and
 *       its own lookup reads it ({@link #parse}), so a localised name ({@code ~/Bilder}) is honoured. A missing file or
 *       entry, or an entry that is the home itself (the spec's "disabled"), gives {@code ~/Pictures}, {@code ~/Videos},
 *       {@code ~/Music} and {@code ~/Documents}. No process is run for it: the file is read here.</li>
 *   <li><b>macOS:</b> {@code ~/Pictures}, {@code ~/Movies}, {@code ~/Music}, {@code ~/Documents}.</li>
 *   <li><b>Windows:</b> none yet ({@link #of} gives null for each). TODO(fornax-studio#321): read the Known Folders
 *       (FOLDERID_Pictures and the rest) once Studio's backend runs on Windows; until then no folder is guessed.</li>
 * </ul>
 *
 * The backend works these out, not the desktop app, so the desktop app, a Desk host and a browser get the same answer.
 * The environment and the home are given, not read here, so a test never sees the real folders.
 */
final class UserFolders {
    private UserFolders() {}

    /** The name of Studio's folder inside each of the person's folders. */
    static final String STUDIO = "Fornax4j";

    /** One of the person's folders, by its xdg-user-dirs key and its usual names. */
    enum Folder {
        PICTURES("XDG_PICTURES_DIR", "Pictures", "Pictures"),
        VIDEOS("XDG_VIDEOS_DIR", "Videos", "Movies"),
        MUSIC("XDG_MUSIC_DIR", "Music", "Music"),
        DOCUMENTS("XDG_DOCUMENTS_DIR", "Documents", "Documents");

        /** Its key in {@code user-dirs.dirs}. */
        final String xdgKey;
        /** Its name in the home where {@code user-dirs.dirs} doesn't say (xdg-user-dirs' own default), and on a Mac. */
        final String linuxName, macName;

        Folder(String xdgKey, String linuxName, String macName) {
            this.xdgKey = xdgKey;
            this.linuxName = linuxName;
            this.macName = macName;
        }
    }

    /** The systems whose folders are found differently. */
    enum Os {
        /** Linux and other systems that follow freedesktop.org's user dirs. */
        XDG, MAC, WINDOWS;

        /** The system the {@code os.name} property names. */
        static Os of(String osName) {
            String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
            return os.startsWith("mac") ? MAC : os.startsWith("windows") ? WINDOWS : XDG;
        }
    }

    /**
     * Each of the person's folders on {@code os}, or null for each where none is known yet (Windows).
     *
     * @param env  the environment ({@code System::getenv}); only {@code XDG_CONFIG_HOME} is read
     * @param home the person's home
     */
    static Map<Folder, Path> of(Os os, UnaryOperator<String> env, Path home) {
        Map<Folder, Path> out = new EnumMap<>(Folder.class);
        switch (os) {
            case MAC -> { for (Folder f : Folder.values()) out.put(f, home.resolve(f.macName)); }
            case WINDOWS -> { for (Folder f : Folder.values()) out.put(f, null); }   // TODO(fornax-studio#321): Known Folders
            case XDG -> {
                Map<String, Path> named = parse(read(configHome(env, home).resolve("user-dirs.dirs")), home);
                for (Folder f : Folder.values()) {
                    Path p = named.get(f.xdgKey);
                    out.put(f, p != null ? p : home.resolve(f.linuxName));
                }
            }
        }
        return out;
    }

    /** {@code $XDG_CONFIG_HOME}, or {@code ~/.config} when it is unset, blank or not a full path (the base-dir spec). */
    static Path configHome(UnaryOperator<String> env, Path home) {
        String xdg = env.apply("XDG_CONFIG_HOME");
        if (xdg != null && !xdg.isBlank()) {
            try {
                Path p = Path.of(xdg);
                if (p.isAbsolute()) return p;
            } catch (InvalidPathException ignored) { /* as unset */ }
        }
        return home.resolve(".config");
    }

    /** The file's text, or "" where it is missing or can't be read: then every folder takes its default. */
    private static String read(Path file) {
        try { return Files.isRegularFile(file) ? Files.readString(file) : ""; }
        catch (IOException | RuntimeException e) { return ""; }
    }

    /**
     * The folders a {@code user-dirs.dirs} names, by key, as xdg-user-dirs' lookup reads them: lines of
     * {@code XDG_<NAME>_DIR="$HOME/<path>"} or {@code XDG_<NAME>_DIR="/<path>"}, a backslash quoting the character after
     * it, {@code #} starting a comment, and a later line for a key winning over an earlier one. A value in any other form
     * (unquoted, relative, another variable) is passed over, as the lookup passes it over; so is one that is the home
     * itself, which the spec takes to mean the folder is disabled: the caller's default is used for those.
     */
    static Map<String, Path> parse(String text, Path home) {
        Map<String, Path> out = new java.util.HashMap<>();
        for (String raw : text.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).strip();
            if (!key.startsWith("XDG_") || !key.endsWith("_DIR")) continue;
            String value = line.substring(eq + 1).strip();
            if (value.length() < 2 || value.charAt(0) != '"') continue;
            StringBuilder s = new StringBuilder();
            boolean closed = false;
            for (int i = 1; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '\\' && i + 1 < value.length()) s.append(value.charAt(++i));
                else if (c == '"') { closed = true; break; }
                else s.append(c);
            }
            if (!closed) continue;
            Path p = folder(s.toString(), home);
            if (p == null) continue;   // another form: passed over, an earlier line for the key kept, as the lookup keeps it
            if (p.equals(home.normalize())) out.remove(key);   // disabled, by this later line
            else out.put(key, p);
        }
        return out;
    }

    /** {@code "$HOME/<path>"} or {@code "/<path>"} as a folder (the home itself for {@code "$HOME"}); null for any other form. */
    private static Path folder(String v, Path home) {
        Path p;
        try {
            if (v.equals("$HOME") || v.startsWith("$HOME/")) p = home.resolve(v.substring("$HOME".length()).replaceFirst("^/+", ""));
            else if (v.startsWith("/")) p = Path.of(v);
            else return null;
        } catch (InvalidPathException e) { return null; }
        return p.normalize();
    }
}
