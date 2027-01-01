package org.fornax4j;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
import static org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder.request;

/**
 * {@link GpuMemoryCondition} as JUnit runs it, with autodetection on as {@code -Pfornax.gpuMemory} turns it on: inert
 * without the switch, a run and a skip with it, and nothing run in plan mode.
 */
class GpuMemoryConditionLauncherTest {
    static final String FIXTURE = "fornax.gpuMemory.fixture";

    @TempDir Path dir;

    /** Runs only inside {@link #run}, not as one of this module's tests. */
    @EnabledIfSystemProperty(named = FIXTURE, matches = "true")
    @Models("qwen3-0.6b")
    static class Fixture {
        @Test void small() {}
        @Test @Models("qwen3-coder-30b") void big() {}
        @Test @Models("org/nowhere/x.gguf") void hubSized() {}
    }

    @AfterEach
    void clear() {
        for (String p : List.of(FIXTURE, "fornax.gpuMemory", "fornax.gpuMemory.catalog", "fornax.gpuMemory.report", "fornax.gpuMemory.plan",
                "fornax.gpuMemory.sizes"))
            System.clearProperty(p);
        GpuMemoryCondition.reset();
    }

    /** Runs the fixture with these system properties set; each test method's outcome, or why it was skipped. */
    Map<String, String> run(Map<String, String> properties) throws Exception {
        Path catalog = dir.resolve("catalog.json");
        Files.writeString(catalog, ModelNeedsTest.JSON);
        System.setProperty(FIXTURE, "true");
        System.setProperty("fornax.gpuMemory.catalog", catalog.toString());
        properties.forEach(System::setProperty);
        GpuMemoryCondition.reset();
        Map<String, String> out = new TreeMap<>();
        LauncherFactory.create().execute(request().selectors(selectClass(Fixture.class))
                .configurationParameter("junit.jupiter.extensions.autodetection.enabled", "true").build(), new TestExecutionListener() {
            @Override public void executionSkipped(TestIdentifier t, String reason) { out.put(name(t), "skipped: " + reason); }
            @Override public void executionFinished(TestIdentifier t, TestExecutionResult r) { out.put(name(t), r.getStatus().toString()); }
            String name(TestIdentifier t) {
                var source = t.getSource().orElse(null);
                return source instanceof MethodSource m ? m.getMethodName() : source instanceof ClassSource ? "class" : t.getUniqueId();
            }
        });
        return out;
    }

    @Test
    void withoutTheSwitchItSkipsNothingAndReadsNoCatalogue() throws Exception {
        System.setProperty("fornax.gpuMemory.report", dir.resolve("r.tsv").toString());
        var out = run(Map.of("fornax.gpuMemory.catalog", dir.resolve("absent.json").toString()));
        assertEquals("SUCCESSFUL", out.get("big"), out.toString());
        assertEquals("SUCCESSFUL", out.get("small"), out.toString());
        assertFalse(Files.exists(dir.resolve("r.tsv")));
    }

    @Test
    void sixteenGbRunsWhatFitsAndSkipsTheRestSayingWhy() throws Exception {
        Path report = dir.resolve("r.tsv");
        var out = run(Map.of("fornax.gpuMemory", "16", "fornax.gpuMemory.report", report.toString()));
        assertEquals("SUCCESSFUL", out.get("small"), out.toString());
        assertTrue(out.get("big").startsWith("skipped: needs 20.0 GB, over the 12.8 GB"), out.toString());
        var lines = Files.readAllLines(report);
        assertTrue(lines.contains("skip\tGpuMemoryConditionLauncherTest$Fixture#big\t20.0\tqwen3-coder-30b (peak measured)"), lines.toString());
        assertTrue(lines.contains("fetch\torg/small\tsmall.gguf\tr1"), lines.toString());
        assertEquals("SUCCESSFUL", out.get("hubSized"), "of unknown size: at least small's, which fits; " + out);
        assertTrue(lines.contains("unsized\torg/nowhere\tx.gguf\t-"), lines.toString());
    }

    /** -Dfornax.gpuMemory.sizes, as gpu-tests.sh passes the Hub's sizes: a file not downloaded is sized by them. */
    @Test
    void theHubsSizesFileSizesAFileNotDownloaded() throws Exception {
        Path sizes = dir.resolve("sizes.tsv");
        Files.writeString(sizes, "org/nowhere\tx.gguf\t" + 15 * ModelNeedsTest.GB + "\n");
        var out = run(Map.of("fornax.gpuMemory", "16", "fornax.gpuMemory.report", dir.resolve("r.tsv").toString(),
                "fornax.gpuMemory.sizes", sizes.toString()));
        assertTrue(out.get("hubSized").startsWith("skipped: needs 18.0 GB, over the 12.8 GB"), out.toString());
        assertEquals("SUCCESSFUL", out.get("small"), out.toString());
    }

    @Test
    void thePlanRunsNothingAndDecidesEveryTest() throws Exception {
        Path report = dir.resolve("r.tsv");
        var out = run(Map.of("fornax.gpuMemory", "16", "fornax.gpuMemory.report", report.toString(), "fornax.gpuMemory.plan", "true"));
        assertEquals("skipped: gpu memory plan: nothing runs", out.get("class"), out.toString());
        assertNull(out.get("small"), out.toString());
        assertNull(out.get("big"), out.toString());
        var lines = Files.readAllLines(report);
        assertTrue(lines.contains("run\tGpuMemoryConditionLauncherTest$Fixture#small\t2.0\tqwen3-0.6b (peak measured)"), lines.toString());
        assertTrue(lines.contains("skip\tGpuMemoryConditionLauncherTest$Fixture#big\t20.0\tqwen3-coder-30b (peak measured)"), lines.toString());
    }
}
