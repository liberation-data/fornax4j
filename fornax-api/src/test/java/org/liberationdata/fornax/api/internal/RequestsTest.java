package org.liberationdata.fornax.api.internal;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.ImageRequest;
import org.liberationdata.fornax.api.Message;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RequestsTest {

    @Test
    void writesMessagesAsOpenAiDoes() {
        assertEquals(List.of(Map.of("role", "system", "content", "Be brief."), Map.of("role", "user", "content", "Hi")),
                Requests.messages(List.of(Message.system("Be brief."), Message.user("Hi"))));
        assertEquals("messages can't be empty", assertThrows(IllegalArgumentException.class, () -> Requests.messages(List.of())).getMessage());
    }

    @Test
    void refusesTextsAServerWould() {
        assertEquals(List.of("a", "b"), Requests.texts(List.of("a", "b")));
        assertEquals("texts can't be empty", assertThrows(IllegalArgumentException.class, () -> Requests.texts(List.of())).getMessage());
        assertThrows(IllegalArgumentException.class, () -> Requests.texts(List.of("a", "")));
        assertThrows(IllegalArgumentException.class, () -> Requests.texts(List.of("a\0b")));
    }

    @Test
    void refusesAudioOutsideTheRatesTaken() {
        Requests.audio(new float[] {0}, Requests.MIN_SAMPLE_RATE);
        Requests.audio(new float[] {0}, Requests.MAX_SAMPLE_RATE);
        assertEquals("samples can't be empty", assertThrows(IllegalArgumentException.class, () -> Requests.audio(new float[0], 16000)).getMessage());
        assertEquals("sampleRate must be from 8000 to 384000 Hz, not 7999",
                assertThrows(IllegalArgumentException.class, () -> Requests.audio(new float[] {0}, 7999)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> Requests.audio(new float[] {0}, 384_001));
        assertEquals("sample 1 of the audio is NaN, which is no sound: samples are numbers, from -1 to 1",
                assertThrows(IllegalArgumentException.class, () -> Requests.audio(new float[] {0, Float.NaN}, 16000)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> Requests.audio(new float[] {Float.NEGATIVE_INFINITY}, 16000));
        Requests.audio(new float[] {2, -2}, 16000);   // past full scale, but taken, as the engine takes it
    }

    @Test
    void aBlankLanguageIsDetected() {
        assertNull(Requests.language(null));
        assertNull(Requests.language("  "));
        assertEquals("en", Requests.language(" en "));
        assertThrows(IllegalArgumentException.class, () -> Requests.language("en\0"));
    }

    static String refused(Runnable r) { return assertThrows(IllegalArgumentException.class, r::run).getMessage(); }

    @Test
    void refusesImagesAServerWould() {
        var ok = ImageRequest.of("a kiln");
        assertSame(ok, Requests.image(ok));
        Requests.image(ok.withSize(64, 4096).withN(8).withSteps(100).withCfgScale(0));
        Requests.image(ok.withSize(2048, 2048));
        assertEquals("prompt is required", refused(() -> Requests.image(ImageRequest.of(" "))));
        assertEquals("prompt has a NUL character in it", refused(() -> Requests.image(ImageRequest.of("a\0b"))));
        Requests.image(ImageRequest.of("\u00e9".repeat(Requests.MAX_IMAGE_PROMPT)));   // characters, not bytes
        assertEquals("prompt can be at most 4000 characters",
                refused(() -> Requests.image(ImageRequest.of("a".repeat(Requests.MAX_IMAGE_PROMPT + 1)))));
        // a supplementary character is 2 of the cap's characters: at most 4 UTF-8 bytes for 2, under 3 tokens each
        assertEquals("prompt can be at most 4000 characters",
                refused(() -> Requests.image(ImageRequest.of("\ud83d\ude00".repeat(Requests.MAX_IMAGE_PROMPT / 2 + 1)))));
        // a negative prompt may be empty, but is as long at most
        assertEquals("", Requests.imagePromptLength("", "negative_prompt"));
        assertEquals("negative_prompt can be at most 4000 characters",
                refused(() -> Requests.imagePromptLength("a".repeat(Requests.MAX_IMAGE_PROMPT + 1), "negative_prompt")));
        for (int[] size : new int[][] {{48, 64}, {64, 4112}, {100, 64}, {64, 0}})
            assertEquals("size must be from 64 to 4096 a side, in multiples of 16",
                    refused(() -> Requests.image(ok.withSize(size[0], size[1]))));
        assertEquals("size can be at most 4 megapixels (2048x2048, or 4096x1024)", refused(() -> Requests.image(ok.withSize(2048, 2064))));
        assertEquals("n must be a whole number (1 or more)", refused(() -> Requests.image(ok.withN(0))));
        assertEquals("n can be at most 8", refused(() -> Requests.image(ok.withN(9))));
        assertEquals("steps must be a whole number (1 or more)", refused(() -> Requests.image(ok.withSteps(0))));
        assertEquals("steps can be at most 100", refused(() -> Requests.image(ok.withSteps(101))));
        assertEquals("cfg_scale must be 0 or more", refused(() -> Requests.image(ok.withCfgScale(-0.5))));
        assertEquals("cfg_scale must be 0 or more", refused(() -> Requests.image(ok.withCfgScale(Double.NaN))));
        // JSON has no infinity: a client sends it as null, the model's own, so in-process mustn't draw with it either
        assertEquals("cfg_scale must be finite", refused(() -> Requests.image(ok.withCfgScale(Double.POSITIVE_INFINITY))));
        Requests.image(ok.withSeed(0));
        assertEquals("seed must be a whole number (0 or more)", refused(() -> Requests.image(ok.withSeed(-1))));
    }

    @Test
    void refusesSpeechAServerWould() {
        assertEquals("Hi", Requests.speechText("Hi", "text"));
        assertEquals("text is required", refused(() -> Requests.speechText(" ", "text")));
        assertEquals("input is required", refused(() -> Requests.speechText(null, "input")));
        assertEquals("text has a NUL character in it", refused(() -> Requests.speechText("a\0", "text")));
        Requests.speechText("\u00e9".repeat(Requests.MAX_SPEECH_INPUT), "text");   // characters, not bytes
        Requests.speechText("\ud83d\ude00".repeat(Requests.MAX_SPEECH_INPUT), "text");   // code points, not chars
        assertEquals("text can be at most 4096 characters; split longer text",
                refused(() -> Requests.speechText("a".repeat(Requests.MAX_SPEECH_INPUT + 1), "text")));
        assertEquals(0, Requests.speed(0));
        assertEquals(0.25f, Requests.speed(0.25f));
        assertEquals(4f, Requests.speed(4));
        for (float s : new float[] {0.2f, 4.5f, -1, Float.NaN})
            assertEquals("speed must be from 0.25 to 4", refused(() -> Requests.speed(s)), "speed " + s);
        assertNull(Requests.voice(null));
        assertEquals("af_heart", Requests.voice("af_heart"));
        assertEquals("voice must be the name of a voice, not a file", refused(() -> Requests.voice("@clip.wav")));
        assertEquals("voice has a NUL character in it", refused(() -> Requests.voice("af\0")));
    }

    @Test
    void aModelsVoicesAreTheOnlyOnesPassedOn() {
        var kokoro = List.of("af_heart", "am_adam");
        assertEquals("am_adam", Requests.voice("kokoro", kokoro, "am_adam"));
        assertEquals("af_heart", Requests.voice("kokoro", kokoro, null));
        assertEquals("af_heart", Requests.voice("kokoro", kokoro, "Alloy"));   // OpenAI's: the model's default
        assertEquals("alloy", Requests.voice("m", List.of("bob", "alloy"), "alloy"), "unless the model has a voice by that name");
        assertNull(Requests.voice("voxcpm2", List.of(), null));
        assertNull(Requests.voice("voxcpm2", List.of(), "alloy"));
        assertEquals("kokoro has no voice nobody; its voices: af_heart, am_adam", refused(() -> Requests.voice("kokoro", kokoro, "nobody")));
        for (String v : new String[] {"nobody", "", " @clip.wav", "@clip.wav", "/some/clip.wav"}) {
            refused(() -> Requests.voice("kokoro", kokoro, v));
            assertEquals("voxcpm2 has no voices: leave voice out", refused(() -> Requests.voice("voxcpm2", List.of(), v)), v);
        }
        // a model that named a voice like a file still couldn't have it passed on as one
        assertEquals("voice must be the name of a voice, not a file", refused(() -> Requests.voice("m", List.of("@clip.wav"), "@clip.wav")));
        refused(() -> Requests.voice("m", List.of("@clip.wav"), null));
    }
}
