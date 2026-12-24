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
 * Fornax4j's own folders, where it keeps what is its own rather than a model's files (those are in the Hugging Face
 * cache): the fine-tune sets {@code fornax pull} assembles ({@link FineTunes}), always in the account's own data
 * folder's {@code sets/} ({@link #sets()}), and the versions of {@code fornax} the installer puts in {@link #root()}
 * ({@code website/public/install.sh}), the same folder unless {@value #ENV} moves the versions.
 */
public final class FornaxHome {
    private FornaxHome() {}

    /**
     * The system property, then environment variable, that name the folder, as {@link ModelFolders#PROPERTY} and
     * {@link ModelFolders#ENV} name model folders: the property for an app, or a test, that can't set its environment.
     */
    public static final String PROPERTY = "fornax.home", ENV = "FORNAX_HOME";

    /**
     * {@value #PROPERTY}, else install.sh's install home ({@link InstallRecord#installHome}), where it puts the
     * versions: {@value #ENV}, else {@code ~/.local/share/fornax}, on macOS too ({@code XDG_DATA_HOME} no longer moves
     * it, #1261). Not where the fine-tune sets are, which no value of these moves ({@link #sets()}).
     */
    public static Path root() { return root(System.getProperty(PROPERTY), System::getenv, System.getProperty("user.home")); }

    /**
     * {@link #root()} from these values: the property's (null for none), the environment, and the home directory. One
     * rule with install.sh and the install record (#1204), so that it is the folder install.sh installs in and apps
     * look in: each value is taken only when it is a full path, else as unset, as it is (no {@code ~}, no
     * trimming), as {@link InstallRecord#absolute} has it. The property follows it too, so that it can't name a folder
     * {@value #ENV} couldn't. Public for a test of that rule beside install.sh's (InstallScriptTest).
     */
    public static Path root(String property, Function<String, String> env, String userHome) {
        Path p = InstallRecord.absolute(property);
        return p != null ? p : InstallRecord.installHome(env, userHome);
    }

    /**
     * Where the fine-tune sets are kept, for every app (#1261): {@code sets/} in the account's own data folder,
     * {@code ~/.local/share/fornax} under the account's home from the OS ({@link #accountSets()}), on every OS, as the
     * shared server, {@code fornax}'s commands, {@code Fornax.open} and a server of an app's own all have it. Neither
     * {@value #PROPERTY} nor {@value #ENV} moves them, nor {@code XDG_DATA_HOME}: those place only an install's
     * versions ({@link #root()}); an app that keeps its sets elsewhere says so to its hub
     * ({@link FornaxHub.Builder#sets}, {@link FornaxHub.Builder#home}). When the OS can't give the account's home (a
     * container's uid with no passwd entry, say) it is {@code user.home}'s, with a warning, as it was before, so that
     * no app that can't find the account fails for that alone.
     *
     * <p>But for one case. Up to 0.4.7 a value of {@value #PROPERTY}, {@value #ENV} or {@code XDG_DATA_HOME} such as
     * {@code ~/fx}, {@code fx} or one with a space around it named the folder, where now it is taken as unset: a user
     * who set one would find their sets gone. So while the account's {@code sets/} has none and that old one has
     * some, the old one is used, by reads and pulls alike, and a warning says how to move them ({@link #find}). The
     * same for sets in the {@code sets/} of a full-path {@value #ENV} or {@value #PROPERTY}, where 0.4.8 kept them, so
     * that an app whose user never reruns install.sh (which moves its own) keeps its sets. Those under a
     * {@code user.home} other than the account's home, 0.4.8's default there, aren't looked at. Nothing is moved
     * here: a move that fails half-way, or races a pull, could lose a set, and leaving them where they are loses
     * nothing.
     */
    public static Path sets() {
        String userHome = System.getProperty("user.home");
        return sets(accountHome(org.fornax4j.api.internal.AccountHome::home, userHome), System.getProperty(PROPERTY),
                System::getenv, userHome);
    }

    /**
     * The fine-tune sets' folder of the shared server, and of every app ({@link #sets()}, #1261): {@code sets/} in
     * the account's own data folder, {@code ~/.local/share/fornax} under the account's home from the OS
     * ({@link org.fornax4j.api.internal.AccountHome}), on every OS. Never from {@code user.home}, {@value #PROPERTY},
     * {@value #ENV}, {@code XDG_DATA_HOME} or an install record, so no app that starts the shared server, or runs
     * {@code fornax}'s commands for it, and no install made elsewhere, moves them: {@value #ENV} places only an
     * install's versions. install.sh moves sets kept in an earlier {@value #ENV} or {@code XDG_DATA_HOME} install here.
     *
     * @throws org.fornax4j.api.internal.AccountHome.Unknown when the OS can't give the account's home
     */
    public static Path accountSets() { return accountSets(org.fornax4j.api.internal.AccountHome.home()); }

    /** {@link #accountSets()} for the account's home {@code accountHome}. */
    static Path accountSets(String accountHome) { return org.fornax4j.api.SharedLocations.accountSets(accountHome); }

    /**
     * The account's home from {@code account} (the OS's), else, when it can't be had, {@code userHome} with a warning:
     * the fallback of {@link #sets()}, where {@link #accountSets()} fails.
     */
    static String accountHome(java.util.function.Supplier<String> account, String userHome) {
        try {
            return account.get();
        } catch (org.fornax4j.api.internal.AccountHome.Unknown e) {
            synchronized (FOUND) {
                if (!warnedUnknown) {
                    warnedUnknown = true;
                    System.getLogger(FornaxHome.class.getPackageName()).log(Level.WARNING, "Keeping fine-tune sets"
                            + " under " + userHome + ", the user.home system property, as " + e.getMessage() + " (#1261)");
                }
            }
            return userHome;
        }
    }

    private static boolean warnedUnknown;

    /**
     * {@link #sets()} from these values: the account's home, then the property's (null for none), the environment and
     * {@code user.home}, which only say where an earlier Fornax4j kept the sets ({@link #legacyRoot}).
     */
    static Path sets(String accountHome, String property, Function<String, String> env, String userHome) {
        Path sets = accountSets(accountHome), legacy;
        boolean named;
        try {
            legacy = legacyRoot(property, env, userHome).resolve("sets").toAbsolutePath();
            // 0.4.7's place, which root() now takes as unset, or 0.4.8's, a full-path property or FORNAX_HOME
            named = !legacy.normalize().equals(root(property, env, userHome).resolve("sets").toAbsolutePath().normalize())
                    || InstallRecord.absolute(property) != null || InstallRecord.absolute(env.apply(ENV)) != null;
        } catch (InvalidPathException e) {   // no path at all, which 0.4.7 failed on: it kept no sets there
            return sets;
        }
        if (legacy.normalize().equals(sets.normalize())) return sets;   // the usual case: no file is looked at
        // 0.4.8's default, under user.home, isn't looked at either: only a place the user named is worth a warning
        if (!named) return sets;
        synchronized (FOUND) {
            return FOUND.computeIfAbsent(List.of(legacy, sets), k -> find(legacy, sets));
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
     * expanded, a relative value taken against the working folder, a blank one as unset, and each value trimmed; for
     * a full path, also where 0.4.8 kept the sets. Used only by {@link #sets()}, to find sets kept there. It goes in
     * #1209 ("Remove finding fine-tune sets at their pre-0.4.8 place"), with all the finding: this method,
     * {@link #expandHome(String, String)}, {@link #FOUND}, {@link #find}, {@link #MOVING}, {@link #hasSets} and
     * {@link #sameFolder}, {@link #sets(String, String, Function, String)}'s last three parameters, the imports only
     * they use, and FornaxHomeTest's tests of them; then {@link #sets(String, String, Function, String)} is
     * {@link #accountSets(String)}, {@link FineTunes#LOCK}, used only by {@link #hasSets}, can be the literal in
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
     * Which of {@code legacy}, where an earlier Fornax4j kept the sets ({@link #legacyRoot}), and {@code sets}, where
     * they are kept now, to use, logging a warning where the user has something to do. The old place while only it
     * has sets; else the new, the old named in a warning if it has sets too. Only looks: no
     * file or folder is made, moved or deleted, at either place. An old {@code sets} that is a link is fine, followed
     * only to list it.
     */
    static Path find(Path legacy, Path sets) {
        if (!hasSets(legacy) || sameFolder(legacy, sets)) return sets;
        var log = System.getLogger(FornaxHome.class.getPackageName());
        if (hasSets(sets)) {
            log.log(Level.WARNING, "Fine-tune sets in " + legacy + ", where an earlier Fornax4j kept them, aren't"
                    + " used: Fornax4j uses those in " + sets + " now. To use the old ones, stop Fornax4j and move them"
                    + " into " + sets + ", checking first for sets of the same name: see " + MOVING + " (#1261)");
            return sets;
        }
        log.log(Level.WARNING, "Using Fornax4j's fine-tune sets from " + legacy + ", where an earlier Fornax4j kept"
                + " them. Fornax4j keeps them in " + sets + " now, and a later release stops looking there: to move"
                + " them, stop Fornax4j and move the contents of " + legacy + " into " + sets + ": see " + MOVING
                + " (#1204)");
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
