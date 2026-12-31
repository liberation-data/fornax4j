package org.fornax4j.hub;

import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.internal.CatalogueFigures;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which models are CPU-light (#1436): embedding models and rerankers, within the cap. */
class CpuLightTest {
    private static long bytes(ModelSet m) {
        long n = 0;
        for (Part p : m.parts()) {
            var s = p.primary();
            n += CatalogueFigures.bytes(s.repo(), s.revision(), s.file()).orElseThrow();
        }
        return n;
    }

    /** Every embedding model and reranker of the catalogue is CPU-light, by its files' sizes; no other set is. */
    @Test void theCataloguesEmbeddingModelsAndRerankersAreCpuLightAndNothingElse() {
        int light = 0;
        for (ModelSet m : ModelCatalog.all()) {
            boolean expected = m.kind() == Kind.EMBEDDING || m.kind() == Kind.RERANK;
            assertEquals(expected, m.kind().cpuLight(bytes(m)), m.id() + ", " + bytes(m) + " bytes");
            if (expected) light++;
        }
        assertEquals(6, light, "the five embedding models and the reranker");
    }

    /** Over the cap, an embedding model or a reranker isn't CPU-light; a size not known isn't either. */
    @Test void overTheCapItIsntCpuLight() {
        for (Kind k : EnumSet.of(Kind.EMBEDDING, Kind.RERANK)) {
            assertTrue(k.cpuLight(Kind.CPU_LIGHT_MAX_BYTES), k.name());
            assertFalse(k.cpuLight(Kind.CPU_LIGHT_MAX_BYTES + 1), k.name());
            assertFalse(k.cpuLight(-1), k.name());
        }
    }

    /** Only by its kind: a chat model as small as an embedding model isn't CPU-light, nor any other kind. */
    @Test void noOtherKindIsCpuLightAtAnySize() {
        for (Kind k : EnumSet.complementOf(EnumSet.of(Kind.EMBEDDING, Kind.RERANK)))
            assertFalse(k.cpuLight(25_000_000), k.name());
    }
}
