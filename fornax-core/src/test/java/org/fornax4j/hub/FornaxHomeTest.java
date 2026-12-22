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
     * FORNAX_HOME, else XDG_DATA_HOME/fornax, else ~/.local/share/fornax, each only when it is a full path as it is:
     * no {@code ~}, nothing relative, nothing trimmed. That test checks the same against install.sh itself.
     */
    @Test void theFolderIsInstallShs() {
        String[][] table = {
                {null, null, DEFAULT}, {"", "", DEFAULT}, {"", "@/xdg", "/t/xdg/fornax"},
                {null, "@/xdg", "/t/xdg/fornax"}, {"@/fx", null, "/t/fx"}, {"@/fx", "@/xdg", "/t/fx"},
                {"fx", null, DEFAULT}, {"fx", "@/xdg", "/t/xdg/fornax"}, {"./fx", "xdg", DEFAULT},
                {" @/fx", null, DEFAULT}, {" @/fx", "@/xdg", "/t/xdg/fornax"}, {"@/fx ", null, "/t/fx "},
                {" ", "@/xdg", "/t/xdg/fornax"}, {"~", null, DEFAULT}, {"~/fx", "@/xdg", "/t/xdg/fornax"},
                {"@/a/../fx", null, "/t/a/../fx"}, {"@/fx/", null, "/t/fx"}, {"@/fx//", "@/xdg", "/t/fx"},
                {null, "xdg", DEFAULT}, {null, "~/.data", DEFAULT}, {null, " @/xdg", DEFAULT},
                {null, "@/xdg ", "/t/xdg /fornax"}, {null, "@/xdg/", "/t/xdg/fornax"},
                {null, "@/a/../xdg", "/t/a/../xdg/fornax"}, {"@/fx", "xdg", "/t/fx"}, {"fx", "xdg", DEFAULT},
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

    /** {@link FornaxHome#sets(String, java.util.function.Function, String)} for {@link #env()}, twice. */
    Path setsTwice() {
        String home = tmp.resolve("home").toString();
        Path first = FornaxHome.sets(null, env()::get, home);
        assertEquals(first, FornaxHome.sets(null, env()::get, home), "a second look found another folder");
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
        assertEquals(List.of("WARNING: Using Fornax4j's fine-tune sets from " + legacy() + ", where it kept them up to"
                + " 0.4.7. Fornax4j's folder is now " + tmp.resolve("home/.local/share/fornax") + ", and deleting that"
                + " folder won't remove these sets. A later release stops looking there: to move them, stop Fornax4j"
                + " and move the contents of " + legacy() + " into " + newSets() + ": see"
                + " https://fornax4j.org/docs/guides/models/#moving-fine-tune-sets-from-an-earlier-folder (#1204)"),
                said);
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
        assertEquals(List.of("WARNING: Fine-tune sets in " + legacy() + ", where Fornax4j kept them up to 0.4.7,"
                + " aren't used: Fornax4j uses those in " + newSets() + " now. To use the old ones, stop Fornax4j and"
                + " move them into " + newSets() + ", checking first for sets of the same name: see "
                + FornaxHome.MOVING + " (#1204)"), said);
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
            assertEquals(List.of(), logged(() -> found[0] = FornaxHome.sets(null, env::get, home)));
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
        assertEquals(old, FornaxHome.sets(null, Map.of("FORNAX_HOME", "~/fx")::get, home.toString()));
        assertEquals(old, FornaxHome.sets("~/fx", Map.<String, String>of()::get, home.toString()));
        Path xdg = home.resolve(".data/fornax/sets");
        manifest(xdg, "a.json");
        assertEquals(xdg, FornaxHome.sets(null, Map.of("XDG_DATA_HOME", "~/.data")::get, home.toString()));
    }

    /** A value no path can be, which 0.4.7 failed on and root() takes as unset, doesn't fail sets() either. */
    @Test void aValueThatIsNoPathIsUnsetForSetsToo() {
        String home = tmp.resolve("home").toString();
        assertEquals(newSets(), FornaxHome.sets("/a\0b", Map.<String, String>of()::get, home));
    }
}
