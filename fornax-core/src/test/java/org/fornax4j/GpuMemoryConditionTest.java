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
        return GpuMemoryCondition.decide(settings(gb), GpuMemoryCondition.name(c, m), GpuMemoryCondition.declared(c, m));
    }

    @Models("qwen3-0.6b")
    static class Fixture {
        void small() {}
        @Models("qwen3-coder-30b") void big() {}
        @Models("org/nowhere/x.gguf") void unknownFile() {}
        @Nested class Inner { @Models("org/cached/a.gguf") void cached() {} void plain() {} }
    }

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
