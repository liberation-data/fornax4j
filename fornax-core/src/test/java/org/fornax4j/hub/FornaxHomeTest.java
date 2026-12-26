package org.fornax4j.hub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Where Fornax4j's own folder is (#1204), and how sets an earlier Fornax4j kept elsewhere are found where they are.
 * Not on Windows, where {@code /t} isn't a full path and install.sh doesn't run.
 */
@DisabledOnOs(OS.WINDOWS)
class FornaxHomeTest {
    @TempDir Path tmp;

    static final String HOME = "/t/home", DEFAULT = "/t/home/.local/share/fornax";

    /**
     * install.sh's rule, over InstallScriptTest.theInstallHomeIsTheOneAppsLookIn's table ({@code @} as {@code /t}):
     * FORNAX_HOME, else ~/.local/share/fornax (XDG_DATA_HOME no longer moves it, #1261), FORNAX_HOME only when it is
     * a full path as it is: no {@code ~}, nothing relative, nothing trimmed. That test checks the same against install.sh itself.
     */
    @Test void theFolderIsInstallShs() {
        String[][] table = {
                {null, null, DEFAULT}, {"", "", DEFAULT}, {"", "@/xdg", DEFAULT},
                {null, "@/xdg", DEFAULT}, {"@/fx", null, "/t/fx"}, {"@/fx", "@/xdg", "/t/fx"},
                {"fx", null, DEFAULT}, {"fx", "@/xdg", DEFAULT}, {"./fx", "xdg", DEFAULT},
                {" @/fx", null, DEFAULT}, {" @/fx", "@/xdg", DEFAULT}, {"@/fx ", null, "/t/fx "},
                {" ", "@/xdg", DEFAULT}, {"~", null, DEFAULT}, {"~/fx", "@/xdg", DEFAULT},
                {"@/a/../fx", null, "/t/a/../fx"}, {"@/fx/", null, "/t/fx"}, {"@/fx//", "@/xdg", "/t/fx"},
                {null, "xdg", DEFAULT}, {null, "~/.data", DEFAULT}, {null, " @/xdg", DEFAULT},
                {null, "@/xdg ", DEFAULT}, {null, "@/xdg/", DEFAULT},
                {null, "@/a/../xdg", DEFAULT}, {"@/fx", "xdg", "/t/fx"}, {"fx", "xdg", DEFAULT},
                {"", "xdg", DEFAULT},
        };
        for (String[] row : table) {
            Map<String, String> env = new HashMap<>();
            if (row[0] != null) env.put("FORNAX_HOME", row[0].replace("@", "/t"));
            if (row[1] != null) env.put("XDG_DATA_HOME", row[1].replace("@", "/t"));
            assertEquals(Path.of(row[2]), FornaxHome.root(null, env::get, HOME), env.toString());
        }
    }

    /** The property comes first, by the same rule: one that isn't a full path is taken as unset, not under ~ or ./. */
    @Test void thePropertyIsTakenByTheSameRule() {
        Map<String, String> env = Map.of("FORNAX_HOME", "/opt/fx");
        assertEquals(Path.of("/p"), FornaxHome.root("/p", env::get, HOME));
        for (String unset : new String[] {null, "", " ", "p", "~/p", "~", " /p"})
            assertEquals(Path.of("/opt/fx"), FornaxHome.root(unset, env::get, HOME), "\"" + unset + "\"");
        assertEquals(Path.of(DEFAULT), FornaxHome.root("p", Map.<String, String>of()::get, HOME));
    }

    Path manifest(Path sets, String name) throws IOException {
        Files.createDirectories(sets);
        return Files.writeString(sets.resolve(name), "{\"set\": \"" + name + "\"}");
    }

    /**
     * Each file, folder and link under {@code dir}, not following links, with what it holds and when it last changed:
     * equal before and after only if nothing was made, changed, moved or deleted.
     */
    static Map<Path, String> everything(Path dir) throws IOException {
        Map<Path, String> all = new TreeMap<>();
        try (Stream<Path> in = Files.walk(dir)) {
            for (Path p : in.toList()) {
                String what = Files.isSymbolicLink(p) ? "link to " + Files.readSymbolicLink(p)
                        : Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) ? "folder" : Files.readString(p);
                all.put(dir.relativize(p), what + " @ " + Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS));
            }
        }
        return all;
    }

    /** What FornaxHome logs while {@code work} runs, each line as its level and message. */
    static List<String> logged(Callable<?> work) throws Exception {
        List<String> said = new CopyOnWriteArrayList<>();
        Logger log = Logger.getLogger(FornaxHome.class.getPackageName());
        Handler h = new Handler() {
            @Override public void publish(LogRecord r) { said.add(r.getLevel() + ": " + r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        log.addHandler(h);
        try {
            work.call();
        } finally {
            log.removeHandler(h);
        }
        return said;
    }

    /**
     * A FORNAX_HOME with a space before it, which 0.4.7 trimmed and this takes as unset: the old place is
     * {@code old/sets} and the new {@code home/.local/share/fornax/sets}, both in the test's folder.
     */
    Map<String, String> env() { return Map.of("FORNAX_HOME", " " + tmp.resolve("old")); }

    Path legacy() { return tmp.resolve("old/sets"); }

    Path newSets() { return tmp.resolve("home/.local/share/fornax/sets"); }

    /** The warning that names sets at {@code old}, where an earlier Fornax4j kept them, unused. */
    String unused(Path old) { return unused(old, newSets()); }

    /** {@link #unused(Path)}, the sets used those in {@code now}. */
    static String unused(Path old, Path now) {
        return "WARNING: Fine-tune sets in " + old + ", where an earlier Fornax4j kept them, aren't used: Fornax4j"
                + " uses those in " + now + " now. To use the old ones, stop Fornax4j and move them into "
                + now + ", checking first for sets of the same name: see " + FornaxHome.MOVING + " (#1261)";
    }

    /** {@link FornaxHome#sets(String, String, java.util.function.Function, String)} for {@link #env()}, twice. */
    Path setsTwice() {
        String home = tmp.resolve("home").toString();
        Path first = FornaxHome.sets(home, null, env()::get, home);
        assertEquals(first, FornaxHome.sets(home, null, env()::get, home), "a second look found another folder");
        return first;
    }

    /**
     * Sets only where 0.4.7 kept them are found there, by reads and pulls alike, and nothing is made, changed or moved
     * at either place. One warning over two looks says where they are used from, that a later release stops looking
     * there, and where to move them, linking the guide. FineTunes' lock file alone at the new place is no sets.
     */
    @Test void setsOnlyAtTheOldPlaceAreFoundThere() throws Exception {
        manifest(legacy(), "a.json");
        manifest(legacy().resolve("nested"), "b.json");
        Files.createDirectories(newSets());
        Files.createFile(newSets().resolve(FineTunes.LOCK));
        Map<Path, String> before = everything(tmp);
        Path[] found = new Path[1];
        List<String> said = logged(() -> found[0] = setsTwice());
        assertEquals(legacy(), found[0]);
        assertEquals(before, everything(tmp));
        assertEquals(List.of(using(legacy())), said);
    }

    /** The warning that says sets at {@code old}, where an earlier Fornax4j kept them, are used, and how to move them. */
    String using(Path old) { return using(old, newSets()); }

    /** {@link #using(Path)}, the sets now kept in {@code now}. */
    static String using(Path old, Path now) {
        return "WARNING: Using Fornax4j's fine-tune sets from " + old + ", where an earlier Fornax4j kept them."
                + " Fornax4j keeps them in " + now + " now, and a later release stops looking there:"
                + " to move them, stop Fornax4j and move the contents of " + old + " into " + now + ": see"
                + " https://fornax4j.org/docs/guides/models/#moving-fine-tune-sets-from-an-earlier-folder (#1204)";
    }

    /** Sets only at the new place are used there, nothing logged, the old place not made. */
    @Test void setsOnlyAtTheNewPlaceAreUsed() throws Exception {
        manifest(newSets(), "a.json");
        Map<Path, String> before = everything(tmp);
        Path[] found = new Path[1];
        assertEquals(List.of(), logged(() -> found[0] = setsTwice()));
        assertEquals(newSets(), found[0]);
        assertEquals(before, everything(tmp));
    }

    /** Sets at both: the new place's are used, and one warning names the old folder, unused, its sets to move over. */
    @Test void setsAtBothAreTheNewPlaces() throws Exception {
        manifest(legacy(), "a.json");
        manifest(newSets(), "b.json");
        Map<Path, String> before = everything(tmp);
        Path[] found = new Path[1];
        List<String> said = logged(() -> found[0] = setsTwice());
        assertEquals(newSets(), found[0]);
        assertEquals(before, everything(tmp));
        assertEquals(List.of(unused(legacy())), said);
    }

    /**
     * The section the warnings link to is in the models guide, by the anchor Starlight makes of its heading, so that
     * renaming the heading breaks this rather than the link.
     */
    @Test void theWarningsLinkToTheGuide() throws IOException {
        String guide = Files.readString(Path.of("../website/src/content/docs/docs/guides/models.md"));
        assertTrue(FornaxHome.MOVING.startsWith("https://fornax4j.org/docs/guides/models/#"), FornaxHome.MOVING);
        String anchor = FornaxHome.MOVING.substring(FornaxHome.MOVING.indexOf('#') + 1);
        assertTrue(guide.lines().anyMatch(l -> l.matches("#+ .*") && l.replaceFirst("#+ ", "").toLowerCase()
                .replaceAll("[^a-z0-9 -]", "").replace(' ', '-').equals(anchor)), anchor + " isn't a heading");
    }

    /** Sets at neither: the new place, made by neither the look nor anything else, and nothing logged. */
    @Test void setsAtNeitherAreTheNewPlaces() throws Exception {
        Path[] found = new Path[1];
        assertEquals(List.of(), logged(() -> found[0] = setsTwice()));
        assertEquals(newSets(), found[0]);
        assertEquals(List.of(Path.of("")), List.copyOf(everything(tmp).keySet()), "something made");
    }

    /** An old place that is the new one through a link is the new one: used, the link left, nothing logged. */
    @Test void theSameFolderThroughALinkIsTheNewPlace() throws Exception {
        manifest(newSets(), "a.json");
        Files.createDirectories(legacy().getParent());
        Files.createSymbolicLink(legacy(), newSets());
        Map<Path, String> before = everything(tmp);
        Path[] found = new Path[1];
        assertEquals(List.of(), logged(() -> found[0] = setsTwice()));
        assertEquals(newSets(), found[0]);
        assertEquals(before, everything(tmp));
    }

    /** An old place that is a file, or that can't be listed, is no sets: the new place, nothing thrown or logged. */
    @Test void anOldPlaceThatIsAFileOrUnlistableIsNoSets() throws Exception {
        Files.createDirectories(legacy().getParent());
        Files.writeString(legacy(), "not a folder");
        Path[] found = new Path[1];
        assertEquals(List.of(), logged(() -> found[0] = setsTwice()));
        assertEquals(newSets(), found[0]);
        Path locked = tmp.resolve("locked"), lockedSets = locked.resolve("sets");
        manifest(lockedSets, "a.json");
        Files.setPosixFilePermissions(lockedSets, java.util.Set.of());
        try {
            Map<String, String> env = Map.of("FORNAX_HOME", " " + locked);
            String home = tmp.resolve("home").toString();
            assertEquals(List.of(), logged(() -> found[0] = FornaxHome.sets(home, null, env::get, home)));
            assertEquals(newSets(), found[0]);
        } finally {
            Files.setPosixFilePermissions(lockedSets,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
    }

    /**
     * A {@code ~} that 0.4.7 expanded is the home it is given, as {@link FornaxHome#root} takes it, not the real one:
     * a test's {@code ~/fx} is in its own folder.
     */
    @Test void theOldPlacesTildeIsTheHomeGiven() throws Exception {
        Path home = tmp.resolve("home"), old = home.resolve("fx/sets");
        manifest(old, "a.json");
        String h = home.toString();
        assertEquals(old, FornaxHome.sets(h, null, Map.of("FORNAX_HOME", "~/fx")::get, h));
        assertEquals(old, FornaxHome.sets(h, "~/fx", Map.<String, String>of()::get, h));
        Path xdg = home.resolve(".data/fornax/sets");
        manifest(xdg, "a.json");
        assertEquals(xdg, FornaxHome.sets(h, null, Map.of("XDG_DATA_HOME", "~/.data")::get, h));
    }

    /** A value no path can be, which 0.4.7 failed on and root() takes as unset, doesn't fail sets() either. */
    @Test void aValueThatIsNoPathIsUnsetForSetsToo() {
        String home = tmp.resolve("home").toString();
        assertEquals(newSets(), FornaxHome.sets(home, "/a\0b", Map.<String, String>of()::get, home));
    }
    // ---- the shared server's sets (#1261) ----

    /** The shared server's locations under {@code home}: the defaults, or {@code dataDir} from a config, {@code /c}. */
    org.fornax4j.api.SharedLocations locations(String home, Path dataDir) {
        var l = org.fornax4j.api.SharedLocations.resolve(null, tmp.resolve("no-config"), "Linux", home);
        return dataDir == null ? l : new org.fornax4j.api.SharedLocations(dataDir, "/c", l.modelCache(),
                l.modelCacheFrom(), l.modelDirs(), l.modelDirsFrom());
    }

    /**
     * The shared server's sets (#1275): with no data-dir, the account's, nothing looked at on Linux; with a data-dir
     * from a config, its {@code sets}. Sets the account's folder kept before, the shared server's whatever data-dir
     * said, are used while the data-dir's has none, by reads and pulls alike, with the one warning saying where to move
     * them; with sets in both, the data-dir's are used, the account's named. Nothing is made or moved. Each case its
     * own data-dir, as the folder found is settled once a process for each pair.
     */
    @Test void theSharedServersSetsAreInItsDataDirTheAccountsEarlierOnesFound() throws Exception {
        String home = tmp.resolve("home").toString();
        Map<Path, String> before = everything(tmp);
        assertEquals(List.of(), logged(() -> {
            assertEquals(newSets(), FornaxHome.sharedSets(locations(home, null), "Linux", home), "the default");
            assertEquals(tmp.resolve("none/sets"), FornaxHome.sharedSets(locations(home, tmp.resolve("none")), "Linux",
                    home), "sets at neither: the data-dir's");
            return null;
        }));
        assertEquals(before, everything(tmp), "nothing made");

        manifest(newSets(), "a.json");   // kept by the shared server before #1275, whatever its data-dir
        Path[] found = new Path[1];
        Path only = tmp.resolve("only");
        List<String> said = logged(() -> {
            found[0] = FornaxHome.sharedSets(locations(home, only), "Linux", home);
            return FornaxHome.sharedSets(locations(home, only), "Linux", home);
        });
        assertEquals(newSets(), found[0], "the account's, while the data-dir's has none");
        assertEquals(found[0], locations(home, only).setsInUse("Linux", home), "the launcher's answer too");
        assertEquals(List.of(using(newSets(), only.resolve("sets"))), said);

        Path both = tmp.resolve("both");
        manifest(both.resolve("sets"), "b.json");
        said = logged(() -> found[0] = FornaxHome.sharedSets(locations(home, both), "Linux", home));
        assertEquals(both.resolve("sets"), found[0]);
        assertEquals(found[0], locations(home, both).setsInUse("Linux", home), "the launcher's answer too");
        assertEquals(List.of(unused(newSets(), both.resolve("sets"))), said);
    }

    /**
     * On Windows the account's sets are in its app-data folder, {@code ~\AppData\Local\fornax\sets}, every app's
     * and the shared server's alike (#1275). Sets kept in {@code ~\.local\share\fornax\sets} before are used while
     * the new folder has none, with the one warning; with sets in both, the new folder's, the old named. Each case its
     * own home, as the folder found is settled once a process for each pair. On Linux, which takes the name
     * "Windows 11" as Windows does, as the rest of the code does.
     */
    @Test void onWindowsTheSetsAreInAppDataTheEarlierOnesFound() throws Exception {
        String w = "Windows 11";
        String neither = tmp.resolve("neither").toString();
        Path appData = tmp.resolve("neither/AppData/Local/fornax/sets");
        Path[] found = new Path[1];
        assertEquals(List.of(), logged(() -> found[0] = FornaxHome.sets(w, neither, null, Map.<String, String>of()::get,
                neither)));
        assertEquals(appData, found[0]);
        assertEquals(appData, FornaxHome.accountSets(w, neither));
        assertEquals(appData, FornaxHome.sharedSets(locations(neither, null), w, neither), "the shared server's too");

        String old = tmp.resolve("old").toString();
        Path oldSets = tmp.resolve("old/.local/share/fornax/sets");
        Path newSets = tmp.resolve("old/AppData/Local/fornax/sets");
        manifest(oldSets, "a.json");
        Map<Path, String> before = everything(tmp);
        List<String> said = logged(() -> {
            found[0] = FornaxHome.sets(w, old, null, Map.<String, String>of()::get, old);
            assertEquals(found[0], FornaxHome.sharedSets(locations(old, null), w, old), "the shared server's alike");
            return null;
        });
        assertEquals(oldSets, found[0], "the old folder, while the new has none");
        assertEquals(List.of(using(oldSets, newSets)), said, "once, for every app and the shared server");
        assertEquals(before, everything(tmp), "nothing made or moved");

        String both = tmp.resolve("both").toString();
        manifest(tmp.resolve("both/.local/share/fornax/sets"), "a.json");
        manifest(tmp.resolve("both/AppData/Local/fornax/sets"), "b.json");
        said = logged(() -> found[0] = FornaxHome.sets(w, both, null, Map.<String, String>of()::get, both));
        assertEquals(tmp.resolve("both/AppData/Local/fornax/sets"), found[0]);
        assertEquals(List.of(unused(tmp.resolve("both/.local/share/fornax/sets"),
                tmp.resolve("both/AppData/Local/fornax/sets"))), said);

        // sets only in a full-path FORNAX_HOME 0.4.8 kept them in: one warning, naming the new folder, not the old one
        String fh = tmp.resolve("fh").toString();
        Path fhSets = tmp.resolve("fh/fx/sets");
        manifest(fhSets, "c.json");
        said = logged(() -> found[0] = FornaxHome.sets(w, fh, null, Map.of("FORNAX_HOME", fhSets.getParent()
                .toString())::get, fh));
        assertEquals(fhSets, found[0]);
        assertEquals(List.of(using(fhSets, tmp.resolve("fh/AppData/Local/fornax/sets"))), said);
    }

    /** An install record at {@code home}, naming {@code launcher}, as install.sh writes it: 0644. */
    static void record(Path home, Path launcher) throws IOException {
        Path file = Files.createDirectories(home).resolve("install.json");
        Files.writeString(file, "{\"format\": 1, \"launcher\": \"" + launcher + "\", \"version\": \"0.4.9\"}");
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
    }

    /**
     * Every app's sets, the shared server's and an app's own alike, are in the account's own data folder,
     * {@code ~/.local/share/fornax/sets} under the account's home, on every OS, whatever a full-path FORNAX_HOME or
     * -Dfornax.home says (#1261): those place only an install's versions now. Sets 0.4.8 kept in theirs are used while
     * the account's has none, as 0.4.7's are, for an app whose user never reruns install.sh, with the one warning
     * saying where to move them; with sets in the account's too, they are only named. Nothing is made or moved.
     */
    @Test void everyAppsSetsAreInTheAccountsDataFolder() throws Exception {
        String home = tmp.resolve("home").toString();
        assertEquals(newSets(), FornaxHome.accountSets(home));
        Map<String, String> app = Map.of("FORNAX_HOME", tmp.resolve("app").toString());
        Map<String, String> none = Map.of();
        assertEquals(newSets(), FornaxHome.sets(home, null, app::get, home), "FORNAX_HOME");
        assertEquals(newSets(), FornaxHome.sets(home, tmp.resolve("prop").toString(), none::get, home), "the property");
        assertEquals(newSets(), FornaxHome.sets(home, tmp.resolve("prop").toString(), app::get, home), "both");

        manifest(tmp.resolve("app2/sets"), "a.json");   // where 0.4.8 kept them, as FORNAX_HOME said
        Map<String, String> kept = Map.of("FORNAX_HOME", tmp.resolve("app2").toString());
        Map<Path, String> before = everything(tmp);
        Path[] found = new Path[1];
        List<String> said = logged(() -> {
            found[0] = FornaxHome.sets(home, null, kept::get, home);
            return FornaxHome.sets(home, null, kept::get, home);
        });
        assertEquals(tmp.resolve("app2/sets"), found[0], "0.4.8's sets in FORNAX_HOME, the account's none");
        assertEquals(List.of(using(tmp.resolve("app2/sets"))), said);
        assertEquals(before, everything(tmp));

        manifest(tmp.resolve("prop2/sets"), "a.json");   // where 0.4.8 kept them, as -Dfornax.home said
        String prop = tmp.resolve("prop2").toString();
        said = logged(() -> found[0] = FornaxHome.sets(home, prop, app::get, home));
        assertEquals(tmp.resolve("prop2/sets"), found[0], "0.4.8's sets in -Dfornax.home, the account's none");
        assertEquals(List.of(using(tmp.resolve("prop2/sets"))), said);

        manifest(newSets(), "b.json");   // the account's has some: those are used, 0.4.8's only named
        Path app3 = tmp.resolve("app3");
        manifest(app3.resolve("sets"), "a.json");
        said = logged(() -> found[0] = FornaxHome.sets(home, null, Map.of("FORNAX_HOME", app3.toString())::get, home));
        assertEquals(newSets(), found[0]);
        assertEquals(List.of(unused(app3.resolve("sets"))), said);
    }

    /**
     * With no FORNAX_HOME or -Dfornax.home, sets under a {@code user.home} other than the account's home (a sandbox's,
     * where 0.4.8 kept them by default) aren't looked at: the account's are used, nothing logged.
     */
    @Test void setsUnderAnotherUserHomeAreNotLookedAt() throws Exception {
        String account = tmp.resolve("home").toString(), sandbox = tmp.resolve("sandbox").toString();
        manifest(tmp.resolve("sandbox/.local/share/fornax/sets"), "a.json");
        Path[] found = new Path[1];
        assertEquals(List.of(), logged(() -> found[0] = FornaxHome.sets(account, null, Map.<String, String>of()::get, sandbox)));
        assertEquals(newSets(), found[0]);
    }

    /**
     * An account whose home the OS can't give (a container's uid with no passwd entry) has its sets under
     * {@code user.home}, as before #1261, with a warning, where the shared server's fail ({@link FornaxHome#accountSets()}).
     */
    @Test void anUnknownAccountHomeIsUserHomesWithAWarning() throws Exception {
        String[] got = new String[1];
        List<String> said = logged(() -> got[0] = FornaxHome.accountHome(() -> {
            throw new org.fornax4j.api.internal.AccountHome.Unknown("no passwd entry", null);
        }, "/u"));
        assertEquals("/u", got[0]);
        assertEquals(1, said.size(), said.toString());
        assertTrue(said.get(0).startsWith("WARNING: Keeping fine-tune sets under /u, ") && said.get(0).contains("no passwd entry"),
                said.get(0));
        assertEquals(TestAccountHome.HOME.toString(), FornaxHome.accountHome(TestAccountHome.HOME::toString, "/u"));
    }

    /**
     * Nothing an app or an install sets moves the shared server's sets: not -Dfornax.home, not an install record, in
     * the account's home or in {@code FORNAX_HOME}, naming an install made with {@code FORNAX_HOME=/x}, nor one under
     * {@code XDG_DATA_HOME}; and FORNAX_HOME and XDG_DATA_HOME aren't read at all. The account's home is
     * {@link TestAccountHome}, the tests' stand-in, so neither the real home nor its install record is read.
     */
    @Test void nothingMovesTheSharedServersSets() throws IOException {
        Path account = TestAccountHome.HOME.resolve(".local/share/fornax"), x = TestAccountHome.HOME.resolve("x");
        Path xdg = TestAccountHome.HOME.resolve("data/fornax");
        String before = System.getProperty(FornaxHome.PROPERTY);
        System.setProperty(FornaxHome.PROPERTY, tmp.resolve("app").toString());
        try {
            assertEquals(account.resolve("sets"), FornaxHome.accountSets(), "no install; -Dfornax.home set");
            record(account, x.resolve("fornax-cli-0.4.9/bin/fornax"));
            record(x, x.resolve("fornax-cli-0.4.8/bin/fornax"));
            record(xdg, xdg.resolve("fornax-cli-0.4.8/bin/fornax"));
            assertEquals(account.resolve("sets"), FornaxHome.accountSets(), "records naming /x, and /x's and XDG's own");
        } finally {
            for (Path h : List.of(account, x, xdg)) Files.deleteIfExists(h.resolve("install.json"));
            if (before == null) System.clearProperty(FornaxHome.PROPERTY); else System.setProperty(FornaxHome.PROPERTY, before);
        }
    }

    /**
     * FORNAX_HOME and XDG_DATA_HOME, which the build sets to folders of the tests' own for this test JVM, and
     * -Dfornax.home, don't move any app's sets: {@link FornaxHome#sets()} is the account's, as the shared server's is.
     */
    @Test void theVariablesAndThePropertyDontMoveAnyAppsSets() {
        String fornaxHome = System.getenv(FornaxHome.ENV), xdg = System.getenv("XDG_DATA_HOME");
        org.junit.jupiter.api.Assumptions.assumeTrue(fornaxHome != null && xdg != null, "run by the build, which sets both");
        Path sets = TestAccountHome.HOME.resolve(".local/share/fornax/sets");
        assertEquals(sets, FornaxHome.accountSets());
        assertFalse(sets.startsWith(Path.of(fornaxHome)) || sets.startsWith(Path.of(xdg)));
        assertEquals(sets, FornaxHome.sets(), "an app's own, and Fornax.open's");
        String before = System.getProperty(FornaxHome.PROPERTY);
        System.setProperty(FornaxHome.PROPERTY, tmp.resolve("app").toString());
        try {
            assertEquals(sets, FornaxHome.sets(), "-Dfornax.home set");
        } finally {
            if (before == null) System.clearProperty(FornaxHome.PROPERTY); else System.setProperty(FornaxHome.PROPERTY, before);
        }
    }
}
