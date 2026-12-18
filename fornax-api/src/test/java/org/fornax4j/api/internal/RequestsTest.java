package org.fornax4j.api.internal;

import org.junit.jupiter.api.Test;
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Image;
import org.fornax4j.api.ImageEditRequest;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.Message;
import org.fornax4j.api.SongRequest;
import org.fornax4j.api.Track;
import org.fornax4j.api.VideoRequest;

import java.nio.ByteBuffer;
import java.util.Collections;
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

    /** Another text encoder's name, as a server checks text_encoder: whether it is on disk is the model's to say (#758). */
    @Test
    void refusesATextEncoderNameAServerWould() {
        var ok = ImageRequest.of("a kiln");
        assertEquals("org/enc-GGUF:Q8_0", Requests.image(ok.withTextEncoder("org/enc-GGUF:Q8_0")).textEncoder());
        Requests.textEncoder("/models/\u00e9ncoder " + "a".repeat(Requests.MAX_TEXT_ENCODER - 18));
        String blank = "text_encoder must not be blank: leave it out for the model's own";
        assertEquals(blank, refused(() -> Requests.image(ok.withTextEncoder(" "))));
        assertEquals(blank, refused(() -> Requests.image(ok.withTextEncoder(""))));
        assertEquals("text_encoder can be at most 4096 characters",
                refused(() -> Requests.image(ok.withTextEncoder("a".repeat(Requests.MAX_TEXT_ENCODER + 1)))));
        for (String control : List.of("a\0b", "a\nb", "a\rb", "a\u001bb", "a\u0085b"))
            assertEquals("text_encoder has a control character in it", refused(() -> Requests.image(ok.withTextEncoder(control))));
        var png = Image.of(ByteBuffer.allocate(33)
                .putLong(0x89504E470D0A1A0AL).putInt(13).putInt(0x49484452).putInt(64).putInt(48).array());
        var edit = ImageEditRequest.of("a kiln", List.of(png));
        assertEquals("text_encoder has a control character in it",
                refused(() -> Requests.imageEdit(edit.withTextEncoder("a\tb"))));
        assertEquals("e.gguf", Requests.imageEdit(edit.withTextEncoder("e.gguf")).textEncoder());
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

    @Test
    void refusesARerankingAServerWould() {
        assertEquals("q", Requests.rerankQuery("q"));
        assertEquals("query must be a non-empty string", refused(() -> Requests.rerankQuery(null)));
        assertEquals("query must be a non-empty string", refused(() -> Requests.rerankQuery(" ")));
        assertEquals("query can be at most 32768 characters",
                refused(() -> Requests.rerankQuery("q".repeat(Requests.MAX_RERANK_QUERY + 1))));
        assertEquals("query has a NUL character in it", refused(() -> Requests.rerankQuery("a\0b")));
        assertEquals(List.of("a", ""), Requests.documents(List.of("a", "")), "an empty document is scored");
        assertEquals("documents can't be empty", refused(() -> Requests.documents(List.of())));
        assertEquals("documents can have at most 1000 items; split it into several requests",
                refused(() -> Requests.documents(Collections.nCopies(Requests.MAX_RERANK_DOCUMENTS + 1, "a"))));
        assertEquals("documents has a NUL character in it", refused(() -> Requests.documents(List.of("a\0b"))));
    }

    @Test
    void refusesASongAServerWould() {
        SongRequest ok = SongRequest.of("lo-fi");
        assertSame(ok, Requests.song(ok));
        assertEquals("prompt can be at most 2048 characters",
                refused(() -> Requests.song(SongRequest.of("a".repeat(Requests.MAX_SONG_PROMPT + 1)))));
        assertThrows(IllegalArgumentException.class, () -> Requests.song(SongRequest.of(" ")));
        assertEquals("lyrics can be at most 8192 characters",
                refused(() -> Requests.song(ok.withLyrics("a".repeat(Requests.MAX_LYRICS + 1)))));
        assertEquals("lyrics has a NUL character in it", refused(() -> Requests.song(ok.withLyrics("a\0b"))));
        assertEquals("duration must be a whole number (1 or more)", refused(() -> Requests.song(ok.withSeconds(0))));
        assertEquals("duration can be at most 600", refused(() -> Requests.song(ok.withSeconds(601))));
        Requests.song(ok.withSeed(Requests.MAX_SONG_SEED).withSeconds(600).withLyrics(""));
        assertEquals("seed can be at most 4294967295", refused(() -> Requests.song(ok.withSeed(Requests.MAX_SONG_SEED + 1))));
        assertThrows(IllegalArgumentException.class, () -> Requests.song(ok.withSeed(-1)));
        assertThrows(IllegalArgumentException.class, () -> Requests.song(ok.withSteps(0)));
        for (int i = 0; i < 100; i++) {
            long seed = Requests.randomSongSeed();
            assertTrue(seed >= 0 && seed <= Requests.MAX_SONG_SEED, String.valueOf(seed));
        }
    }

    @Test
    void refusesASongToSeparateAServerWould() {
        Track song = new Track(new float[] {0.5f}, new float[] {-0.5f}, 44100);
        assertSame(song, Requests.stems(song));
        assertEquals("sampleRate must be from 8000 to 384000 Hz, not 4000",
                refused(() -> Requests.stems(new Track(new float[1], new float[1], 4000))));
        assertEquals("the song has no samples to separate", refused(() -> Requests.stems(new Track(new float[0], new float[0], 44100))));
        assertEquals("sample 0 of the song is NaN, which is no sound: samples are numbers, from -1 to 1",
                refused(() -> Requests.stems(new Track(new float[1], new float[] {Float.NaN}, 44100))));
        Requests.stemsLength(Requests.MAX_STEMS_SECONDS * 44_100L, 44_100);
        assertEquals("the song is 15.0 minutes long; stems are separated from at most 15 minutes of audio: split it first",
                refused(() -> Requests.stemsLength(Requests.MAX_STEMS_SECONDS * 8_000L + 1, 8_000)));
        // 14 minutes at 96 kHz: under 15 minutes, but more frames than 15 minutes at 48 kHz
        assertEquals("the song has 80640000 samples a side; stems are separated from at most 43200000 (15 minutes at 48 kHz): "
                + "split it, or resample it to 48 kHz first", refused(() -> Requests.stemsLength(14 * 60 * 96_000L, 96_000)));
    }

    /** A PNG's signature and header alone, of this size: what the checks read. */
    static byte[] pngHeader(int width, int height) {
        return ByteBuffer.allocate(33).putLong(0x89504E470D0A1A0AL).putInt(13).putInt(0x49484452).putInt(width)
                .putInt(height).array();
    }

    @Test
    void refusesAnImageEditAServerWould() {
        Image small = Image.of(pngHeader(64, 48));
        ImageEditRequest ok = ImageEditRequest.of("make it blue", List.of(small));
        assertSame(ok, Requests.imageEdit(ok));
        assertEquals("image is required: the image to edit", refused(() -> Requests.imageEdit(ImageEditRequest.of("x", List.of()))));
        assertThrows(IllegalArgumentException.class, () -> Requests.imageEdit(ImageEditRequest.of(" ", List.of())),
                "the prompt first, as a server checks it before any image");
        assertEquals("an image must be a PNG's bytes (Image.of reads one)",
                refused(() -> Requests.imageEdit(ImageEditRequest.of("x", List.of(new Image(new byte[] {1}, 1, 1))))));
        assertEquals("image is 4097x4096; an image to edit can have at most 16 megapixels (4096x4096): scale it down first",
                refused(() -> Requests.imageEdit(ImageEditRequest.of("x", List.of(Image.of(pngHeader(4097, 4096)))))));
        Requests.imageEdit(ImageEditRequest.of("x", List.of(Image.of(pngHeader(4096, 4096)))));
        assertEquals("image is 52428801 bytes; an image to edit can be at most 50 MB",
                refused(() -> Requests.editImageBytes("image", Requests.MAX_EDIT_IMAGE_BYTES + 1L)));
        assertThrows(IllegalArgumentException.class, () -> Requests.imageEdit(ok.withSize(64, 0)), "a width alone");
        Requests.imageEdit(ok.withSize(64, 64));
        assertThrows(IllegalArgumentException.class, () -> Requests.imageEdit(ok.withN(0)));
        assertThrows(IllegalArgumentException.class, () -> Requests.imageEdit(ok.withSteps(0)));
        assertThrows(IllegalArgumentException.class, () -> Requests.imageEdit(ok.withCfgScale(-1)));
        assertThrows(IllegalArgumentException.class, () -> Requests.imageEdit(ok.withSeed(-1)));
    }

    /**
     * A detection as a server checks it, each value at its bounds: the labels first, then the image by its bytes and
     * the size its header gives (a PNG's or a JPEG's, never decoded), then the threshold, the cap and the overlap. No
     * labels is a request, for a model that names what it finds itself (Florence-2): whether the model takes them is
     * the model's check, not this one.
     */
    @Test
    void refusesADetectionAServerWould() {
        byte[] png = pngHeader(64, 48);
        DetectRequest ok = DetectRequest.of(png, List.of("cup", "swimming pool"));
        assertSame(ok, Requests.detect(ok));
        DetectRequest none = DetectRequest.of(png);
        assertSame(none, Requests.detect(none));
        assertEquals(List.of(), none.labels());
        assertEquals("labels can't have a blank label: it names nothing to find",
                refused(() -> Requests.detect(DetectRequest.of(new byte[0], List.of(" ")))), "the labels first, before the image");
        Requests.detect(DetectRequest.of(png, Collections.nCopies(Requests.MAX_DETECT_LABELS, "cup")));
        assertEquals("labels can have at most 64 items; split it into several requests",
                refused(() -> Requests.detect(DetectRequest.of(png, Collections.nCopies(Requests.MAX_DETECT_LABELS + 1, "cup")))));
        for (String blank : List.of("", " ", "\t\n"))
            assertEquals("labels can't have a blank label: it names nothing to find",
                    refused(() -> Requests.detect(DetectRequest.of(png, List.of("cup", blank)))), "[" + blank + "]");
        Requests.detect(DetectRequest.of(png, List.of("a".repeat(Requests.MAX_DETECT_LABEL))));
        assertEquals("labels can have at most 256 characters each",
                refused(() -> Requests.detect(DetectRequest.of(png, List.of("a".repeat(Requests.MAX_DETECT_LABEL + 1))))));
        assertEquals("labels has a NUL character in it", refused(() -> Requests.detect(DetectRequest.of(png, List.of("c\0up")))));
        assertThrows(NullPointerException.class, () -> DetectRequest.of(png, java.util.Arrays.asList("cup", null)));

        assertEquals("image must be a PNG or JPEG file, whose header gives its size",
                refused(() -> Requests.detect(DetectRequest.of(new byte[] {1, 2, 3}, List.of("cup")))));
        byte[] webp = "RIFF\0\0\0\0WEBPVP8 ".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        assertEquals("image must be a PNG or JPEG file, not WebP, which isn't read here yet: convert it first, e.g. ffmpeg -i"
                + " in.webp in.png", refused(() -> Requests.detect(DetectRequest.of(webp, List.of("cup")))));
        assertEquals("image is 4097x4096; an image to detect in can have at most 16 megapixels (4096x4096): scale it down first",
                refused(() -> Requests.detect(DetectRequest.of(pngHeader(4097, 4096), List.of("cup")))));
        Requests.detect(DetectRequest.of(pngHeader(4096, 4096), List.of("cup")));
        assertEquals("image is 52428801 bytes; an image to detect in can be at most 50 MB",
                refused(() -> Requests.detect(DetectRequest.of(new byte[Requests.MAX_EDIT_IMAGE_BYTES + 1], List.of("cup")))));

        for (float bad : new float[] {0, -0.1f, 1.01f, Float.NaN, Float.POSITIVE_INFINITY}) {
            assertEquals("threshold must be a number above 0 and at most 1", refused(() -> Requests.detect(ok.withThreshold(bad))), "" + bad);
            assertEquals("nms_iou must be a number above 0 and at most 1", refused(() -> Requests.detect(ok.withNmsIou(bad))), "" + bad);
        }
        Requests.detect(ok.withThreshold(1).withNmsIou(1).withMaxDetections(1));
        Requests.detect(ok.withThreshold(Float.MIN_VALUE).withNmsIou(Float.MIN_VALUE));
        for (int bad : new int[] {0, -1})
            assertEquals("max_detections must be a whole number (1 or more)", refused(() -> Requests.detect(ok.withMaxDetections(bad))));
    }

    /**
     * A JPEG's size is read from its frame header as a server's decoder reads it: past the markers before it, of a file
     * ImageIO wrote, and of one whose frame header is progressive's (SOF2); one cut short before it, or whose scan comes
     * first, has no size to read.
     */
    @Test
    void readsAJpegsSizeFromItsFrameHeader() throws Exception {
        var image = new java.awt.image.BufferedImage(40, 30, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "jpeg", out);
        byte[] jpeg = out.toByteArray();
        Requests.detect(DetectRequest.of(jpeg, List.of("cup")));
        // markers before the frame header: APP0 and a DHT (C4), which shares SOF's range, with a fill byte between
        byte[] big = jpeg(0xC2, 4097, 4096, new byte[] {(byte) 0xFF, (byte) 0xE0, 0, 4, 'J', 'F', (byte) 0xFF,
                (byte) 0xFF, (byte) 0xC4, 0, 3, 0});
        assertEquals("image is 4097x4096; an image to detect in can have at most 16 megapixels (4096x4096): scale it down first",
                refused(() -> Requests.detect(DetectRequest.of(big, List.of("cup")))));
        Requests.detect(DetectRequest.of(jpeg(0xC0, 4096, 4096, new byte[0]), List.of("cup")));
        String unread = "image must be a PNG or JPEG file, whose header gives its size";
        assertEquals(unread, refused(() -> Requests.detect(DetectRequest.of(java.util.Arrays.copyOf(jpeg(0xC0, 40, 30, new byte[0]), 8), List.of("cup")))));
        assertEquals(unread, refused(() -> Requests.detect(DetectRequest.of(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF,
                (byte) 0xDA, 0, 2, (byte) 0xFF, (byte) 0xC0, 0, 11, 8, 0, 30, 0, 40, 1, 1, 0x11, 0}, List.of("cup")))));
        assertEquals(unread, refused(() -> Requests.detect(DetectRequest.of(jpeg(0xC0, 0, 30, new byte[0]), List.of("cup")))),
                "a width of 0");
        for (int length = 0; length < 2; length++) {   // a segment shorter than its own length field: not walked past
            byte[] b = jpeg(0xC0, 40, 30, new byte[] {(byte) 0xFF, (byte) 0xE0, 0, (byte) length});
            assertEquals(unread, refused(() -> Requests.detect(DetectRequest.of(b, List.of("cup")))), "length " + length);
        }
    }

    /** A JPEG's start, {@code before} it, and a frame header of this kind ({@code 0xC0}, baseline; {@code 0xC2}, progressive). */
    static byte[] jpeg(int sof, int width, int height, byte[] before) {
        return ByteBuffer.allocate(2 + before.length + 13).put((byte) 0xFF).put((byte) 0xD8).put(before)
                .put((byte) 0xFF).put((byte) sof).putShort((short) 11).put((byte) 8).putShort((short) height)
                .putShort((short) width).put((byte) 1).put((byte) 1).put((byte) 0x11).put((byte) 0).array();
    }

    /**
     * A clip as a server checks it, each value at its bounds: taken there, refused past them, in the words Fornax
     * Studio's video route has always used for its size, frames and rate, and before anything else, so in-process and
     * remote refuse alike.
     */
    @Test
    void refusesAVideoAServerWould() {
        VideoRequest ok = VideoRequest.of("a potter at a wheel");
        assertSame(ok, Requests.video(ok));
        assertEquals(new VideoRequest("a potter at a wheel", 672, 448, 49, 24, null, null, null, null, true), ok);
        assertEquals(49 / 24.0, ok.seconds());
        assertEquals("prompt is required", refused(() -> Requests.video(VideoRequest.of(" "))));
        assertEquals("prompt can be at most 4000 characters",
                refused(() -> Requests.video(VideoRequest.of("a".repeat(Requests.MAX_IMAGE_PROMPT + 1)))));
        assertThrows(IllegalArgumentException.class, () -> Requests.video(VideoRequest.of("a\0b")));
        String size = "width and height are multiples of 16, from 128 to 1536";
        for (int[] s : new int[][] {{112, 448}, {672, 112}, {1552, 448}, {672, 1552}, {680, 448}, {672, 456}})
            assertEquals(size, refused(() -> Requests.video(ok.withSize(s[0], s[1]))), s[0] + "x" + s[1]);
        Requests.video(ok.withSize(128, 1536));
        Requests.video(ok.withSize(1536, 128));
        for (int frames : new int[] {1, 8, 10, 48, 50, 321, Integer.MAX_VALUE})
            assertEquals("frames are 8n + 1, from 9 to 313", refused(() -> Requests.video(ok.withFrames(frames))), "" + frames);
        Requests.video(ok.withFrames(9));
        Requests.video(ok.withFrames(313));
        // the clip's frames are held whole before they are encoded: a large size is a short clip
        Requests.video(ok.withSize(1536, 1536));
        Requests.video(ok.withSize(128, 128).withFrames(313));
        String volume = "a clip of 1536x1536 and 57 frames is too large: width x height x frames is at most 115605504 "
                + "(1536x1536 at 49 frames). Make it smaller or shorter";
        assertEquals(volume, refused(() -> Requests.video(ok.withSize(1536, 1536).withFrames(57))));
        assertThrows(IllegalArgumentException.class, () -> Requests.video(ok.withSize(1536, 1536).withFrames(313)));
        for (int fps : new int[] {0, 61})
            assertEquals("fps is from 1 to 60", refused(() -> Requests.video(ok.withFps(fps))), "" + fps);
        Requests.video(ok.withFps(1).withFps(60));
        assertEquals("steps can be at most 100", refused(() -> Requests.video(ok.withSteps(101))));
        assertThrows(IllegalArgumentException.class, () -> Requests.video(ok.withSteps(0)));
        assertThrows(IllegalArgumentException.class, () -> Requests.video(ok.withCfgScale(-1)));
        assertThrows(IllegalArgumentException.class, () -> Requests.video(ok.withCfgScale(Double.NaN)));
        assertThrows(IllegalArgumentException.class, () -> Requests.video(ok.withSeed(-1)));

        // a first frame: a PNG, at most 16 megapixels, at least 64 a side, at most 2.4 times as long as it is wide
        Requests.video(ok.withImage(Image.of(pngHeader(1024, 683))));
        Requests.video(ok.withImage(Image.of(pngHeader(64, 153))));
        assertEquals("image must be a PNG's bytes (Image.of reads one)",
                refused(() -> Requests.video(ok.withImage(new Image(new byte[] {1, 2, 3}, 64, 64)))));
        assertEquals("the first frame is too small: 500x60, and each side is at least 64",
                refused(() -> Requests.video(ok.withImage(Image.of(pngHeader(500, 60))))));
        assertEquals("the first frame is too long for its width: 64x160, and the longer side is at most 2.4 times the other."
                + " Crop it first", refused(() -> Requests.video(ok.withImage(Image.of(pngHeader(64, 160))))));
        assertTrue(refused(() -> Requests.video(ok.withImage(Image.of(pngHeader(4097, 4096)))))
                .contains("16 megapixels"));
        // an end frame is checked as the first is, and named in what is refused of it
        Requests.video(ok.withEndImage(Image.of(pngHeader(1024, 683))));
        Requests.video(ok.withImage(Image.of(pngHeader(1024, 683))).withEndImage(Image.of(pngHeader(1024, 683))));
        assertEquals("endImage must be a PNG's bytes (Image.of reads one)",
                refused(() -> Requests.video(ok.withEndImage(new Image(new byte[] {1, 2, 3}, 64, 64)))));
        assertEquals("the end frame is too small: 500x60, and each side is at least 64",
                refused(() -> Requests.video(ok.withEndImage(Image.of(pngHeader(500, 60))))));
        assertEquals("the end frame is too long for its width: 64x160, and the longer side is at most 2.4 times the other."
                + " Crop it first", refused(() -> Requests.video(ok.withEndImage(Image.of(pngHeader(64, 160))))));
        assertTrue(refused(() -> Requests.video(ok.withEndImage(Image.of(pngHeader(4097, 4096))))).startsWith("endImage"));
        assertEquals("the first frame is too small: 500x60, and each side is at least 64",
                refused(() -> Requests.video(ok.withImage(Image.of(pngHeader(500, 60)))
                        .withEndImage(Image.of(pngHeader(500, 60))))), "the first frame's refusal first");
        assertEquals(new VideoRequest("a", 672, 448, 49, 24, null, null, null, null, true, null),
                new VideoRequest("a", 672, 448, 49, 24, null, null, null, null, true), "the constructor before endImage");

        // the prompt first, as a server checks it before the rest
        assertEquals("prompt is required", refused(() -> Requests.video(VideoRequest.of("").withFrames(2))));
    }
}
