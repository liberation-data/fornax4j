package org.fornax4j.hub;

import org.fornax4j.HfCache;
import org.fornax4j.api.internal.InstallRecord;

import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Fornax4j's own folder, where it keeps what is its own rather than a model's files (those are in the Hugging Face
 * cache): the fine-tune sets {@code fornax pull} assembles ({@link FineTunes}), under {@code sets/}. The same folder the
 * installer puts the versions of {@code fornax} in ({@code website/public/install.sh}), so that one folder holds
 * everything of Fornax4j's but the weights, and deleting it uninstalls it.
 */
public final class FornaxHome {
    private FornaxHome() {}

    /**
     * The system property, then environment variable, that name the folder, as {@link ModelFolders#PROPERTY} and
     * {@link ModelFolders#ENV} name model folders: the property for an app, or a test, that can't set its environment.
     */
    public static final String PROPERTY = "fornax.home", ENV = "FORNAX_HOME";

    /**
     * {@value #PROPERTY}, else install.sh's install home ({@link InstallRecord#installHome}): {@value #ENV}, else
     * {@code $XDG_DATA_HOME/fornax}, else {@code ~/.local/share/fornax}, on macOS too.
     */
    public static Path root() { return root(System.getProperty(PROPERTY), System::getenv, System.getProperty("user.home")); }

    /**
     * {@link #root()} from these values: the property's (null for none), the environment, and the home directory. One
     * rule with install.sh and the install record (#1204), so that the sets are in the folder install.sh installs in
     * and apps look in: each value is taken only when it is a full path, else as unset, as it is (no {@code ~}, no
     * trimming), as {@link InstallRecord#absolute} has it. The property follows it too, so that it can't name a folder
     * {@value #ENV} couldn't. Public for a test of that rule beside install.sh's (InstallScriptTest).
     */
    public static Path root(String property, Function<String, String> env, String userHome) {
        Path p = InstallRecord.absolute(property);
        return p != null ? p : InstallRecord.installHome(env, userHome);
    }

    /**
     * Where the fine-tune sets are kept: {@code sets/} in {@link #root()}, but for one case. Up to 0.4.7 a value of
     * {@value #PROPERTY}, {@value #ENV} or {@code XDG_DATA_HOME} such as {@code ~/fx}, {@code fx} or one with a space
     * around it named the folder, where now it is taken as unset: a user who set one would find their sets gone. So
     * while the new {@code sets/} has none and the old one has some, the old one is used, by reads and pulls alike, and
     * a warning says how to move them ({@link #find}). Nothing is moved: a move that fails half-way, or races a pull,
     * could lose a set, and leaving them where they are loses nothing.
     */
    public static Path sets() {
        return sets(System.getProperty(PROPERTY), System::getenv, System.getProperty("user.home"));
    }

    /** {@link #sets()} from these values, as {@link #root(String, Function, String)} takes them. */
    static Path sets(String property, Function<String, String> env, String userHome) {
        Path root = root(property, env, userHome), sets = root.resolve("sets"), legacy;
        try {
            legacy = legacyRoot(property, env, userHome).resolve("sets").toAbsolutePath();
        } catch (InvalidPathException e) {   // no path at all, which 0.4.7 failed on: it kept no sets there
            return sets;
        }
        if (legacy.normalize().equals(sets.normalize())) return sets;   // the usual case: no file is looked at
        synchronized (FOUND) {
            return FOUND.computeIfAbsent(List.of(legacy, sets), k -> find(legacy, root, sets));
        }
    }

    /**
     * The folder {@link #sets()} found, by the old place and the new: settled once a process, so that reads and pulls
     * agree all through it, the folders are listed once and the warning is logged once, not at every read. So the
     * sets moved while a Fornax4j runs aren't seen by it until it restarts, and a pull in it remakes the old folder:
     * nothing is lost (the next run uses the new place and names the old), but the warning says to move them with no
     * Fornax4j running.
     */
    private static final Map<List<Path>, Path> FOUND = new HashMap<>();

    /**
     * {@link #root} as Fornax4j up to 0.4.7 resolved it, before it took install.sh's rule (#1204): a leading {@code ~}
     * expanded, a relative value taken against the working folder, a blank one as unset, and each value trimmed. Used
     * only by {@link #sets()}, to find sets kept there. It goes in #1209 ("Remove finding fine-tune sets at their
     * pre-0.4.8 place"), with all the finding: this method, {@link #expandHome(String, String)}, {@link #FOUND},
     * {@link #find}, {@link #MOVING}, {@link #hasSets} and {@link #sameFolder}, the imports only they use, and
     * FornaxHomeTest from {@code manifest} down; then {@link #sets(String, Function, String)} is
     * {@code root(...).resolve("sets")}, {@link FineTunes#LOCK}, used only by {@link #hasSets}, can be the literal in
     * {@code FineTunes.locked} again, and the models guide's "Moving fine-tune sets from an earlier folder" can go,
     * with the links to it: its environment table's sentence on earlier sets, and the changelog's.
     */
    private static Path legacyRoot(String property, Function<String, String> env, String userHome) {
        if (property != null && !property.isBlank()) return expandHome(property, userHome);
        String home = env.apply(ENV);
        if (home != null && !home.isBlank()) return expandHome(home, userHome);
        String data = env.apply("XDG_DATA_HOME");
        return (data != null && !data.isBlank() ? expandHome(data, userHome) : Path.of(userHome, ".local", "share"))
                .resolve("fornax");
    }

    /**
     * {@link HfCache#expandHome} with {@code ~} as {@code userHome}, not {@code user.home}: the same in a run, but a
     * test of {@code ~/fx} then looks in its own folder, never the real home.
     */
    private static Path expandHome(String path, String userHome) {
        String p = path.trim();
        return p.equals("~") || p.startsWith("~/") ? Path.of(userHome + p.substring(1)) : HfCache.expandHome(p);
    }

    /**
     * Which of {@code legacy}, where an earlier Fornax4j kept the sets ({@link #legacyRoot}), and {@code sets}, in
     * {@code root}, where they are kept now, to use, logging a warning where the user has something to do. The old
     * place while only it has sets; else the new, the old named in a warning if it has sets too. Only looks: no file
     * or folder is made, moved or deleted, at either place. An old {@code sets} that is a link is fine, followed only
     * to list it.
     */
    static Path find(Path legacy, Path root, Path sets) {
        if (!hasSets(legacy) || sameFolder(legacy, sets)) return sets;
        var log = System.getLogger(FornaxHome.class.getPackageName());
        if (hasSets(sets)) {
            log.log(Level.WARNING, "Fine-tune sets in " + legacy + ", where Fornax4j kept them up to 0.4.7, aren't"
                    + " used: Fornax4j uses those in " + sets + " now. To use the old ones, stop Fornax4j and move them"
                    + " into " + sets + ", checking first for sets of the same name: see " + MOVING + " (#1204)");
            return sets;
        }
        log.log(Level.WARNING, "Using Fornax4j's fine-tune sets from " + legacy + ", where it kept them up to 0.4.7."
                + " Fornax4j's folder is now " + root + ", and deleting that folder won't remove these sets. A later"
                + " release stops looking there: to move them, stop Fornax4j and move the contents of " + legacy
                + " into " + sets + ": see " + MOVING + " (#1204)");
        return legacy;
    }

    /**
     * The models guide's section on moving the sets, which the warnings link to: the steps differ by platform and
     * shell, and a page can say them for each, where a log line can't.
     */
    static final String MOVING =
            "https://fornax4j.org/docs/guides/models/#moving-fine-tune-sets-from-an-earlier-folder";

    /**
     * Whether {@code dir} is a folder with sets in it: anything but FineTunes' lock file, which a pull leaves behind;
     * false when it can't be listed. Follows a link to list where it leads.
     */
    private static boolean hasSets(Path dir) {
        if (!Files.isDirectory(dir)) return false;
        try (Stream<Path> in = Files.list(dir)) {
            return in.anyMatch(p -> !p.getFileName().toString().equals(FineTunes.LOCK));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Whether the two name one folder (one a link to the other, say), so the old place is the new. */
    private static boolean sameFolder(Path a, Path b) {
        try {
            return Files.exists(b) && Files.isSameFile(a, b);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }
}
