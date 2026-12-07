package org.liberationdata.fornax.contract;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.Embedder;
import org.liberationdata.fornax.api.Embeddings;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.ModelFailedException;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** What an {@link Embedder} does wherever its model runs: {@link InProcessEmbedderIT} and {@link RemoteEmbedderIT}. */
abstract class EmbedderContract {

    /** The Fornax the model runs through, opened once for the class. */
    abstract Fornax fornax();

    Embedder embedder() { return fornax().embedder(Sides.EMBEDDING); }

    @Test
    void givesOneNormalisedVectorPerTextInOrder() {
        Embeddings e = embedder().embed(List.of("a brick kiln", "a furnace for pottery", "tax returns"));
        assertEquals(3, e.vectors().length);
        for (float[] v : e.vectors()) {
            assertEquals(1024, v.length);
            assertEquals(1.0, Math.sqrt(dot(v, v)), 1e-3);
        }
        assertTrue(dot(e.vectors()[0], e.vectors()[1]) > dot(e.vectors()[0], e.vectors()[2]), "a kiln is nearer a furnace than tax");
        assertTrue(e.tokens() > 0);
    }

    @Test
    void refusesNoTextsAndEmptyOnes() {
        assertThrows(IllegalArgumentException.class, () -> embedder().embed(List.of()));
        assertThrows(IllegalArgumentException.class, () -> embedder().embed(List.of("a brick kiln", "")));
    }

    /**
     * A model whose computation fails part-way (the test build's throw, as a GPU failing) is fornax-api's
     * {@link ModelFailedException}, with the one fixed message on both sides, rather than the bad request an engine's
     * other embedding failures are; the next call, on a fresh open, loads it again. Skipped unless a test build.
     */
    @Test
    void aModelThatFailsPartWayIsToldTheSameWayAndLoadedAgain() {
        LlamaTestBuild.assumeTestBuild();
        List<String> texts = List.of("a brick kiln");
        float[] before = embedder().embed(texts).vectors()[0];   // loaded, so that the throw is the call's
        LlamaTestBuild.throwAt(1);
        try {
            var e = assertThrows(ModelFailedException.class, () -> embedder().embed(texts));
            assertEquals(ModelFailedException.FAILED, e.getMessage());
            assertFalse(e.deviceLost());
        } finally { LlamaTestBuild.throwAt(0); }
        assertEquals(1.0, dot(before, embedder().embed(texts).vectors()[0]), 1e-3, "loaded again, the same model");
    }

    /** Listed by the name it was opened with, and with the traits it opens with, wherever it runs. */
    @Test
    void isListedAsItOpens() {
        assertTrue(fornax().models(Capability.EMBEDDING).stream().anyMatch(m -> m.id().equals(Sides.EMBEDDING)
                && m.capabilities().equals(Set.of(Capability.EMBEDDING))),
                fornax().models().toString());
        assertEquals(Set.of(Capability.EMBEDDING), fornax().open(Sides.EMBEDDING).capabilities());
    }

    @Test
    void isAnEmbedderAndNoMore() {
        Model m = fornax().open(Sides.EMBEDDING);
        assertTrue(m.is(Embedder.class));
        assertFalse(m.is(Chat.class));
    }

    static double dot(float[] a, float[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) s += a[i] * b[i];
        return s;
    }
}
