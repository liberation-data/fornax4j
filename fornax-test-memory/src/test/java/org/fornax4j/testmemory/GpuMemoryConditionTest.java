package org.fornax4j.testmemory;

import org.fornax4j.testmemory.GpuMemoryCondition.Decision;
import org.fornax4j.testmemory.GpuMemoryCondition.Settings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class GpuMemoryConditionTest {
    @TempDir Path dir;

    Settings settings(double gb) { return new Settings(gb, CatalogueTest.CATALOGUE, dir.resolve("test.tsv"), true); }

    static Map<String, String> verdicts(List<Decision> decisions) {
        return decisions.stream().collect(Collectors.toMap(Decision::test, Decision::verdict));
    }

    @Test
    void aSixteenGbGpuRunsWhatNeedsUpToFourFifthsOfIt() {
        assertEquals(Math.round(12.8 * (1L << 30)), settings(16).budget());
        var plan = GpuMemoryCondition.plan(settings(16), new References(Fixture.class.getClassLoader()), Fixture.class);
        var v = verdicts(plan);
        assertEquals("run", v.get("Fixture#byEnum"), "small needs 2 GB");
        assertEquals("skip", v.get("Fixture#byName"), "big needs 20 GB");
        assertEquals("skip", v.get("Fixture#parameterized"), "its source names BIG");
        assertEquals("unknown", v.get("Fixture#byLiterals"), "a file in neither the catalogue nor the cache");
        assertEquals("run", v.get("Fixture$Small#loads"));
        assertEquals("skip", v.get("Fixture$Big#loads"));
        var big = plan.stream().filter(d -> d.test().equals("Fixture#byName")).findFirst().orElseThrow();
        assertEquals("needs at least 20.0 GB, over the 12.8 GB (80% of 16 GB): big (peak measured); files of unknown size: [org/setup:setup.gguf]",
                GpuMemoryCondition.reason(settings(16), big));
        // a larger GPU runs it
        assertEquals("run", verdicts(GpuMemoryCondition.plan(settings(32), new References(Fixture.class.getClassLoader()),
                Fixture.class)).get("Fixture#byName"));
    }

    @Test
    void eachDecisionIsALineAndARunningTestsFilesAreFetchLines() throws Exception {
        var s = settings(16);
        var plan = GpuMemoryCondition.plan(s, new References(Fixture.class.getClassLoader()), Fixture.class);
        for (Decision d : plan) if (d.test().equals("Fixture#byEnum") || d.test().equals("Fixture#byName")) GpuMemoryCondition.record(s, d);
        var lines = Files.readAllLines(s.report());
        assertTrue(lines.contains("run\tFixture#byEnum\t>=2.0\tsmall (peak measured); files of unknown size: [org/setup:setup.gguf]"),
                lines.toString());
        assertTrue(lines.contains("fetch\torg/small\tsmall.gguf\tr1"), lines.toString());
        assertTrue(lines.contains("fetch\torg/setup\tsetup.gguf\t-"), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("skip\tFixture#byName\t>=20.0\t")), lines.toString());
        assertFalse(lines.contains("fetch\torg/big\tbig.gguf\tr2"), "a skipped test's files aren't fetched: " + lines);
    }

    @Test
    void onlyIntegrationTestsAreDecided() {
        assertFalse(GpuMemoryCondition.isIntegrationTest(Fixture.class));
        assertTrue(GpuMemoryCondition.isIntegrationTest(SomeIT.Inner.class), "by its outermost class's name");
    }
}

/** Named as an integration test, with no tests in it. */
class SomeIT { static class Inner {} }
