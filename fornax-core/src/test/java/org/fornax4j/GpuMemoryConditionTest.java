package org.fornax4j;

import org.fornax4j.GpuMemoryCondition.Decision;
import org.fornax4j.GpuMemoryCondition.Settings;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class GpuMemoryConditionTest {
    @TempDir Path dir;

    Settings settings(double gb) { return new Settings(gb, ModelNeedsTest.NEEDS, dir.resolve("test.tsv"), false); }

    /** What a fixture's test declares, decided for a GPU of {@code gb}. */
    Decision decide(double gb, Class<?> c, String method) throws Exception {
        Method m = method == null ? null : c.getDeclaredMethod(method);
        return GpuMemoryCondition.decide(settings(gb), GpuMemoryCondition.name(c, m), GpuMemoryCondition.declared(c, m),
                GpuMemoryCondition.reads(c, m));
    }

    @Models("qwen3-0.6b")
    static class Fixture {
        void small() {}
        @Models("qwen3-coder-30b") void big() {}
        @Models("org/nowhere/x.gguf") void unknownFile() {}
        @Nested class Inner { @Models("org/cached/a.gguf") void cached() {} void plain() {} }
        @Models(reads = "qwen3-coder-30b") void readsBig() {}
    }

    @Models(reads = "org/cached/tokenizer.json")
    static class Reads { void header() {} }

    static class Plain { void none() {} }

    static class Sub extends Fixture { void inherited() {} }

    @Test
    void aMethodDeclaresOnTopOfItsClassesAndAClassForItsNestedClassesAndSubclasses() throws Exception {
        assertEquals(Set.of("qwen3-0.6b"), GpuMemoryCondition.declared(Fixture.class, Fixture.class.getDeclaredMethod("small")));
        assertEquals(Set.of("qwen3-coder-30b", "qwen3-0.6b"), GpuMemoryCondition.declared(Fixture.class, Fixture.class.getDeclaredMethod("big")));
        assertEquals(Set.of("org/cached/a.gguf", "qwen3-0.6b"),
                GpuMemoryCondition.declared(Fixture.Inner.class, Fixture.Inner.class.getDeclaredMethod("cached")));
        assertEquals(Set.of("qwen3-0.6b"), GpuMemoryCondition.declared(Sub.class, Sub.class.getDeclaredMethod("inherited")));
        assertEquals(Set.of(), GpuMemoryCondition.declared(Plain.class, Plain.class.getDeclaredMethod("none")));
        assertEquals(Set.of("qwen3-0.6b"), GpuMemoryCondition.declared(Fixture.class, Fixture.class.getDeclaredMethod("readsBig")));
        assertEquals(Set.of("qwen3-coder-30b"), GpuMemoryCondition.reads(Fixture.class, Fixture.class.getDeclaredMethod("readsBig")));
        assertEquals(Set.of("org/cached/tokenizer.json"), GpuMemoryCondition.reads(Reads.class, Reads.class.getDeclaredMethod("header")));
    }

    /** What a test only reads takes no GPU memory, and is fetched for it: else it would skip itself on a fresh machine. */
    @Test
    void whatATestReadsIsFetchedAndCostsNoMemory() throws Exception {
        var s = settings(16);
        var big = decide(16, Fixture.class, "readsBig");
        assertEquals("run", big.verdict(), "it loads small, and only reads big");
        assertEquals(2 * ModelNeedsTest.GB, big.need().bytes());
        var header = decide(16, Reads.class, "header");
        assertEquals("run", header.verdict());
        GpuMemoryCondition.record(s, big);
        GpuMemoryCondition.record(s, header);
        assertEquals(java.util.List.of(
                "run\tGpuMemoryConditionTest$Fixture#readsBig\t2.0\tqwen3-0.6b (peak measured)",
                "fetch\torg/small\tsmall.gguf\tr1",
                "fetch\torg/big\tbig.gguf\tr2",
                "fetch\torg/shared\tvae.safetensors\tr3",
                "run\tGpuMemoryConditionTest$Reads#header\t0.0\tloads no model",
                "fetch\torg/cached\ttokenizer.json\t-"), Files.readAllLines(s.report()));
    }

    @Test
    void aSixteenGbGpuRunsWhatNeedsUpToFourFifthsOfIt() throws Exception {
        assertEquals(Math.round(12.8 * (1L << 30)), settings(16).budget());
        assertEquals("run", decide(16, Fixture.class, "small").verdict(), "small needs 2 GB");
        assertEquals("skip", decide(16, Fixture.class, "big").verdict(), "big needs 20 GB");
        assertEquals("run", decide(32, Fixture.class, "big").verdict(), "and a 32 GB one runs it too");
        assertEquals("run", decide(16, Fixture.Inner.class, "cached").verdict(), "1.2 × 5 GB of cached files, beside small");
        assertEquals("skip", decide(6, Fixture.Inner.class, "cached").verdict(), "6 GB, over 80% of 6 GB");
        assertEquals("run", decide(16, Fixture.class, "unknownFile").verdict(), "at least small's, which fits");
        assertEquals("run", decide(16, Plain.class, "none").verdict(), "it loads no model");
        assertEquals("run", decide(16, Fixture.class, null).verdict(), "the class itself declares small alone");
        var big = decide(16, Fixture.class, "big");
        assertEquals("GpuMemoryConditionTest$Fixture#big", big.test());
        assertEquals("needs 20.0 GB, over the 12.8 GB (80% of 16 GB): qwen3-coder-30b (peak measured)", GpuMemoryCondition.reason(settings(16), big));
    }

    /**
     * A plan made before the downloads decides as the run after them: a file outside the catalogue, of unknown size on
     * a fresh machine, is listed as unsized, and once the Hub's size for it is given, it is skipped as it would be once
     * downloaded, rather than downloaded for nothing. A copy in the cache wins over the Hub's figure.
     */
    @Test
    void theHubsSizesDecideAPlanMadeBeforeTheDownloads() throws Exception {
        var fresh = settings(16);
        var unknown = decide(16, Fixture.class, "unknownFile");
        assertEquals("run", unknown.verdict(), "at least small's, which fits");
        GpuMemoryCondition.record(fresh, unknown);
        assertEquals(java.util.List.of(
                "fetch\torg/small\tsmall.gguf\tr1",
                "fetch\torg/nowhere\tx.gguf\t-",
                "unsized\torg/nowhere\tx.gguf\t-"),
                Files.readAllLines(fresh.report()).subList(1, 4));

        Path tsv = dir.resolve("sizes.tsv");
        Files.writeString(tsv, "org/nowhere\tx.gguf\t" + 15 * ModelNeedsTest.GB + "\norg/broken\tnot-a-number\n"
                + "org/cached\ta.gguf\t" + 50 * ModelNeedsTest.GB + "\n");
        var hub = GpuMemoryCondition.hubSizes(tsv);
        assertEquals(java.util.Map.of(new ModelNeeds.File("org/nowhere", "x.gguf"), 15 * ModelNeedsTest.GB,
                new ModelNeeds.File("org/cached", "a.gguf"), 50 * ModelNeedsTest.GB), hub);
        var needs = ModelNeeds.parse(ModelNeedsTest.JSON, GpuMemoryCondition.sizes((repo, path) -> repo.equals("org/cached")
                ? java.util.OptionalLong.of(5 * ModelNeedsTest.GB) : java.util.OptionalLong.empty(), hub));
        var sized = new Settings(16, needs, dir.resolve("sized.tsv"), true);
        Method m = Fixture.class.getDeclaredMethod("unknownFile");
        var d = GpuMemoryCondition.decide(sized, "x", GpuMemoryCondition.declared(Fixture.class, m), Set.of());
        assertEquals("skip", d.verdict(), "1.2 × 15 GB, over 12.8 GB");
        assertEquals(java.util.List.of(), d.need().unsized());
        Method cached = Fixture.Inner.class.getDeclaredMethod("cached");
        assertEquals("run", GpuMemoryCondition.decide(sized, "y", GpuMemoryCondition.declared(Fixture.Inner.class, cached), Set.of())
                .verdict(), "the cache's 5 GB, not the Hub's 50");
    }

    @Test
    void eachDecisionIsALineAndARunningTestsFilesAreFetchLines() throws Exception {
        var s = settings(16);
        GpuMemoryCondition.record(s, decide(16, Fixture.class, "small"));
        GpuMemoryCondition.record(s, decide(16, Fixture.class, "big"));
        GpuMemoryCondition.record(s, decide(16, Fixture.class, "small"));   // a parameterized test's next invocation
        var lines = Files.readAllLines(s.report());
        assertEquals(java.util.List.of(
                "run\tGpuMemoryConditionTest$Fixture#small\t2.0\tqwen3-0.6b (peak measured)",
                "fetch\torg/small\tsmall.gguf\tr1",
                "skip\tGpuMemoryConditionTest$Fixture#big\t20.0\tqwen3-coder-30b (peak measured)"), lines);
    }
}
