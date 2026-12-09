package org.liberationdata.fornax.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.liberationdata.fornax.Budget;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The model budget Settings saves for the next start, and which budget a start takes (fornax4j#638). */
class MemorySettingTest {
    @TempDir Path home;

    private final ByteArrayOutputStream warned = new ByteArrayOutputStream();
    private final PrintStream err = new PrintStream(warned, true, StandardCharsets.UTF_8);

    private Path file() { return home.resolve(MemorySetting.FILE); }

    private static final long GB = 1L << 30;

    /** The machine's budget, as Budget.of would work it out: a made-up machine's, so the test is the same on any. */
    private static final Budget MACHINE = new Budget(40 * GB, Budget.Source.MACHINE, "a test machine's");

    @Test void aSavedBudgetIsReadAtTheNextStartAndClearingItLeavesTheDefault() throws Exception {
        assumeTrue(blank(System.getenv("FORNAX_STUDIO_BUDGET_GB")), "the environment sets the budget here");
        var first = StudioServer.memory(file(), err, () -> MACHINE);
        assertEquals(40 * GB, first.budget().bytes());
        assertEquals("machine", first.status(err).get("source"));
        assertNull(first.status(err).get("savedGb"));
        assertEquals(MACHINE.json(), first.status(err).get("automatic"), "the machine's figure, and how it came");

        first.save(48.0);
        assertEquals(48.0, first.status(err).get("savedGb"), "said at once, applied at the next start");
        assertEquals(40 * GB, first.budget().bytes(), "the pool's budget is fixed until then");
        var next = StudioServer.memory(file(), err, () -> MACHINE);
        assertEquals(48 * GB, next.budget().bytes());
        assertEquals("settings", next.status(err).get("source"));

        next.save(null);
        assertEquals(40 * GB, StudioServer.memory(file(), err, () -> MACHINE).budget().bytes());
        assertEquals("", warned.toString(StandardCharsets.UTF_8));
    }

    /** Where the machine's memory can't be read, Fornax's default, said as the default rather than the machine's. */
    @Test void aMachineThatCantBeReadGivesTheDefault() {
        assumeTrue(blank(System.getenv("FORNAX_STUDIO_BUDGET_GB")), "the environment sets the budget here");
        var unread = new Budget(24 * GB, Budget.Source.DEFAULT, "this machine's memory can't be read");
        var m = StudioServer.memory(file(), err, () -> unread);
        assertEquals(24 * GB, m.budget().bytes());
        assertEquals("default", m.status(err).get("source"));
    }

    @Test void thePropertyWinsOverASavedBudget() throws Exception {
        new MemorySetting(file(), MACHINE, MemorySetting.Source.MACHINE, MACHINE).save(48.0);
        System.setProperty("fornax.studio.budget", "12");
        try {
            var m = StudioServer.memory(file(), err, () -> MACHINE);
            assertEquals(12 * GB, m.budget().bytes());
            assertEquals("property", m.status(err).get("source"));
            assertEquals(48.0, m.status(err).get("savedGb"), "kept, for when the property is gone");
            System.setProperty("fornax.studio.budget", "none");
            var e = assertThrows(IllegalArgumentException.class, () -> StudioServer.memory(file(), err, () -> MACHINE));
            assertEquals("fornax.studio.budget is \"none\", not a number of GB above 0", e.getMessage());
        } finally { System.clearProperty("fornax.studio.budget"); }
    }

    @Test void aBudgetThatIsntAboveZeroIsntSaved() {
        var m = new MemorySetting(file(), MACHINE, MemorySetting.Source.MACHINE, MACHINE);
        for (double bad : new double[] {0, -1, Double.NaN, Double.POSITIVE_INFINITY, 1e-12})
            assertThrows(IllegalArgumentException.class, () -> m.save(bad), String.valueOf(bad));
        assertTrue(Files.notExists(file()));
        assertThrows(IllegalStateException.class, () -> new MemorySetting(null, MACHINE, MemorySetting.Source.MACHINE, MACHINE).save(8.0),
                "nowhere to save");
    }

    @Test void savingKeepsWhatElseTheFileHolds() throws Exception {
        Files.writeString(file(), "{\"other\": \"kept\", \"budgetGb\": 8}");
        new MemorySetting(file(), MACHINE, MemorySetting.Source.MACHINE, MACHINE).save(16.5);
        var saved = Json.object(Files.readString(file()));
        assertEquals("kept", saved.get("other"));
        assertEquals(16.5, ((Number) saved.get("budgetGb")).doubleValue());
        assertTrue(Files.notExists(home.resolve(MemorySetting.FILE + ".part")));
    }

    @Test void aSavedFileThatCantBeReadIsPassedOverWithAWarningNeverRefused() throws Exception {
        assumeTrue(blank(System.getenv("FORNAX_STUDIO_BUDGET_GB")), "the environment sets the budget here");
        for (String bad : new String[] {"not json", "{\"budgetGb\": \"lots\"}", "{\"budgetGb\": -2}", "{\"budgetGb\": 0}",
                "{\"budgetGb\": 1e-12}"}) {
            Files.writeString(file(), bad);
            warned.reset();
            var m = StudioServer.memory(file(), err, () -> MACHINE);
            assertEquals(40 * GB, m.budget().bytes(), bad);
            assertEquals("machine", m.status(err).get("source"), bad);
            assertTrue(warned.toString(StandardCharsets.UTF_8).contains("WARN"), bad + ": " + warned);
        }
        new MemorySetting(file(), MACHINE, MemorySetting.Source.MACHINE, MACHINE).save(32.0);
        assertEquals(32 * GB, StudioServer.memory(file(), err, () -> MACHINE).budget().bytes(), "a good one saved over it is read");
    }

    /**
     * A file that is there but can't be read (its permissions, a disk's error) isn't taken for an empty one: saving over
     * it would lose what else it holds (every note on a model), so the save is refused, saying why, and it stays.
     */
    @Test void aFileThatCantBeReadIsntSavedOver() throws Exception {
        Files.writeString(file(), "{\"budgetGb\": 8, \"notes\": {\"qwen3-0.6b\": \"kept\"}}");
        Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("-w-------"));
        try {
            assumeFalse(Files.isReadable(file()), "this user reads a file whatever its permissions (root)");
            var m = new MemorySetting(file(), MACHINE, MemorySetting.Source.MACHINE, MACHINE);
            var e = assertThrows(IOException.class, () -> m.save(16.0));
            assertTrue(e.getMessage().contains("can't be read, so it isn't saved over"), e.getMessage());
            assertThrows(IOException.class, () -> MemorySetting.update(file(), all -> all.put("x", 1)));
        } finally { Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("rw-------")); }
        assertEquals("{\"budgetGb\": 8, \"notes\": {\"qwen3-0.6b\": \"kept\"}}", Files.readString(file()));
    }

    /** Saves at once (two Settings windows, a double click) each land whole, none failing on another's file. */
    @Test void savesAtOnceNeverTripOverEachOther() throws Exception {
        var m = new MemorySetting(file(), MACHINE, MemorySetting.Source.MACHINE, MACHINE);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var saves = new ArrayList<Future<?>>();
            for (int i = 0; i < 400; i++) {
                double gb = 1 + i % 8;
                saves.add(pool.submit(() -> { m.save(gb); return null; }));
            }
            for (var f : saves) f.get();
        }
        double saved = ((Number) Json.object(Files.readString(file())).get(MemorySetting.KEY)).doubleValue();
        assertTrue(saved >= 1 && saved <= 8, String.valueOf(saved));
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
