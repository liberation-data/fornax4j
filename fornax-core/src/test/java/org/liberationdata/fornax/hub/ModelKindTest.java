package org.liberationdata.fornax.hub;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.hub.ModelSet.Kind;

/** Each kind of model, in words: one wording, wherever Fornax names a kind. */
class ModelKindTest {

    @Test
    void eachKindHasItsNounAndArticle() {
        var expected = Map.of(
                Kind.CHAT, "a chat model",
                Kind.VISION, "a vision-language model",
                Kind.SPEECH, "a speech model",
                Kind.TRANSCRIPTION, "a speech-to-text model",
                Kind.IMAGE, "an image model",
                Kind.SONG, "a song model",
                Kind.VIDEO, "a video model",
                Kind.DETECTION, "an object detector",
                Kind.SEGMENTATION, "a segmentation model",
                Kind.VAD, "a voice activity detector");
        assertEquals(Kind.values().length, expected.size(), "a kind without words here");
        expected.forEach((kind, words) -> {
            assertEquals(words, kind.aNoun(), kind.name());
            assertEquals(words.substring(words.indexOf(' ') + 1), kind.noun(), kind.name());
        });
    }
}
