package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ProgressFileTest {
    @TempDir Path tmp;

    static final Pattern REPORT = Pattern.compile("\\{\"schema\":1,\"done\":([0-9.]+),\"next\":([0-9.]+)}");

    /** The report in {@code file}: done and next, checked well-formed and in order. */
    static double[] read(Path file) throws IOException {
        String s = Files.readString(file);
        Matcher m = REPORT.matcher(s);
        assertTrue(m.matches(), s);
        double done = Double.parseDouble(m.group(1)), next = Double.parseDouble(m.group(2));
        assertTrue(0 <= done && done <= next && next <= 1, s);
        return new double[] {done, next};
    }

    /** Reads the file after each step, and checks that neither value ever goes down. */
    final class Watch {
        final Path file;
        final List<double[]> seen = new ArrayList<>();

        Watch(Path file) { this.file = file; }

        double[] look() throws IOException {
            double[] r = read(file);
            if (!seen.isEmpty()) {
                double[] last = seen.getLast();
                assertTrue(r[0] >= last[0] && r[1] >= last[1], "went down: " + last[0] + "," + last[1] + " -> " + r[0] + "," + r[1]);
            }
            seen.add(r);
            return r;
        }
    }

    static List<ProgressFile.Step> steps(Object... nameSeconds) {
        List<ProgressFile.Step> out = new ArrayList<>();
        for (int i = 0; i < nameSeconds.length; i += 2) out.add(new ProgressFile.Step((String) nameSeconds[i], (Double) nameSeconds[i + 1]));
        return out;
    }

    @Test void eachStepIsWeightedByItsSecondsAndTheLastReportIs1() throws Exception {
        Path f = tmp.resolve("progress.json");
        var p = new ProgressFile(f, 1.0, steps("server", 1.0, "load 0", 2.0), s -> fail(s));
        var w = new Watch(f);
        assertArrayEquals(new double[] {0.25, 0.5}, w.look(), 1e-4);   // the JVM's second of four done; the server's next
        p.within(1);
        assertArrayEquals(new double[] {0.5, 0.5}, w.look(), 1e-4);
        p.begin("load 0");
        assertArrayEquals(new double[] {0.5, 1.0}, w.look(), 1e-4);
        p.within(0.5);
        assertArrayEquals(new double[] {0.75, 1.0}, w.look(), 1e-4);
        p.within(Double.NaN);   // an engine that doesn't say
        p.within(0.2);   // never back
        assertArrayEquals(new double[] {0.75, 1.0}, w.look(), 1e-4);
        p.finish();
        assertArrayEquals(new double[] {1, 1}, w.look(), 0);
        try (var files = Files.list(tmp)) { assertEquals(List.of(f), files.toList(), "no temporary file left"); }
    }

    @Test void aStepWhoseSecondsChangeMovesOnlyWhatIsAhead() throws Exception {
        Path f = tmp.resolve("p.json");
        var p = new ProgressFile(f, 0, steps("server", 1.0, "download a", 1.0, "load 0", 2.0), s -> fail(s));
        var w = new Watch(f);
        p.begin("download a");
        double[] before = w.look();
        p.resize(97);   // its size known: a long download, ahead of a 2-second load
        double[] after = w.look();
        assertEquals(before[0], after[0], 0);
        assertEquals(after[0] + (1 - after[0]) * 97 / 99, after[1], 1e-4);
        p.within(1);
        p.begin("load 0");
        assertEquals(1.0, w.look()[1], 0);   // the last step ends at 1
        p.resize(0.001);   // shorter: next doesn't go back
        assertEquals(1.0, w.look()[1], 0);
    }

    @Test void stepsGoInOrder() {
        var p = new ProgressFile(tmp.resolve("p.json"), 0, steps("server", 1.0, "load 0", 1.0), s -> fail(s));
        assertThrows(IllegalStateException.class, () -> p.begin("load 1"));
        assertThrows(IllegalStateException.class, () -> p.begin("server"));
    }

    /**
     * A download planned that doesn't run (the model came meanwhile, or was named twice with -m) is skipped by the load
     * after it, rather than failing the server's start.
     */
    @Test void aPlannedStepThatDoesntRunIsSkipped() throws Exception {
        Path f = tmp.resolve("p.json");
        var p = new ProgressFile(f, 0, steps("server", 1.0, "download a", 1.0, "download a", 1.0, "load 0", 1.0), s -> fail(s));
        var w = new Watch(f);
        p.within(1);
        p.begin("download a");
        p.within(1);
        p.begin("load 0");   // the second "download a" found it here
        assertArrayEquals(new double[] {0.5, 1.0}, w.look(), 1e-4);
        assertThrows(IllegalStateException.class, () -> p.begin("download a"), "not ahead any more");
    }

    @Test void aFileThatCantBeWrittenFailsTheStart() {
        var e = assertThrows(UncheckedIOException.class,
                () -> new ProgressFile(tmp.resolve("no/such/dir/p.json"), 0, steps("server", 1.0), s -> fail(s)));
        assertTrue(e.getMessage().startsWith("--progress-file "), e.getMessage());
    }

    @Test void aLaterReportThatCantBeWrittenIsSaidOnceAndTheStartGoesOn() throws Exception {
        Path dir = Files.createDirectory(tmp.resolve("d"));
        List<String> warned = new ArrayList<>();
        var p = new ProgressFile(dir.resolve("p.json"), 0, steps("server", 1.0, "load 0", 1.0), warned::add);
        Files.delete(dir.resolve("p.json"));
        Files.delete(dir);   // the app removed it
        p.within(1);
        p.begin("load 0");
        p.finish();
        assertEquals(1, warned.size(), warned::toString);
        assertTrue(warned.getFirst().contains("no more progress reports"), warned::toString);
    }

    @Test void aStepsShareFollowsItsSize() {
        assertTrue(ProgressFile.loadSeconds(8_000_000_000L) > ProgressFile.loadSeconds(600_000_000L));
        assertEquals(ProgressFile.LOAD_SECONDS, ProgressFile.loadSeconds(0), 0);
        assertEquals(20.0, ProgressFile.downloadSeconds(1_000_000_000L), 1e-9);   // 1 GB at 50 MB/s
    }
}
