package org.liberationdata.fornax.api;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** The values a reranker, a song maker and a stem separator hand back: what they refuse, and the order they keep. */
class AudioResultsTest {

    @Test
    void aTrackHasTwoSidesOfOneLengthAtAPositiveRate() {
        assertEquals("left has 2 samples and right 1", assertThrows(IllegalArgumentException.class,
                () -> new Track(new float[2], new float[1], 44100)).getMessage());
        assertEquals("sampleRate must be positive, not 0", assertThrows(IllegalArgumentException.class,
                () -> new Track(new float[1], new float[1], 0)).getMessage());
        assertThrows(NullPointerException.class, () -> new Track(null, new float[1], 44100));
        assertEquals(0.5, new Track(new float[22050], new float[22050], 44100).seconds());
    }

    @Test
    void stemsKeepTheModelsOrderAndNameThoseThereAreForAMissingOne() {
        Track t = new Track(new float[1], new float[1], 44100);
        Map<String, Track> in = new LinkedHashMap<>();
        for (String name : List.of("drums", "bass", "other", "vocals")) in.put(name, t);
        Stems stems = new Stems(in);
        in.clear();   // copied: a change to the map given doesn't reach it
        assertEquals(List.of("drums", "bass", "other", "vocals"), stems.names());
        assertSame(t, stems.get("vocals"));
        assertEquals("no stem \"piano\"; this model makes drums, bass, other, vocals",
                assertThrows(IllegalArgumentException.class, () -> stems.get("piano")).getMessage());
        assertThrows(UnsupportedOperationException.class, () -> stems.stems().put("piano", t));
        assertEquals("no stems", assertThrows(IllegalArgumentException.class, () -> new Stems(Map.of())).getMessage());
    }

    @Test
    void aRankingIsBestFirstEqualScoresInTheDocumentsOrder() {
        var scores = Stream.of(new Ranking.Score(0, 0.1f), new Ranking.Score(1, 0.9f), new Ranking.Score(2, 0.5f),
                new Ranking.Score(3, 0.9f)).sorted(Ranking.BEST_FIRST).map(Ranking.Score::index).toList();
        assertEquals(List.of(1, 3, 2, 0), scores);
    }
}
