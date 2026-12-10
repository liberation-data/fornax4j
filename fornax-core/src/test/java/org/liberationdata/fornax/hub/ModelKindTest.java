package org.liberationdata.fornax.hub;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.hub.ModelSet.Kind;

/** Each kind of model, in words: one wording, wherever Fornax names a kind. */
class ModelKindTest {

    @Test
    void eachKindHasItsNounAndArticle() {
        var expected = Map.ofEntries(
                Map.entry(Kind.CHAT, "a chat model"),
                Map.entry(Kind.VISION, "a vision-language model"),
                Map.entry(Kind.EMBEDDING, "an embedding model"),
                Map.entry(Kind.RERANK, "a reranker"),
                Map.entry(Kind.SPEECH, "a speech model"),
                Map.entry(Kind.TRANSCRIPTION, "a speech-to-text model"),
                Map.entry(Kind.IMAGE, "an image model"),
                Map.entry(Kind.SONG, "a song model"),
                Map.entry(Kind.VIDEO, "a video model"),
                Map.entry(Kind.DETECTION, "an object detector"),
                Map.entry(Kind.SEGMENTATION, "a segmentation model"),
                Map.entry(Kind.VAD, "a voice activity detector"));
        assertEquals(Kind.values().length, expected.size(), "a kind without words here");
        expected.forEach((kind, words) -> {
            assertEquals(words, kind.aNoun(), kind.name());
            assertEquals(words.substring(words.indexOf(' ') + 1), kind.noun(), kind.name());
        });
    }
}
