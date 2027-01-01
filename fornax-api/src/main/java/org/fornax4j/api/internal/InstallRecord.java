package org.fornax4j.api.internal;

import org.fornax4j.api.CompatibilityLine;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * An install record (#1189): {@value #FILE} in the account's {@code ~/.local/share/fornax} ({@link #recordHome}), which
 * the installer that put Fornax4j there writes, wherever {@code FORNAX_HOME} put the versions (#1261), so
 * that an app starting the shared server ({@code SharedServer}) finds the launcher from what the install says rather
 * than from a list of paths it guesses, and a server can tell it runs from that install. install.sh writes it now; the
 * OS packages (#1060) will too. One JSON object:
 *
 * <pre>{@code
 * {"format": 1, "launcher": "/home/jo/.local/share/fornax/fornax-cli-0.4.7/bin/fornax", "version": "0.4.7",
 *  "installedBy": "install.sh", "installedAt": "2026-12-23T01:02:03Z"}
 * }</pre>
 *
 * {@code format} is the only field that says how to read the others: a format this code doesn't know is no record, as
 * its fields may mean something else, and an installer that writes one is newer than this reader. Fields it doesn't
 * know are left alone, so a later format 1 writer may add some. {@code launcher} is the full path of the installed
 * version's own launcher, its folder by its real path, never a link such as {@code current} that the next update
 * swaps: so the record and the launcher it names change together, as one rename. {@code version} and
 * {@code installedBy} say what was installed, and how, for people and for the server's {@code GET /v1/info}
 * ({@code installedBy} kept only when it is an installer's short name, else null); the lookup trusts the server's own
 * word on its version over the record's. The record says no compatibility line: a reader that wants one computes
 * {@code CompatibilityLine.of(version)}, so the rule lives in one place rather than in install.sh as well. A
 * {@code line} an older record has is ignored, as any field this code doesn't know is.
 *
 * <p>{@code app} (#1457), optional, is the full path of the folder the launcher depends on, for an app that can be moved
 * (Fornax4j Studio's {@code .app} on macOS, or its folder elsewhere): Studio writes the record on each launch, naming a
 * launcher of its own under its settings that it renders with the app's current paths. When the app has moved or been
 * removed since, that folder is gone, and the record is passed over rather than followed ({@code SharedServer}'s
 * {@code InstallMoved}). One that names an app by anything but a full path isn't taken.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public record InstallRecord(Path launcher, String version, String installedBy, Path app) {
    public InstallRecord {
        Objects.requireNonNull(launcher, "launcher");
    }

    /** A record with no {@code app}: an installer's whose launcher stays where it put it. */
    public InstallRecord(Path launcher, String version, String installedBy) { this(launcher, version, installedBy, null); }

    /**
     * A record's {@code version} as a reader may show it (#1451): stripped, or null unless {@link CompatibilityLine#of}
     * reads it, as the record may say anything, a path or words, and an app shows what it is given. What
     * {@code SharedServer.installed} and the server's {@code installed_version} both say; the lookup itself compares
     * the version as recorded.
     */
    public static String shownVersion(String version) {
        return CompatibilityLine.of(version).isPresent() ? version.strip() : null;
    }

    /**
     * The machine's record on {@code osName}, which a package installed for all users writes: on Linux
     * {@code /usr/share/fornax4j/install.json}, under {@code root} in place of {@code /} when it isn't null (a test's
     * stand-in, {@link AccountHome#systemRoot}); null elsewhere, where an app can be moved and writes the account's
     * record instead ({@link #app}). Read with {@link #readMachine}; {@code SharedServer} and the server's
     * {@code installed} both look here.
     */
    public static Path machineRecord(String osName, String root) {
        if (osName == null || !osName.startsWith("Linux")) return null;
        Path base = root == null ? Path.of("/") : Path.of(root);
        return base.resolve("usr/share/fornax4j").resolve(FILE);
    }

    /** The record's name in {@link #recordHome}. */
    public static final String FILE = "install.json";

    /** The one format this code reads. */
    public static final int FORMAT = 1;

    /** The most of a record read: a few hundred bytes are written, so anything far past that is no record. */
    static final int MAX_BYTES = 16 << 10;

    /** What a refusal ({@link StrictModes#walk}) calls the record. */
    public static final String RECORD_FILE = "the Fornax4j install record";

    /** How a record is checked before it is read: as a file of this account's ({@link TrustedFile#account}). */
    private static final TrustedFile CHECK = TrustedFile.account(RECORD_FILE, "name a launcher of theirs in it");

    /** How the machine's record ({@link #readMachine}) is checked: as a file of the machine's ({@link TrustedFile#machine}). */
    private static final TrustedFile MACHINE = TrustedFile.machine(RECORD_FILE, "name a launcher of theirs in it");

    /**
     * The install home on {@code osName}, where install.sh puts the versions (the record is in {@link #recordHome}), as
     * it resolves it:
     * {@code FORNAX_HOME}, else {@code ~/.local/share/fornax} under the account's home {@code userHome} (from the user
     * database, never {@code HOME}), on Linux and macOS alike, as install.sh is one script for both. {@code XDG_DATA_HOME}
     * no longer moves it (#1261): see {@link #homes} for an install made where it did. A {@code FORNAX_HOME} that isn't
     * a full path is taken as unset, as install.sh takes it: InstallScriptTest checks the two agree. Empty on Windows,
     * which has no installer yet, so no record.
     *
     * @param env      the environment, by name; null for unset
     * @param userHome the account's home ({@link AccountHome#home}), not {@code user.home}
     */
    public static Optional<Path> home(Function<String, String> env, String osName, String userHome) {
        if (osName != null && osName.toLowerCase(Locale.ROOT).startsWith("windows")) return Optional.empty();
        return Optional.of(installHome(env, userHome));
    }

    /**
     * Where an app looks for an install's versions ({@code current/bin/fornax}), in order: {@link #home}, then,
     * without {@code FORNAX_HOME}, {@code $XDG_DATA_HOME/fornax} as a legacy place, where install.sh up to 0.4.8
     * installed when {@code XDG_DATA_HOME} was set, so an install made then is still found until install.sh is run
     * again (which installs under the account's home and names the old one). {@code FORNAX_HOME} names the one place
     * to look, as the caller's choice. Empty on Windows, as {@link #home} is. The record is looked for in
     * {@link #recordHomes}.
     *
     * @param userHome the account's home ({@link AccountHome#home}), not {@code user.home}
     */
    public static List<Path> homes(Function<String, String> env, String osName, String userHome) {
        Optional<Path> first = home(env, osName, userHome);
        if (first.isEmpty()) return List.of();
        Path legacy = legacyHome(env);
        return legacy == null || legacy.equals(first.get()) ? List.of(first.get()) : List.of(first.get(), legacy);
    }

    /**
     * Where install.sh writes the record: {@code ~/.local/share/fornax} under the account's home {@code userHome},
     * whatever {@code FORNAX_HOME} says, which only says where the versions go (#1261). So every app that starts the
     * shared server finds the one record of the account's install, and the launcher it names. Empty on Windows, as
     * {@link #home} is.
     *
     * @param userHome the account's home ({@link AccountHome#home}), not {@code user.home}
     */
    public static Optional<Path> recordHome(String osName, String userHome) {
        return home(n -> null, osName, userHome);
    }

    /**
     * Where an app looks for the record, in order, the first one there being the one read: {@link #recordHome}, then
     * one legacy place, read only when the account's home has none: {@code $FORNAX_HOME}, where install.sh up to 0.4.8
     * wrote the record of an install made with {@code FORNAX_HOME}, else {@code $XDG_DATA_HOME/fornax}
     * ({@link #legacyHome}). Both legacy places are deprecated, to be removed in 0.5.0 (#1272): running install.sh
     * again writes the record in {@link #recordHome} and removes {@code $FORNAX_HOME}'s. Empty on Windows.
     *
     * @param userHome the account's home ({@link AccountHome#home}), not {@code user.home}
     */
    public static List<Path> recordHomes(Function<String, String> env, String osName, String userHome) {
        Optional<Path> first = recordHome(osName, userHome);
        if (first.isEmpty()) return List.of();
        Path versions = absolute(env.apply("FORNAX_HOME"));
        Path legacy = versions != null ? versions : legacyHome(env);
        return legacy == null || legacy.equals(first.get()) ? List.of(first.get()) : List.of(first.get(), legacy);
    }

    /**
     * {@code $XDG_DATA_HOME/fornax}, where install.sh up to 0.4.8 installed when {@code XDG_DATA_HOME} was a full path
     * and {@code FORNAX_HOME} wasn't set; else null.
     */
    public static Path legacyHome(Function<String, String> env) {
        if (absolute(env.apply("FORNAX_HOME")) != null) return null;
        Path xdg = absolute(env.apply("XDG_DATA_HOME"));
        return xdg == null ? null : xdg.resolve("fornax");
    }

    /** {@link #home} without the OS: install.sh's resolution alone, for its other paths. */
    public static Path installHome(Function<String, String> env, String userHome) {
        Path versions = absolute(env.apply("FORNAX_HOME"));
        return versions != null ? versions : Path.of(userHome).resolve(".local").resolve("share").resolve("fornax");
    }

    /**
     * {@code s} as a path if it is a full one; else null. Not stripped: install.sh takes a variable as it is, so
     * {@code " /opt/fx"} isn't a full path there either, and is taken as unset, never as {@code /opt/fx}.
     */
    public static Path absolute(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            Path p = Path.of(s);
            return p.isAbsolute() ? p : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    /**
     * The record at {@code file}; empty when there is none. On POSIX it is taken only as the installed launcher is
     * ({@code SharedServer.untrusted}): every folder on its path, its own folder included, and every link on the way,
     * root's or this user's and written by no one else, as sshd's StrictModes has it ({@link StrictModes#walk}), and
     * the file itself root's or this user's and written by neither its group nor others. Whoever else could change the
     * record could name a launcher of theirs, which an app would run as this user. Read through its real path, without
     * following a link, at most {@link #MAX_BYTES}, and its attributes looked at again after, so one swapped in
     * meanwhile is refused. Nothing in it is secret, so others may read it. Off POSIX nothing is checked
     * ({@link TrustedFile#account}).
     *
     * @throws IllegalArgumentException for a record there that isn't taken: refused, malformed, or of a format this
     *                                  code doesn't read; why, as a phrase after its name ("as it ...")
     * @throws IOException              when it couldn't be read
     */
    public static Optional<InstallRecord> read(Path file) throws IOException { return read(file, CHECK); }

    /**
     * {@link #read}, for the machine's record that a package writes for all users ({@code SharedServer}'s system
     * record): on POSIX checked as {@link #read} checks the account's, root's or this user's and written by no one else.
     */
    public static Optional<InstallRecord> readMachine(Path file) throws IOException { return read(file, MACHINE); }

    private static Optional<InstallRecord> read(Path file, TrustedFile check) throws IOException {
        Path at = check.check(file);
        if (at == null) return Optional.empty();
        var before = Files.readAttributes(at, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        byte[] content;
        try (InputStream in = Files.newInputStream(at, LinkOption.NOFOLLOW_LINKS)) {
            content = in.readNBytes(MAX_BYTES + 1);
        }
        var after = Files.readAttributes(at, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!after.isRegularFile() || !Objects.equals(before.fileKey(), after.fileKey())
                || !before.lastModifiedTime().equals(after.lastModifiedTime()))
            throw new IllegalArgumentException("changed while it was read");
        if (content.length > MAX_BYTES) throw new IllegalArgumentException("is longer than " + MAX_BYTES + " bytes");
        return Optional.of(parse(new String(content, StandardCharsets.UTF_8)));
    }

    /**
     * A record from its JSON, as {@link #read} takes it.
     *
     * @throws IllegalArgumentException for one that isn't taken, saying why as {@link #read} does
     */
    static InstallRecord parse(String json) {
        Object doc;
        try {
            doc = Json.parse(json);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("isn't JSON (" + e.getMessage() + ")");
        }
        Map<String, Object> m = Json.map(doc);
        if (m == null) throw new IllegalArgumentException("isn't a JSON object");
        Object format = m.get("format");
        if (!(format instanceof Long f))
            throw new IllegalArgumentException("says no format, a whole number, so it may mean anything");
        if (f != FORMAT)
            throw new IllegalArgumentException("is of format " + f + ", which this Fornax4j doesn't read (it reads "
                    + FORMAT + "): a newer installer's?");
        Path launcher = absolute(string(m, "launcher"));
        if (launcher == null) throw new IllegalArgumentException("names no launcher by its full path");
        String by = string(m, "installedBy");
        if (!installer(by)) by = null;
        String appText = string(m, "app");
        Path app = absolute(appText);
        if (appText != null && app == null) throw new IllegalArgumentException("names an app that isn't a full path");
        return new InstallRecord(launcher, string(m, "version"), by, app);
    }

    /**
     * What {@link #installedBy} is kept as: an installer's short name ({@code install.sh}, {@code dnf}), as a server
     * says it on; anything else is read as none rather than repeated.
     */
    private static final Pattern INSTALLER = Pattern.compile("[a-z0-9][a-z0-9.+-]{0,31}");

    /**
     * Whether {@code name} is an installer's short name, as {@link #installedBy} is kept and the server's
     * {@code GET /v1/info} takes one: 1 to 32 lower-case letters, digits, {@code .}, {@code +} or {@code -}.
     */
    public static boolean installer(String name) { return name != null && INSTALLER.matcher(name).matches(); }

    /** {@code m}'s string {@code key}, or null when it is absent or null. */
    private static String string(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v == null || v instanceof String) return (String) v;
        throw new IllegalArgumentException("has a " + key + " that isn't a string");
    }
}
