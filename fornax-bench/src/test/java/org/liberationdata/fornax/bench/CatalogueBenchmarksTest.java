package org.liberationdata.fornax.bench;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.liberationdata.fornax.bench.Benchmarks.JSON;

/** The catalogue's measured figures, the site's data: every model in them is in the catalogue, and the file holds. */
class CatalogueBenchmarksTest {
    /** Tests run in the module's folder. The build names this file as the test task's input, so an edit reruns them. */
    static final Path DATA = Path.of("../website/src/data/catalogue-benchmarks.json");

    @TempDir Path dir;

    @Test
    void everyModelInTheFiguresIsInTheCatalogueAsTheSameKind() throws IOException {
        CatalogueBenchmarks data = CatalogueBenchmarks.read(DATA);
        assertFalse(data.models().isEmpty());
        List<String> wrong = new ArrayList<>();
        data.models().forEach((id, model) -> {
            Optional<ModelSet> m = ModelCatalog.all().stream().filter(s -> s.id().equals(id)).findFirst();
            if (m.isEmpty()) wrong.add(id + ": not a catalogue id");
            else if (m.get().kind() != model.kind()) {
                wrong.add(id + ": " + model.kind() + " here, " + m.get().kind() + " in the catalogue");
            }
        });
        data.notMeasured().keySet().stream().filter(id -> ModelCatalog.all().stream().noneMatch(s -> s.id().equals(id)))
                .forEach(id -> wrong.add(id + " (not measured): not a catalogue id"));
        assertEquals(List.of(), wrong, "rename these in " + DATA + " with the catalogue");
    }

    @Test
    void aModelIsNotBothMeasuredAndNotMeasured() throws IOException {
        // A model added to the catalogue after the last run is in neither, and that's fine: it has no figures yet.
        CatalogueBenchmarks data = CatalogueBenchmarks.read(DATA);
        assertEquals(List.of(), data.notMeasured().keySet().stream().filter(data.models()::containsKey).toList());
        data.models().forEach((id, m) -> assertFalse(m.results().isEmpty(), id + " has no results"));
    }

    @Test
    void readsTheFiguresInTheirKindsUnits() throws IOException {
        CatalogueBenchmarks data = CatalogueBenchmarks.read(write(sample()));
        CatalogueBenchmarks.Result r = data.models().get("qwen3-4b").results().get("strix-halo-128gb").get("vulkan");
        assertEquals(73.8, r.chat().shortTokPerSec());
        assertEquals(1509, r.chat().prefill8kTokPerSec());
        assertEquals(4.42, r.peakGpuGiB());
        assertNull(r.image());
        assertEquals(List.of("high-cpu-load"), r.caveats());
    }

    @Test
    void aResultWithNoCaveatsOrCpuLoadHasNone() throws IOException {
        ObjectNode d = sample();
        ObjectNode r = (ObjectNode) d.at("/models/qwen3-4b/results/strix-halo-128gb/vulkan");
        r.remove("caveats");
        r.remove("cpuLoad");
        CatalogueBenchmarks.Result read = CatalogueBenchmarks.read(write(d)).models().get("qwen3-4b").results()
                .get("strix-halo-128gb").get("vulkan");
        assertEquals(List.of(), read.caveats());
        assertEquals(Map.of(), read.cpuLoad());
    }

    @Test
    void refusesAResultOnAnUndeclaredProfileOrBackend() throws IOException {
        ObjectNode d = sample();
        ObjectNode results = (ObjectNode) d.at("/models/qwen3-4b/results");
        results.set("some-laptop", results.get("strix-halo-128gb").deepCopy());
        ObjectNode byBackend = (ObjectNode) results.get("strix-halo-128gb");
        byBackend.set("cuda", byBackend.get("vulkan").deepCopy());
        String e = assertThrows(IOException.class, () -> CatalogueBenchmarks.read(write(d))).getMessage();
        assertTrue(e.contains("qwen3-4b on some-laptop/vulkan: no profile some-laptop"), e);
        assertTrue(e.contains("qwen3-4b on strix-halo-128gb/cuda: strix-halo-128gb has no backend cuda"), e);
    }

    @Test
    void refusesFiguresInAnotherKindsUnits() throws IOException {
        ObjectNode d = sample();
        ObjectNode r = (ObjectNode) d.at("/models/qwen3-4b/results/strix-halo-128gb/vulkan");
        r.set("audio", JSON.createObjectNode().put("rtf", 0.1).put("audioSeconds", 30).put("processingSeconds", 3));
        String e = assertThrows(IOException.class, () -> CatalogueBenchmarks.read(write(d))).getMessage();
        assertTrue(e.contains("a CHAT model's figures go in chat, not [chat, audio]"), e);
    }

    @Test
    void refusesAnUndeclaredCaveatABadDateAndAnotherSchemaVersion() throws IOException {
        ObjectNode d = sample();
        ObjectNode r = (ObjectNode) d.at("/models/qwen3-4b/results/strix-halo-128gb/vulkan");
        ((ArrayNode) r.get("caveats")).add("cosmic-rays");
        r.put("date", "7 December");
        d.put("schemaVersion", 2);
        String e = assertThrows(IOException.class, () -> CatalogueBenchmarks.read(write(d))).getMessage();
        assertTrue(e.contains("undeclared caveat cosmic-rays"), e);
        assertTrue(e.contains("date 7 December isn't ISO-8601"), e);
        assertTrue(e.contains("schemaVersion 2, not 1"), e);
    }

    @Test
    void refusesAMissingFigureNoDateAndFiguresForAKindNotMeasured() throws IOException {
        ObjectNode d = sample();
        ObjectNode r = (ObjectNode) d.at("/models/qwen3-4b/results/strix-halo-128gb/vulkan");
        r.remove("peakRssGiB");
        assertThrows(IOException.class, () -> CatalogueBenchmarks.read(write(d)));
        r.put("peakRssGiB", 0.25);
        r.remove("date");
        ((ObjectNode) d.at("/models/qwen3-4b")).put("kind", "VIDEO");
        String e = assertThrows(IOException.class, () -> CatalogueBenchmarks.read(write(d))).getMessage();
        assertTrue(e.contains("qwen3-4b on strix-halo-128gb/vulkan: no date"), e);
        assertTrue(e.contains("a VIDEO model's figures go in none (not measured), not [chat]"), e);
    }

    @Test
    void everyKindNamesItsUnits() {
        assertEquals(List.of("chat"),
                Stream.of(ModelSet.Kind.CHAT, ModelSet.Kind.VISION).map(CatalogueBenchmarks::units).distinct().toList());
        assertEquals("image", CatalogueBenchmarks.units(ModelSet.Kind.IMAGE));
        assertEquals("audio", CatalogueBenchmarks.units(ModelSet.Kind.VAD));
    }

    @Test
    void refusesAModelWithNoKindOrNoResults() throws IOException {
        ObjectNode d = sample();
        ((ObjectNode) d.at("/models/qwen3-4b")).remove("kind");
        ((ObjectNode) d.get("models")).set("qwen3-0.6b", JSON.createObjectNode().put("kind", "CHAT"));
        String e = assertThrows(IOException.class, () -> CatalogueBenchmarks.read(write(d))).getMessage();
        assertTrue(e.contains("qwen3-4b: no kind"), e);
        assertTrue(e.contains("qwen3-0.6b: no results"), e);
    }

    @Test
    void refusesAFileMissingASectionRatherThanFailingOnIt() throws IOException {
        ObjectNode d = sample();
        d.remove("profiles");
        d.remove("caveats");
        d.remove("notMeasured");
        String e = assertThrows(IOException.class, () -> CatalogueBenchmarks.read(write(d))).getMessage();
        assertTrue(e.contains("qwen3-4b on strix-halo-128gb/vulkan: no profile strix-halo-128gb"), e);
        assertTrue(e.contains("undeclared caveat high-cpu-load"), e);
        d.remove("models");
        assertEquals(Map.of(), CatalogueBenchmarks.read(write(d)).models());
    }

    /** A one-model file in the real one's layout, from its qwen3-4b Vulkan figures. */
    private static ObjectNode sample() throws IOException {
        ObjectNode d = (ObjectNode) JSON.readTree("""
                {"schemaVersion": 1, "about": "test", "units": {},
                 "profiles": {"strix-halo-128gb": {"name": "n", "cpu": "c", "gpu": "g", "memoryGb": 128, "unifiedMemory": true,
                                                   "os": "o", "backends": ["vulkan", "hip"]}},
                 "caveats": {"high-cpu-load": "busy"},
                 "notMeasured": {},
                 "models": {"qwen3-4b": {"kind": "CHAT", "results": {"strix-halo-128gb": {"vulkan": {
                     "date": "2026-12-07", "fornaxCommit": "c9899a15", "peakRssGiB": 0.25, "peakGpuGiB": 4.42,
                     "loadSeconds": 0.6,
                     "chat": {"shortTokPerSec": 73.8, "shortGenTokens": 256, "longTokPerSec": 50.5, "longGenTokens": 256,
                              "longPromptTokens": 8000, "longFirstTokenSeconds": 5.3, "prefill8kTokPerSec": 1509},
                     "cpuLoad": {"short": 12.32, "long": 11.5}, "caveats": ["high-cpu-load"]}}}}}}
                """);
        return d;
    }

    private Path write(ObjectNode d) throws IOException {
        Path f = dir.resolve("data.json");
        JSON.writeValue(f.toFile(), d);
        return f;
    }
}
