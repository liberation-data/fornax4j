package org.fornax4j.llama;

import org.junit.jupiter.api.Test;
import org.fornax4j.llama.LlamaModel.Image;
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Options;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Image conversion and request building: no native library needed. */
class ImageTest {
    static BufferedImage twoPixels() {
        var img = new BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB);
        img.setRGB(0, 0, 0x80FF0000);  // half-transparent red: alpha is dropped
        img.setRGB(1, 0, 0xFF0080FF);
        return img;
    }

    @Test
    void packsRgbRowByRow() {
        Image i = Image.of(twoPixels());
        assertEquals(2, i.width());
        assertEquals(1, i.height());
        assertArrayEquals(new byte[] {(byte) 0xFF, 0, 0, 0, (byte) 0x80, (byte) 0xFF}, i.rgb());
    }

    @Test
    void preservesGrayscalePixelIntensity() {
        BufferedImage img = new BufferedImage(1, 1, BufferedImage.TYPE_BYTE_GRAY);

        img.getRaster().setSample(0, 0, 0, 100);

        Image image = Image.of(img);

        byte[] expected = {100, 100, 100};

        assertArrayEquals(expected, image.rgb());
    }

    @Test
    void decodesAGreyPngAtTheLevelsItStores() throws Exception {
        var grey = new BufferedImage(2, 1, BufferedImage.TYPE_BYTE_GRAY);
        grey.getRaster().setSample(0, 0, 0, 100);
        grey.getRaster().setSample(1, 0, 0, 200);
        var png = new ByteArrayOutputStream();
        ImageIO.write(grey, "png", png);

        assertArrayEquals(new byte[] {100, 100, 100, (byte) 200, (byte) 200, (byte) 200}, Image.decode(png.toByteArray()).rgb());
    }

    @Test
    void decodesPngBytesAndFiles(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var png = new ByteArrayOutputStream();
        ImageIO.write(twoPixels(), "png", png);
        assertArrayEquals(Image.of(twoPixels()).rgb(), Image.decode(png.toByteArray()).rgb());
        Path f = dir.resolve("two.png");
        Files.write(f, png.toByteArray());
        assertArrayEquals(Image.of(twoPixels()).rgb(), Image.read(f).rgb());
    }

    @Test
    void rejectsBadImages() {
        assertThrows(IllegalArgumentException.class, () -> new Image(2, 2, new byte[5]));
        assertThrows(IllegalArgumentException.class, () -> new Image(0, 2, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> Image.decode("not an image".getBytes()));
        assertThrows(java.io.UncheckedIOException.class, () -> Image.read(Path.of("no-such-image.png")));
    }

    @Test
    void messagesWithoutImagesOrTextAreNormalised() {
        assertEquals(List.of(), new Message("user", "hi", null).images());
        assertEquals(List.of(), Message.user("hi").images());
        Image a = Image.of(twoPixels());
        String json = ChatRequests.messages(List.of(new Message("user", null, List.of(a))), new ArrayList<>(), new ArrayList<>());
        assertEquals(Json.parse("""
            [{"role": "user", "content": [{"type": "image", "index": 0}, {"type": "text", "text": ""}]}]"""), Json.parse(json));
    }

    @Test
    void messagesPutImagesBeforeTextAndNumberThemInOrder() {
        Image a = Image.of(twoPixels()), b = Image.of(twoPixels());
        List<Image> images = new ArrayList<>();
        String json = ChatRequests.messages(List.of(Message.system("Be brief."), Message.user("Compare \"these\".", a, b),
                Message.assistant("ok"), Message.user("And this?", a)), images, new ArrayList<>());
        assertEquals(List.of(a, b, a), images);
        assertEquals(Json.parse("""
            [{"role": "system", "content": "Be brief."},
             {"role": "user", "content": [{"type": "image", "index": 0}, {"type": "image", "index": 1},
                                          {"type": "text", "text": "Compare \\"these\\"."}]},
             {"role": "assistant", "content": "ok"},
             {"role": "user", "content": [{"type": "image", "index": 2}, {"type": "text", "text": "And this?"}]}]"""),
                Json.parse(json));
    }

    @Test
    void extractRequestCarriesTheSchemaAndGreedySampling() {
        String schema = "{\"type\": \"object\", \"properties\": {\"total\": {\"type\": \"number\"}}}";
        Object req = Json.parse(ChatRequests.extract(List.of(Message.user("Total?")), schema,
                Options.DEFAULT.withTemperature(-1).withMaxTokens(100).withSeed(7), new ArrayList<>(), new ArrayList<>()));
        assertEquals(Json.parse(schema), Json.get(req, "json_schema"));
        assertEquals(0.0, Json.get(req, "temperature"));
        assertEquals(100L, Json.get(req, "max_tokens"));
        assertEquals(7L, Json.get(req, "seed"));
        assertEquals("Total?", Json.get(req, "messages", 0, "content"));
    }

    /**
     * A frequency penalty is sent only when given, 0 included (#835): none by default, and the withers keep it; out of
     * OpenAI's range it is refused before the engine.
     */
    @Test
    void aFrequencyPenaltyIsSentOnlyWhenGiven() {
        assertNull(Options.DEFAULT.frequencyPenalty());
        assertNull(new Options(10, 0, 0.9f, 0.05f, 1, true, null).frequencyPenalty());   // the seven-value constructor, as before
        assertNull(Json.get(Json.parse(ChatRequests.chat(List.of(Message.user("Hi")), Options.DEFAULT, new ArrayList<>(), new ArrayList<>())),
                "frequency_penalty"));
        for (double p : new double[] {0, 0.3, -1.5}) {
            Options o = Options.DEFAULT.withFrequencyPenalty(p).withSeed(3).withMaxTokens(9).withTemperature(0).withThinking(false)
                    .withReasoningEffort("low");
            assertEquals(p, o.frequencyPenalty());
            Object req = Json.parse(ChatRequests.chat(List.of(Message.user("Hi")), o, new ArrayList<>(), new ArrayList<>()));
            assertEquals(p, ((Number) Json.get(req, "frequency_penalty")).doubleValue());
        }
        assertNull(Options.DEFAULT.withFrequencyPenalty(0.3).withFrequencyPenalty(null).frequencyPenalty());
        assertThrows(IllegalArgumentException.class, () -> Options.DEFAULT.withFrequencyPenalty(2.5));
        assertThrows(IllegalArgumentException.class, () -> Options.DEFAULT.withFrequencyPenalty(Double.NaN));
    }

    @Test
    void thinkingIsOnUnlessTurnedOffAndOnlyAnOffSwitchIsSent() {
        assertTrue(Options.DEFAULT.thinking());
        assertTrue(new Options(10, 0, 0.9f, 0.05f, 1).thinking());   // the five-value constructor, as before the switch
        Options off = Options.DEFAULT.withThinking(false).withSeed(3).withMaxTokens(9).withTemperature(0);
        assertFalse(off.thinking());   // the other withers keep it
        assertNull(Json.get(Json.parse(ChatRequests.chat(List.of(Message.user("Hi")), Options.DEFAULT, new ArrayList<>(), new ArrayList<>())),
                "enable_thinking"));
        Object req = Json.parse(ChatRequests.chat(List.of(Message.system("Be brief."), Message.user("Hi")), off, new ArrayList<>(), new ArrayList<>()));
        assertEquals(false, Json.get(req, "enable_thinking"));
        assertEquals(9L, Json.get(req, "max_tokens"));
        assertEquals(3L, Json.get(req, "seed"));
        assertEquals(0L, Json.get(req, "top_k"));
        assertEquals("Be brief.", Json.get(req, "messages", 0, "content"));
        Object extract = Json.parse(ChatRequests.extract(List.of(Message.user("Total?")), "{\"type\": \"object\"}", off,
                new ArrayList<>(), new ArrayList<>()));
        assertEquals(false, Json.get(extract, "enable_thinking"));
    }

    @Test
    void aChatJsonResponseBecomesAResult() {
        var r = ChatRequests.result("""
                {"message": {"role": "assistant", "content": "Hello.", "reasoning_content": "hmm"},
                 "finish_reason": "stop", "usage": {"prompt_tokens": 12, "completion_tokens": 3}}""");
        assertEquals(new LlamaModel.Result("Hello.", 12, 3, "hmm"), r);   // the reasoning apart from the answer
        assertEquals("", new LlamaModel.Result("Hi", 1, 1).reasoning());
        assertEquals("", ChatRequests.result("{\"message\": {\"role\": \"assistant\", \"content\": null, \"tool_calls\": []}}").text());
    }

    /** Content the engine marked as content, as it does where it begins with a mark's character, is content (#687). */
    @Test
    void contentMarkedAsContentIsContent() {
        var answer = new StringBuilder();
        var reasoning = new StringBuilder();
        var calls = new StringBuilder();
        var tokens = new StringBuilder();
        var all = ChatRequests.demux(answer::append, reasoning::append, calls::append, tokens::append);
        for (String p : List.of("\u0001a", "\u0002b", "\u0003c", "\u0004d", "\u0000e", "f"))
            all.accept(org.fornax4j.internal.JsonChat.content(p));
        all.accept(ChatRequests.REASONING_MARK + "hm");
        assertEquals("\u0001a\u0002b\u0003c\u0004d\u0000ef", answer.toString());
        assertEquals("hm", reasoning.toString());
        assertEquals("", calls.toString());
        assertEquals("", tokens.toString());
    }

    @Test
    void aStreamWithReasoningSplitsIntoTheAnswerAndTheReasoning() {
        var answer = new StringBuilder();
        var reasoning = new StringBuilder();
        var both = ChatRequests.demux(answer::append, reasoning::append);
        for (String p : List.of(ChatRequests.REASONING_MARK + "Let me ", ChatRequests.REASONING_MARK + "see.", "", "It's ", "42."))
            both.accept(p);
        assertEquals("It's 42.", answer.toString());
        assertEquals("Let me see.", reasoning.toString());
        Consumer<String> only = answer::append;
        assertSame(only, ChatRequests.demux(only, null));   // no reasoning wanted: the engine isn't asked to stream it
        assertNull(ChatRequests.demux(null, null));
        assertEquals(true, Json.get(Json.parse(ChatRequests.chat(List.of(Message.user("Hi")), Options.DEFAULT, new ArrayList<>(),
                new ArrayList<>(), true)), "stream_reasoning"));
        assertNull(Json.get(Json.parse(ChatRequests.chat(List.of(Message.user("Hi")), Options.DEFAULT, new ArrayList<>(),
                new ArrayList<>())), "stream_reasoning"));
    }

    @Test
    void reasoningEffortIsSentWhenGivenAndRefusedWhenNotATemplatesOwn() {
        assertNull(Options.DEFAULT.reasoningEffort());
        Options low = Options.DEFAULT.withReasoningEffort("low").withMaxTokens(9).withThinking(false);   // the withers keep it
        assertEquals("low", low.reasoningEffort());
        Object req = Json.parse(ChatRequests.chat(List.of(Message.user("Hi")), low, new ArrayList<>(), new ArrayList<>()));
        assertEquals("low", Json.get(req, "reasoning_effort"));
        assertNull(Json.get(Json.parse(ChatRequests.chat(List.of(Message.user("Hi")), Options.DEFAULT, new ArrayList<>(),
                new ArrayList<>())), "reasoning_effort"));
        assertNull(Options.DEFAULT.withReasoningEffort("high").withReasoningEffort(null).reasoningEffort());
        assertThrows(IllegalArgumentException.class, () -> Options.DEFAULT.withReasoningEffort("max"));
        assertNull(new Options(10, 0, 0.9f, 0.05f, 1, false).reasoningEffort());   // the six-value constructor, as before
    }

    @Test
    void weightsByName() {
        assertEquals(LlamaModel.Weights.QWEN3_VL_4B, LlamaModel.Weights.named("qwen3-vl-4b"));
        assertEquals(LlamaModel.Weights.PADDLEOCR_VL, LlamaModel.Weights.named("paddleocr-vl"));
        assertEquals(LlamaModel.Weights.QWEN3_EMBEDDING_0_6B, LlamaModel.Weights.named("qwen3-embedding-0.6b"));
        assertEquals(LlamaModel.Weights.QWEN3_RERANKER_0_6B, LlamaModel.Weights.named("Qwen3-Reranker-0.6B"));
        assertEquals(LlamaModel.Weights.EMBEDDINGGEMMA_2, LlamaModel.Weights.named("embeddinggemma-2"));
        assertEquals(LlamaModel.Weights.QWEN3_RERANKER_4B, LlamaModel.Weights.named("qwen3-reranker-4b"));
        assertFalse(LlamaModel.Weights.QWEN3_EMBEDDING_0_6B.vision());
        assertTrue(LlamaModel.Weights.MEDGEMMA_4B.vision());
        assertEquals(LlamaModel.Weights.OCRIA_1, LlamaModel.Weights.named("ocria-1"));
        assertEquals(LlamaModel.Weights.QWEN3_5_4B, LlamaModel.Weights.named("qwen3.5-4b"));
        assertEquals(LlamaModel.Weights.INKLING_2_MINI, LlamaModel.Weights.named("inkling-2-mini"));
        assertEquals(LlamaModel.Weights.QWEN3_CODER_30B, LlamaModel.Weights.named("qwen3-coder-30b"));
        assertFalse(LlamaModel.Weights.QWEN3_CODER_30B.vision());
        assertEquals(LlamaModel.Weights.DEEPSEEK_R1_8B, LlamaModel.Weights.named("deepseek-r1-8b"));
        assertEquals(LlamaModel.Weights.DEEPSEEK_R1_32B, LlamaModel.Weights.named("deepseek-r1-32b"));
        assertFalse(LlamaModel.Weights.DEEPSEEK_R1_14B.vision());
        assertEquals(LlamaModel.Weights.GRANITE_4_2_8B, LlamaModel.Weights.named("granite-4.2-8b"));
        assertFalse(LlamaModel.Weights.GRANITE_4_2_8B.vision());
        assertTrue(LlamaModel.Weights.GEMMA4_26B.vision());
        assertFalse(LlamaModel.Weights.GPT_OSS_120B.vision());
        assertTrue(LlamaModel.Weights.OCRIA_1.vision());
        assertFalse(LlamaModel.Weights.QWEN3_4B.vision());
        assertNull(LlamaModel.Weights.QWEN3_4B.mmproj());  // text only: no mmproj, so its set pulls the model alone
        assertEquals("fornax pull qwen3-4b", LlamaModel.Weights.QWEN3_4B.downloadCommand());
        assertEquals("fornax pull qwen3-vl-4b", LlamaModel.Weights.QWEN3_VL_4B.downloadCommand());
    }
}
